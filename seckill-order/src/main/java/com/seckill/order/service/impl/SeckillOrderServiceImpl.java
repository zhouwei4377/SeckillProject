package com.seckill.order.service.impl;

import com.seckill.common.constant.SeckillConstants;
import com.seckill.common.exception.SeckillException;
import com.seckill.common.util.IdGenerator;
import com.seckill.order.dto.ParticipateSecKillRequest;
import com.seckill.order.dto.SeckillOrderDTO;
import com.seckill.order.entity.SeckillOrder;
import com.seckill.order.mapper.SeckillOrderMapper;
import com.seckill.order.service.SeckillOrderService;
import com.seckill.order.service.OutboxEventService;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.http.HttpStatus;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 秒杀订单服务实现
 * 核心业务逻辑：验证 -> 去重 -> 扣减库存 -> 创建订单
 */
@Slf4j
@Service
public class SeckillOrderServiceImpl implements SeckillOrderService {

    private static final DefaultRedisScript<Long> USER_ATTEMPT_LIMIT_SCRIPT;

    static {
        USER_ATTEMPT_LIMIT_SCRIPT = new DefaultRedisScript<>();
        USER_ATTEMPT_LIMIT_SCRIPT.setResultType(Long.class);
        USER_ATTEMPT_LIMIT_SCRIPT.setScriptText(
                "local count = redis.call('INCR', KEYS[1]); " +
                "if count == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]); end; " +
                "return count"
        );
    }

    @Resource
    private SeckillOrderMapper seckillOrderMapper;

    @Resource
    private RedisTemplate<String, Object> redisTemplate;

    @Resource
    private RedissonClient redissonClient;

    @Resource
    private RestTemplate restTemplate;

    @Resource
    private OutboxEventService outboxEventService;

