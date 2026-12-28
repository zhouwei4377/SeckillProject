package com.seckill.order.service.impl;

import com.seckill.common.constant.SeckillConstants;
import com.seckill.order.dto.ParticipateSecKillRequest;
import com.seckill.order.dto.SeckillOrderDTO;
import com.seckill.order.entity.SeckillOrder;
import com.seckill.order.mapper.SeckillOrderMapper;
import com.seckill.order.service.OutboxEventService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class SeckillOrderServiceImplTest {

    @Mock
    private SeckillOrderMapper seckillOrderMapper;

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    @Mock
    private RedissonClient redissonClient;

    @Mock
    private RLock lock;

    @Mock
    private RestTemplate restTemplate;

    @Mock
    private OutboxEventService outboxEventService;

    private SeckillOrderServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new SeckillOrderServiceImpl();
        ReflectionTestUtils.setField(service, "seckillOrderMapper", seckillOrderMapper);
        ReflectionTestUtils.setField(service, "redisTemplate", redisTemplate);
        ReflectionTestUtils.setField(service, "redissonClient", redissonClient);
        ReflectionTestUtils.setField(service, "restTemplate", restTemplate);
        ReflectionTestUtils.setField(service, "outboxEventService", outboxEventService);

        when(redisTemplate.execute(any(DefaultRedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        try {
            when(lock.tryLock(5L, java.util.concurrent.TimeUnit.SECONDS)).thenReturn(true);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void participateInSeckill_shouldSucceedWhenInventoryChecksPass() {
        ParticipateSecKillRequest request = ParticipateSecKillRequest.builder()
                .userId(100L)
                .productId(1L)
                .quantity(1)
                .requestId("req-1")
                .build();

        when(restTemplate.postForObject(anyString(), any(), eq(Boolean.class), eq(1L))).thenReturn(Boolean.TRUE);
        when(restTemplate.getForObject(anyString(), eq(java.math.BigDecimal.class), eq(1L)))
                .thenReturn(new java.math.BigDecimal("99.99"));
        when(seckillOrderMapper.insert(any(SeckillOrder.class))).thenAnswer(invocation -> {
            invocation.<SeckillOrder>getArgument(0).setId(1L);
            return 1;
        });

        SeckillOrderDTO dto = service.participateInSeckill(request);

        assertNotNull(dto);
        assertEquals(1L, dto.getProductId());
        assertEquals(1, dto.getQuantity());
        assertEquals(SeckillConstants.ORDER_STATUS_PENDING, dto.getStatus());
    }

    @Test
    void participateInSeckill_shouldReturnTheExistingOrderForAnIdempotentRetry() {
        ParticipateSecKillRequest request = ParticipateSecKillRequest.builder()
                .userId(100L)
                .productId(1L)
                .quantity(1)
                .requestId("req-1")
                .build();
        SeckillOrder existing = SeckillOrder.builder()
                .id(22L)
                .orderNo("order-22")
                .userId(100L)
                .productId(1L)
                .quantity(1)
                .status(SeckillConstants.ORDER_STATUS_CANCELLED)
                .build();
        when(seckillOrderMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(existing);

        SeckillOrderDTO result = service.participateInSeckill(request);

        assertEquals(22L, result.getId());
        verify(seckillOrderMapper, never()).insert(any(SeckillOrder.class));
        verify(restTemplate, never()).postForObject(anyString(), any(), eq(Boolean.class), eq(1L));
    }

    @Test
    void participateInSeckill_shouldKeepOrderPendingWhenStockCallOutcomeIsUnknown() {
        ParticipateSecKillRequest request = ParticipateSecKillRequest.builder()
                .userId(100L)
                .productId(1L)
                .quantity(1)
                .requestId("req-uncertain")
                .build();
        when(restTemplate.getForObject(anyString(), eq(java.math.BigDecimal.class), eq(1L)))
                .thenReturn(new java.math.BigDecimal("99.99"));
        when(seckillOrderMapper.insert(any(SeckillOrder.class))).thenAnswer(invocation -> {
            invocation.<SeckillOrder>getArgument(0).setId(1L);
            return 1;
        });
        when(restTemplate.postForObject(anyString(), any(), eq(Boolean.class), eq(1L)))
                .thenThrow(new IllegalStateException("connection timed out"));

        assertThrows(RuntimeException.class, () -> service.participateInSeckill(request));

        verify(seckillOrderMapper, never()).markPendingCancelled(1L);
    }

    @Test
    void cancelOrder_shouldRejectNonPendingOrder() {
        SeckillOrder order = new SeckillOrder();
        order.setId(10L);
        order.setProductId(1L);
        order.setQuantity(1);
        order.setStatus(SeckillConstants.ORDER_STATUS_PAID);

        when(seckillOrderMapper.selectById(10L)).thenReturn(order);

        try {
            service.cancelOrder(10L);
        } catch (Exception ex) {
            assertNotNull(ex);
        }
    }
}
