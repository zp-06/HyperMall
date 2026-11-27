package com.hmall.trade.service.impl;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmall.api.client.CartClient;
import com.hmall.api.client.ItemClient;
import com.hmall.api.dto.ItemDTO;
import com.hmall.api.dto.OrderDetailDTO;
import com.hmall.common.constants.MQConstants;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.domain.dto.OrderFormDTO;
import com.hmall.trade.domain.po.Order;
import com.hmall.trade.domain.po.OrderDetail;
import com.hmall.trade.mapper.OrderMapper;
import com.hmall.trade.service.IOrderDetailService;
import com.hmall.trade.service.IOrderService;
import io.seata.spring.annotation.GlobalTransactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 服务实现类 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderServiceImpl extends ServiceImpl<OrderMapper, Order> implements IOrderService {

    private final ItemClient itemClient;
    private final IOrderDetailService detailService;
    private final CartClient cartClient;
    private final RabbitTemplate rabbitTemplate;

    @Override
    @GlobalTransactional
    public Long createOrder(OrderFormDTO orderFormDTO) {
        // 1.订单数据
        Order order = new Order();
        // 1.1.查询商品
        List<OrderDetailDTO> detailDTOS = orderFormDTO.getDetails();
        // 1.2.获取商品id和数量的Map
        Map<Long, Integer> itemNumMap = detailDTOS.stream()
                .collect(Collectors.toMap(OrderDetailDTO::getItemId, OrderDetailDTO::getNum));
        Set<Long> itemIds = itemNumMap.keySet();
        // 1.3.查询商品
        /**
         * 调用商品服务
         */
        List<ItemDTO> items = itemClient.queryItemByIds(itemIds);
        if (items == null || items.size() < itemIds.size()) {
            throw new BadRequestException("商品不存在");
        }
        // 1.4.基于商品价格、购买数量计算商品总价：totalFee
        int total = 0;
        for (ItemDTO item : items) {
            total += item.getPrice() * itemNumMap.get(item.getId());
        }
        order.setTotalFee(total);
        // 1.5.其它属性
        order.setPaymentType(orderFormDTO.getPaymentType());
        order.setUserId(UserContext.getUser());
        order.setStatus(1);
        // 1.6.将Order写入数据库order表中
        save(order);

        // 2.保存订单详情
        List<OrderDetail> details = buildDetails(order.getId(), items, itemNumMap);
        detailService.saveBatch(details);

        // 3.扣减库存
        try {
            itemClient.deductStock(detailDTOS);
        } catch (Exception e) {
            throw new RuntimeException("库存不足！");
        }

        // 4.清理购物车商品
//        cartClient.deleteCartItemByIds(itemIds);
        // 发送清购物车消息，携带CorrelationData用于关联生产者确认回调
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                // 只要代码执行到这里，说明数据库已经百分百 COMMIT 成功了
                // 此时再发 MQ，就不会出现“数据回滚了，消息却发了”的问题
                rabbitTemplate.convertAndSend("trade.topic", "order.create", itemIds,
                        new CorrelationData("create-order-cart-" + order.getId()));
                rabbitTemplate.convertAndSend(
                        MQConstants.DELAY_EXCHANGE_NAME,
                        MQConstants.DELAY_ORDER_KEY,
                        order.getId(),
                        message -> {
                            message.getMessageProperties().setDelay(900000);
                            return message;
                        },
                        new CorrelationData("create-order-delay-" + order.getId()));            }
        });

        // 如果这里发生异常，事务回滚，afterCommit 根本不会执行，消息也就不会发出去。


        return order.getId();
    }
//todo 幂等性
    @Override
    public void markOrderPaySuccess(Long orderId) {
        // 1.查询订单
        Order old = getById(orderId);
// 2.判断订单状态
        if (old == null || old.getStatus() != 1) {
            // 订单不存在或者订单状态不是1，放弃处理
            return;
        }
// 3.尝试更新订单
        Order order = new Order();
        order.setId(orderId);
        order.setStatus(2);
        order.setPayTime(LocalDateTime.now());
        updateById(order);

    }
    //TODO 4.2.未支付，取消订单，回复库存
    @Override
    @GlobalTransactional
    public void  cancelOrder(Long orderId) {
        // 1.查询订单，不存在直接返回
        Order old = getById(orderId);
        if (old == null) {
            return;
        }
        // 2.第一道防线：原子条件更新，只有"待支付(1)"才能关闭
        //   UPDATE ... SET status=5, close_time=? WHERE id=? AND status=1
        //   并发/重复消息下只有一个线程能改成功（影响行数=1），其余影响行数=0
        boolean closed = update(new LambdaUpdateWrapper<Order>()
                .eq(Order::getId, orderId)
                .eq(Order::getStatus, 1)
                .set(Order::getStatus, 5)
                .set(Order::getCloseTime, LocalDateTime.now()));
        if (!closed) {
            // 2.1 本次没抢到状态变更：确认当前状态
            Order current = getById(orderId);
            if (current == null || current.getStatus() != 5) {
                // 已支付(2)等其它状态：不需要回补库存，直接返回
                return;
            }
            // 2.2 已是"已关闭(5)"：可能上次关闭成功后回补库存失败（调用超时 / Seata 降级等），
            //     这里继续走幂等回补，不能直接 return，否则库存永久不恢复
            log.info("订单已关闭，继续执行幂等回补库存：orderId={}", orderId);
        }
        // 3.第二道防线：查询订单明细，调用商品服务回补库存
        //   商品侧以 orderId+itemId 唯一键做幂等，重复调用只回补一次（防重复加库存）
        List<OrderDetail> details = detailService.lambdaQuery()
                .eq(OrderDetail::getOrderId, orderId)
                .list();
        List<OrderDetailDTO> refundItems = details.stream()
                .map(d -> new OrderDetailDTO().setItemId(d.getItemId()).setNum(d.getNum()))
                .collect(Collectors.toList());
        itemClient.refundStock(orderId, refundItems);
    }

    private List<OrderDetail> buildDetails(Long orderId, List<ItemDTO> items, Map<Long, Integer> numMap) {
        List<OrderDetail> details = new ArrayList<>(items.size());
        for (ItemDTO item : items) {
            OrderDetail detail = new OrderDetail();
            detail.setName(item.getName());
            detail.setSpec(item.getSpec());
            detail.setPrice(item.getPrice());
            detail.setNum(numMap.get(item.getId()));
            detail.setItemId(item.getId());
            detail.setImage(item.getImage());
            detail.setOrderId(orderId);
            details.add(detail);
        }
        return details;
    }
}