    @Override
    public SeckillOrderDTO participateInSeckill(ParticipateSecKillRequest request) {
        validateRequest(request);

        Long userId = request.getUserId();
        Long productId = request.getProductId();
        Integer quantity = request.getQuantity();
        RLock lock = redissonClient.getLock(SeckillConstants.ORDER_LOCK_KEY + userId + ":"
                + productId);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(5, TimeUnit.SECONDS);
            if (!acquired) {
                SeckillOrder concurrent = findByRequestId(userId, productId, request.getRequestId());
                if (concurrent != null) {
                    return completeExistingOrder(concurrent);
                }
                throw SeckillException.systemError("相同请求正在处理中，请稍后重试");
            }

            SeckillOrder existing = findByRequestId(userId, productId, request.getRequestId());
            if (existing != null) {
                return completeExistingOrder(existing);
            }
            if (seckillOrderMapper.countUserProductOrders(userId, productId) > 0) {
                throw SeckillException.duplicateRequest();
            }
            if (!checkUserSeckillLimit(userId)) {
                throw SeckillException.rateLimitExceeded();
            }

            SeckillOrder order = createOrder(userId, productId, quantity, request.getRequestId());
            if (!decreaseStockRemotely(productId, quantity, order.getId())) {
                cancelPendingOrderAfterStockFailure(order);
                throw SeckillException.stockInsufficient();
            }
            publishOrderCreatedEvent(order);
            log.info("秒杀订单创建成功: userId={}, productId={}, orderNo={}",
                    userId, productId, order.getOrderNo());
            return convertToDTO(order);
        } catch (SeckillException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw SeckillException.systemError("秒杀请求被中断，请稍后重试");
        } catch (Exception e) {
            log.error("秒杀订单创建异常: userId={}, productId={}", userId, productId, e);
            throw SeckillException.systemError("秒杀失败，请稍后重试");
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private SeckillOrderDTO completeExistingOrder(SeckillOrder order) {
        if (order.getStatus() == SeckillConstants.ORDER_STATUS_PENDING) {
            if (!decreaseStockRemotely(order.getProductId(), order.getQuantity(), order.getId())) {
                cancelPendingOrderAfterStockFailure(order);
                return convertToDTO(seckillOrderMapper.selectById(order.getId()));
            }
            publishOrderCreatedEvent(order);
        }
        return convertToDTO(order);
    }

    @Override
    public SeckillOrderDTO getOrderDetail(Long orderId) {
        SeckillOrder order = seckillOrderMapper.selectById(orderId);
        if (order == null) {
            throw SeckillException.invalidParameter("订单不存在");
        }
        return convertToDTO(order);
    }

    @Override
    public SeckillOrderDTO getOrderByOrderNo(String orderNo) {
        SeckillOrder order = seckillOrderMapper.selectOne(
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SeckillOrder>()
                .eq(SeckillOrder::getOrderNo, orderNo)
        );
        if (order == null) {
            throw SeckillException.invalidParameter("订单不存在");
        }
        return convertToDTO(order);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean cancelOrder(Long orderId) {
        SeckillOrder order = seckillOrderMapper.selectById(orderId);
        if (order == null) {
            throw SeckillException.invalidParameter("订单不存在");
        }

        if (order.getStatus() == SeckillConstants.ORDER_STATUS_CANCELLED) {
            return true;
        }
        if (order.getStatus() != SeckillConstants.ORDER_STATUS_PENDING) {
            throw SeckillException.invalidParameter("仅待支付订单可以取消");
        }

        try {
            if (seckillOrderMapper.markPendingCancelled(orderId) == 0) {
                SeckillOrder latest = seckillOrderMapper.selectById(orderId);
                if (latest != null && latest.getStatus() == SeckillConstants.ORDER_STATUS_CANCELLED) {
                    return true;
                }
                throw SeckillException.invalidParameter("订单状态已变化，无法取消");
            }

            if (!restoreStockRemotely(order.getProductId(), order.getQuantity(), order.getId())) {
                throw SeckillException.systemError("库存恢复尚未完成");
            }

            order.setStatus(SeckillConstants.ORDER_STATUS_CANCELLED);
            order.setCancelTime(LocalDateTime.now());
            publishOrderCancelledEvent(order);

            log.info("订单取消成功: orderId={}, orderNo={}", orderId, order.getOrderNo());
            return true;

        } catch (SeckillException e) {
            log.error("订单取消异常: orderId={}", orderId, e);
            throw e;
        } catch (Exception e) {
            log.error("订单取消异常: orderId={}", orderId, e);
            throw SeckillException.systemError("订单取消失败");
        }
    }

    @Override
    public int cancelExpiredOrders() {
        // 查询所有超时未支付的订单
        LocalDateTime expiredTime = LocalDateTime.now()
            .minusMinutes(SeckillConstants.ORDER_TIMEOUT_MINUTES);

        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SeckillOrder> wrapper =
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SeckillOrder>()
                .eq(SeckillOrder::getStatus, SeckillConstants.ORDER_STATUS_PENDING)
                .lt(SeckillOrder::getCreateTime, expiredTime)
                .orderByAsc(SeckillOrder::getCreateTime)
                .last("LIMIT 500");

        java.util.List<SeckillOrder> expiredOrders = seckillOrderMapper.selectList(wrapper);

        int cancelCount = 0;
        for (SeckillOrder order : expiredOrders) {
            try {
                cancelOrder(order.getId());
                cancelCount++;
            } catch (Exception e) {
                log.warn("自动取消订单失败: orderId={}", order.getId(), e);
            }
        }

        log.info("自动取消订单算案完成: totalCount={}, cancelCount={}", 
            expiredOrders.size(), cancelCount);

        return cancelCount;
    }

    /**
     * 验证请求参数
     */
    private void validateRequest(ParticipateSecKillRequest request) {
        if (request.getUserId() == null || request.getUserId() <= 0) {
            throw SeckillException.invalidParameter("用户ID无效");
        }
        if (request.getProductId() == null || request.getProductId() <= 0) {
            throw SeckillException.invalidParameter("商品ID无效");
        }
        if (request.getQuantity() == null || request.getQuantity() <= 0) {
            throw SeckillException.invalidParameter("数量无效");
        }
        if (request.getRequestId() == null || request.getRequestId().trim().isEmpty()) {
            throw SeckillException.invalidParameter("请求唯一ID不能为空");
        }
    }

    private SeckillOrder findByRequestId(Long userId, Long productId, String requestId) {
        return seckillOrderMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SeckillOrder>()
                        .eq(SeckillOrder::getUserId, userId)
                        .eq(SeckillOrder::getProductId, productId)
                        .eq(SeckillOrder::getRequestId, requestId)
                        .last("LIMIT 1")
        );
    }

    /**
     * 检查用户是否超过限制
     */
    private boolean checkUserSeckillLimit(Long userId) {
        String key = SeckillConstants.USER_RATE_LIMIT_KEY + "seckill:" + userId;
        Long count = redisTemplate.execute(
                USER_ATTEMPT_LIMIT_SCRIPT,
                Collections.singletonList(key),
                String.valueOf(SeckillConstants.RATE_LIMIT_WINDOW)
        );
        if (count == null) {
            throw SeckillException.systemError("限流服务不可用");
        }
        return count <= SeckillConstants.USER_SECKILL_ATTEMPT_LIMIT;
    }

    /**
     * 遠程扣减库存 (调用商品服务内部接口)
     */
    private boolean decreaseStockRemotely(Long productId, Integer quantity, Long orderId) {
        String url = "http://seckill-product/internal/product/{id}/decreaseStock";
        Map<String, Object> body = new HashMap<>();
        body.put("quantity", quantity);
        body.put("orderId", orderId);
        try {
            Boolean result = restTemplate.postForObject(url, body, Boolean.class, productId);
            return Boolean.TRUE.equals(result);
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode() == HttpStatus.CONFLICT || e.getStatusCode() == HttpStatus.BAD_REQUEST) {
                return false;
            }
            throw e;
        }
    }

