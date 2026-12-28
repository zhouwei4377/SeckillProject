package com.seckill.product.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.seckill.product.entity.StockChangeLog;
import com.seckill.product.mapper.SeckillProductMapper;
import com.seckill.product.mapper.StockChangeLogMapper;
import com.seckill.product.redis.RedisLuaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillProductServiceImplTest {

    @Mock
    private SeckillProductMapper seckillProductMapper;

    @Mock
    private StockChangeLogMapper stockChangeLogMapper;

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    @Mock
    private RedisLuaService redisLuaService;

    private SeckillProductServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new SeckillProductServiceImpl();
        ReflectionTestUtils.setField(service, "seckillProductMapper", seckillProductMapper);
        ReflectionTestUtils.setField(service, "stockChangeLogMapper", stockChangeLogMapper);
        ReflectionTestUtils.setField(service, "redisTemplate", redisTemplate);
        ReflectionTestUtils.setField(service, "redisLuaService", redisLuaService);
    }

    @Test
    void decreaseStock_shouldNotDeductRedisTwiceForAnExistingOrderReservation() {
        StockChangeLog existing = StockChangeLog.builder()
                .orderId(11L)
                .productId(9L)
                .changeType(1)
                .changeQuantity(3)
                .build();
        when(stockChangeLogMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(existing);

        assertTrue(service.decreaseStock(9L, 3, 11L));

        verify(redisLuaService, never()).decrForOrder(anyString(), anyInt(), org.mockito.ArgumentMatchers.eq(11L));
        verify(seckillProductMapper, never()).decreaseStockByVersion(any(), any(), any());
    }

    @Test
    void restoreStock_shouldNotRestoreRedisTwiceForAnExistingOrderRelease() {
        StockChangeLog existing = StockChangeLog.builder()
                .orderId(11L)
                .productId(9L)
                .changeType(2)
                .changeQuantity(3)
                .build();
        when(stockChangeLogMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(existing);

        assertTrue(service.restoreStock(9L, 3, 11L));

        verify(redisLuaService, never()).restoreForOrder(anyString(), anyInt(), org.mockito.ArgumentMatchers.eq(11L));
        verify(seckillProductMapper, never()).increaseStock(any(), any());
    }
}