    /**
     * 遠程恢复库存 (调用商品服务内部接口)
     */
    private boolean restoreStockRemotely(Long productId, Integer quantity, Long orderId) {
        try {
            String url = "http://seckill-product/internal/product/{id}/restoreStock";
            Map<String, Object> body = new HashMap<>();
            body.put("quantity", quantity);
            body.put("orderId", orderId);
            Boolean result = restTemplate.postForObject(url, body, Boolean.class, productId);
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            log.error("远程恢复库存失败: productId={}, quantity={}", productId, quantity, e);
            return false;
        }
    }

    /**
     * 创建订单
     */
    private SeckillOrder createOrder(Long userId, Long productId, Integer quantity, String requestId) {
        BigDecimal seckillPrice = getSeckillPrice(productId);
        BigDecimal totalPrice = seckillPrice.multiply(new BigDecimal(quantity));

        SeckillOrder order = SeckillOrder.builder()
            .orderNo(IdGenerator.generateOrderId())
            .userId(userId)
            .productId(productId)
            .requestId(requestId)
            .quantity(quantity)
            .seckillPrice(seckillPrice)
            .totalPrice(totalPrice)
            .status(SeckillConstants.ORDER_STATUS_PENDING)
            .createTime(LocalDateTime.now())
            .version(0)
            .deleted(0)
            .build();

        seckillOrderMapper.insert(order);
        return order;
    }

    private BigDecimal getSeckillPrice(Long productId) {
        String url = "http://seckill-product/internal/product/{id}/seckillPrice";
        BigDecimal price = restTemplate.getForObject(url, BigDecimal.class, productId);
        if (price == null || price.compareTo(BigDecimal.ZERO) <= 0) {
            throw SeckillException.systemError("商品秒杀价不可用");
        }
        return price;
    }

    private void cancelPendingOrderAfterStockFailure(SeckillOrder order) {
        if (order == null || order.getId() == null) {
            return;
        }
        seckillOrderMapper.markPendingCancelled(order.getId());
    }

    /**
     * 发布订单创建次次事件
     */
    private void publishOrderCreatedEvent(SeckillOrder order) {
        outboxEventService.publish(
                "SECKILL_ORDER",
                String.valueOf(order.getId()),
                SeckillConstants.TOPIC_ORDER_CREATE,
                order
        );
    }

    /**
     * 发布订单取消事件
     */
    private void publishOrderCancelledEvent(SeckillOrder order) {
        outboxEventService.publish(
                "SECKILL_ORDER",
                String.valueOf(order.getId()),
                SeckillConstants.TOPIC_ORDER_CANCEL,
                order
        );
    }

    /**
     * 转换为DTO
     */
    private SeckillOrderDTO convertToDTO(SeckillOrder order) {
        if (order == null) {
            return null;
        }
        return SeckillOrderDTO.builder()
            .id(order.getId())
            .orderNo(order.getOrderNo())
            .userId(order.getUserId())
            .productId(order.getProductId())
            .quantity(order.getQuantity())
            .seckillPrice(order.getSeckillPrice())
            .totalPrice(order.getTotalPrice())
            .status(order.getStatus())
            .paymentMethod(order.getPaymentMethod())
            .phone(order.getPhone())
            .receiverName(order.getReceiverName())
            .deliveryAddress(order.getDeliveryAddress())
            .createTime(order.getCreateTime())
            .paymentTime(order.getPaymentTime())
            .build();
    }
}
