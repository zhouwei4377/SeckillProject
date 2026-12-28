package com.seckill.product.service.impl;

import com.seckill.common.constant.SeckillConstants;
import com.seckill.common.exception.SeckillException;
import com.seckill.common.util.JsonUtil;
import com.seckill.product.dto.SeckillProductDTO;
import com.seckill.product.entity.SeckillProduct;
import com.seckill.product.entity.StockChangeLog;
import com.seckill.product.mapper.SeckillProductMapper;
import com.seckill.product.mapper.StockChangeLogMapper;
import com.seckill.product.redis.RedisLuaService;
import com.seckill.product.service.SeckillProductService;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 秒杀商品服务实现
 * 核心库存防超卖逻辑
 */
@Slf4j
@Service
public class SeckillProductServiceImpl implements SeckillProductService {

    @Resource
    private SeckillProductMapper seckillProductMapper;

    @Resource
    private StockChangeLogMapper stockChangeLogMapper;

    @Resource
    private RedisTemplate<String, Object> redisTemplate;

    @Resource
    private RedissonClient redissonClient;

    @Resource
    private RedisLuaService redisLuaService;

    @Override
    public List<SeckillProductDTO> getAllSeckillProducts() {
        // 先从缓存获取
        Object cachedData = redisTemplate.opsForValue().get("seckill:product:list");
        if (cachedData != null) {
            List<SeckillProductDTO> cachedProducts =
                    JsonUtil.parseArray(cachedData.toString(), SeckillProductDTO.class);
            if (cachedProducts != null) {
                return cachedProducts;
            }
            redisTemplate.delete("seckill:product:list");
        }

        // 从数据库获取
        List<SeckillProduct> products = seckillProductMapper.selectAllSeckillProducts();
        List<SeckillProductDTO> dtoList = products.stream()
            .map(this::convertToDTO)
            .collect(Collectors.toList());

        // 缓存结果 (24小时)
        redisTemplate.opsForValue().set(
            "seckill:product:list",
            JsonUtil.toJsonString(dtoList),
            SeckillConstants.CACHE_EXPIRE_HOURS,
            TimeUnit.HOURS
        );

        return dtoList;
    }

    @Override
    public SeckillProductDTO getSeckillProductDetail(Long productId) {
        String cacheKey = SeckillConstants.SECKILL_PRODUCT_KEY + productId;

        // 从缓存获取
        Object cachedData = redisTemplate.opsForValue().get(cacheKey);
        if (cachedData != null) {
            SeckillProductDTO cachedProduct =
                    JsonUtil.parseObject(cachedData.toString(), SeckillProductDTO.class);
            if (cachedProduct != null) {
                return cachedProduct;
            }
            redisTemplate.delete(cacheKey);
        }

        // 从数据库获取
        SeckillProduct product = seckillProductMapper.selectById(productId);
        if (product == null) {
            throw SeckillException.invalidParameter("商品不存在");
        }

        SeckillProductDTO dto = convertToDTO(product);

        // 缓存商品信息
        redisTemplate.opsForValue().set(
            cacheKey,
            JsonUtil.toJsonString(dto),
            SeckillConstants.CACHE_EXPIRE_HOURS,
            TimeUnit.HOURS
        );

        return dto;
    }

    @Override
    public BigDecimal getSeckillPrice(Long productId) {
        SeckillProduct product = seckillProductMapper.selectById(productId);
        if (product == null || (product.getDeleted() != null && product.getDeleted() != 0)
                || product.getSeckillPrice() == null
                || product.getSeckillPrice().compareTo(BigDecimal.ZERO) <= 0) {
            throw SeckillException.invalidParameter("商品秒杀价不可用");
        }
        return product.getSeckillPrice();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean decreaseStock(Long productId, Integer quantity, Long orderId) {
        if (productId == null || productId <= 0 || quantity == null || quantity <= 0
                || orderId == null || orderId <= 0) {
            throw SeckillException.invalidParameter("商品、数量或订单参数无效");
        }

        StockChangeLog previous = findOrderStockChange(orderId, 1);
        if (previous != null) {
            if (!productId.equals(previous.getProductId()) || !quantity.equals(previous.getChangeQuantity())) {
                throw SeckillException.invalidParameter("订单库存扣减参数不一致");
            }
            return true;
        }

        String stockKey = SeckillConstants.PRODUCT_STOCK_KEY + productId;
        boolean redisDecremented = false;
        try {
            // 第一步：Redis快速路径 (原子Lua脚本)
            Long luaRes = redisLuaService.decrForOrder(stockKey, quantity, orderId);

            if (luaRes == null) {
                throw SeckillException.systemError("库存服务异常");
            }

            if (luaRes == -2L) {
                throw SeckillException.systemError("库存缓存未初始化");
            }

            if (luaRes == -3L) {
                throw SeckillException.invalidParameter("订单库存扣减参数不一致");
            }

            if (luaRes == -1L) {
                throw SeckillException.stockInsufficient();
            }

            if (luaRes < 0) {
                throw SeckillException.systemError("库存扣减脚本返回未知结果");
            }
            redisDecremented = true;

            // 第二步：库存预警检查
            SeckillProduct product = seckillProductMapper.selectById(productId);
            if (product == null) {
                redisDecremented = false;
                rollbackRedisDebit(stockKey, quantity, orderId, null);
                throw SeckillException.invalidParameter("商品不存在");
            }
            LocalDateTime now = LocalDateTime.now();
            if (product.getStartTime() == null || product.getEndTime() == null
                    || now.isBefore(product.getStartTime()) || now.isAfter(product.getEndTime())) {
                redisDecremented = false;
                rollbackRedisDebit(stockKey, quantity, orderId, null);
                if (product.getStartTime() != null && now.isBefore(product.getStartTime())) {
                    throw SeckillException.seckillNotStart();
                }
                throw SeckillException.seckillEnded();
            }
            if (product.getDeleted() != null && product.getDeleted() != 0) {
                redisDecremented = false;
                rollbackRedisDebit(stockKey, quantity, orderId, null);
                throw SeckillException.invalidParameter("商品已下架");
            }
            if (product.getStatus() != null
                    && product.getStatus() != SeckillConstants.SECKILL_STATUS_IN_PROGRESS) {
                redisDecremented = false;
                rollbackRedisDebit(stockKey, quantity, orderId, null);
                if (product.getStatus() == SeckillConstants.SECKILL_STATUS_NOT_START) {
                    throw SeckillException.seckillNotStart();
                }
                if (product.getStatus() == SeckillConstants.SECKILL_STATUS_ENDED) {
                    throw SeckillException.seckillEnded();
                }
                if (product.getStatus() == SeckillConstants.SECKILL_STATUS_SOLD_OUT) {
                    throw SeckillException.stockInsufficient();
                }
                throw SeckillException.invalidParameter("秒杀商品状态无效");
            }

            int warningStock = (int) (product.getInitialStock() * 
                SeckillConstants.STOCK_WARNING_PERCENTAGE / 100);
            if (luaRes < warningStock) {
                log.warn("商品库存预警：productId={}, remainStock={}", productId, luaRes);
            }

            // 第三步：数据库CAS更新 (二次验证)
            int version = product.getStockVersion();
            int updateCount = seckillProductMapper.decreaseStockByVersion(
                productId, quantity, version
            );

            if (updateCount == 0) {
                StockChangeLog concurrentDebit = findOrderStockChange(orderId, 1);
                if (concurrentDebit != null
                        && productId.equals(concurrentDebit.getProductId())
                        && quantity.equals(concurrentDebit.getChangeQuantity())) {
                    return true;
                }
                redisDecremented = false;
                rollbackRedisDebit(stockKey, quantity, orderId, null);
                throw SeckillException.stockInsufficient();
            }

            // 第四步：记录库存变更日志
            recordStockChange(productId, quantity, product.getCurrentStock(), 
                product.getCurrentStock() - quantity, 1, orderId);

            log.info("库存扣减成功：productId={}, quantity={}, orderId={}", 
                productId, quantity, orderId);

            return true;

        } catch (SeckillException e) {
            if (redisDecremented) {
                rollbackRedisDebit(stockKey, quantity, orderId, e);
            }
            throw e;
        } catch (Exception e) {
            if (redisDecremented) {
                StockChangeLog committedDebit = findOrderStockChange(orderId, 1);
                if (committedDebit == null) {
                    rollbackRedisDebit(stockKey, quantity, orderId, e);
                }
            }
            log.error("库存扣减异常：productId={}, quantity={}", productId, quantity, e);
            throw SeckillException.systemError("库存扣减失败，请稍后重试");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean restoreStock(Long productId, Integer quantity, Long orderId) {
        if (productId == null || productId <= 0 || quantity == null || quantity <= 0
                || orderId == null || orderId <= 0) {
            throw SeckillException.invalidParameter("商品、数量或订单参数无效");
        }

        StockChangeLog restored = findOrderStockChange(orderId, 2);
        if (restored != null) {
            if (!productId.equals(restored.getProductId()) || !quantity.equals(restored.getChangeQuantity())) {
                throw SeckillException.invalidParameter("订单库存恢复参数不一致");
            }
            return true;
        }

        StockChangeLog debit = findOrderStockChange(orderId, 1);
        if (debit == null) {
            Long restoredStock = redisLuaService.rollbackOrderDecr(
                    SeckillConstants.PRODUCT_STOCK_KEY + productId, quantity, orderId);
            if (restoredStock == null || restoredStock < 0) {
                throw SeckillException.systemError("Redis库存预留回滚失败");
            }
            return true;
        }
        if (!productId.equals(debit.getProductId()) || !quantity.equals(debit.getChangeQuantity())) {
            throw SeckillException.invalidParameter("订单库存扣减参数不一致");
        }

        try {
            // 恢复数据库库存
            int updateCount = seckillProductMapper.increaseStock(productId, quantity);

            if (updateCount > 0) {
                SeckillProduct product = seckillProductMapper.selectById(productId);
                recordStockChange(productId, quantity, product.getCurrentStock() - quantity,
                    product.getCurrentStock(), 2, orderId);

                // Redis is updated only after the database accepts the compensating operation.
                String stockKey = SeckillConstants.PRODUCT_STOCK_KEY + productId;
                Long redisStock = redisLuaService.restoreForOrder(stockKey, quantity, orderId);
                if (redisStock == null || redisStock < 0) {
                    throw SeckillException.systemError("Redis库存恢复失败");
                }

                log.info("库存恢复成功：productId={}, quantity={}", productId, quantity);
                return true;
            }

            return false;
        } catch (Exception e) {
            log.error("库存恢复异常：productId={}, quantity={}", productId, quantity, e);
            throw SeckillException.systemError("库存恢复失败");
        }
    }

    private StockChangeLog findOrderStockChange(Long orderId, Integer changeType) {
        return stockChangeLogMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<StockChangeLog>()
                        .eq(StockChangeLog::getOrderId, orderId)
                        .eq(StockChangeLog::getChangeType, changeType)
                        .last("LIMIT 1")
        );
    }

    private void rollbackRedisDebit(String stockKey, Integer quantity, Long orderId, Exception cause) {
        try {
            Long restoredStock = redisLuaService.rollbackOrderDecr(stockKey, quantity, orderId);
            if (restoredStock == null || restoredStock < 0) {
                throw new IllegalStateException("Redis debit rollback returned an invalid stock value");
            }
        } catch (Exception rollbackException) {
            if (cause != null) {
                cause.addSuppressed(rollbackException);
            }
            log.error("Redis库存扣减回滚失败: orderId={}, stockKey={}", orderId, stockKey, rollbackException);
            throw SeckillException.systemError("库存回滚失败，需人工核对");
        }
    }

    @Override
    @Scheduled(initialDelayString = "${seckill.product.cache-warmup-initial-delay:1000}",
            fixedDelayString = "${seckill.product.cache-warmup-delay:60000}")
    public void warmUpCache() {
        log.info("开始预热缓存...");
        try {
            List<SeckillProduct> products = seckillProductMapper.selectAllSeckillProducts();
            List<SeckillProductDTO> productDtos = products.stream()
                    .map(this::convertToDTO)
                    .collect(Collectors.toList());

            for (int i = 0; i < products.size(); i++) {
                SeckillProduct product = products.get(i);
                // 预热商品信息缓存
                String productKey = SeckillConstants.SECKILL_PRODUCT_KEY + product.getId();
                redisTemplate.opsForValue().set(
                    productKey,
                    JsonUtil.toJsonString(productDtos.get(i)),
                    SeckillConstants.CACHE_EXPIRE_HOURS,
                    TimeUnit.HOURS
                );

                // 预热库存缓存
                String stockKey = SeckillConstants.PRODUCT_STOCK_KEY + product.getId();
                redisTemplate.opsForValue().setIfAbsent(
                    stockKey,
                    String.valueOf(product.getCurrentStock()),
                    SeckillConstants.CACHE_EXPIRE_HOURS,
                    TimeUnit.HOURS
                );
                redisTemplate.expire(
                        stockKey,
                        SeckillConstants.CACHE_EXPIRE_HOURS,
                        TimeUnit.HOURS
                );
            }
            redisTemplate.opsForValue().set(
                    "seckill:product:list",
                    JsonUtil.toJsonString(productDtos),
                    SeckillConstants.CACHE_EXPIRE_HOURS,
                    TimeUnit.HOURS
            );

            log.info("缓存预热完成，共预热 {} 个商品", products.size());
        } catch (Exception e) {
            log.error("缓存预热失败", e);
            throw SeckillException.systemError("缓存预热失败");
        }
    }

    @Override
    @Scheduled(fixedDelayString = "${seckill.product.status-refresh-delay:30000}")
    public void refreshSeckillStatus() {
        int updated = seckillProductMapper.refreshSeckillStatus();
        log.info("秒杀活动状态刷新完成: updated={}", updated);
    }

    /**
     * 转换为DTO
     */
    private SeckillProductDTO convertToDTO(SeckillProduct product) {
        if (product == null) {
            return null;
        }

        LocalDateTime now = LocalDateTime.now();
        int status = product.getStatus();

        // 检查秒杀状态
        if (now.isBefore(product.getStartTime())) {
            status = SeckillConstants.SECKILL_STATUS_NOT_START;
        } else if (now.isAfter(product.getEndTime())) {
            status = SeckillConstants.SECKILL_STATUS_ENDED;
        } else if (product.getCurrentStock() <= 0) {
            status = SeckillConstants.SECKILL_STATUS_SOLD_OUT;
        } else {
            status = SeckillConstants.SECKILL_STATUS_IN_PROGRESS;
        }

        // 计算折扣率
        double discountRate = product.getSeckillPrice().doubleValue() / 
            product.getOriginalPrice().doubleValue() * 100;

        // 计算剩余时间
        int remainingTime = 0;
        if (status == SeckillConstants.SECKILL_STATUS_IN_PROGRESS) {
            remainingTime = (int) java.time.temporal.ChronoUnit.SECONDS.between(now, product.getEndTime());
        }

        return SeckillProductDTO.builder()
            .id(product.getId())
            .name(product.getName())
            .description(product.getDescription())
            .originalPrice(product.getOriginalPrice())
            .seckillPrice(product.getSeckillPrice())
            .initialStock(product.getInitialStock())
            .currentStock(product.getCurrentStock())
            .soldQuantity(product.getSoldQuantity())
            .startTime(product.getStartTime())
            .endTime(product.getEndTime())
            .status(status)
            .imageUrl(product.getImageUrl())
            .discountRate(discountRate)
            .remainingTime(remainingTime)
            .isSoldOut(product.getCurrentStock() <= 0)
            .build();
    }

    /**
     * 记录库存变更日志
     */
    private void recordStockChange(Long productId, Integer quantity,
                                    Integer stockBefore, Integer stockAfter,
                                    Integer changeType, Long orderId) {
        StockChangeLog log = StockChangeLog.builder()
            .productId(productId)
            .changeType(changeType)
            .changeQuantity(quantity)
            .stockBefore(stockBefore)
            .stockAfter(stockAfter)
            .orderId(orderId)
            .operator("SYSTEM")
            .createTime(LocalDateTime.now())
            .build();

        stockChangeLogMapper.insert(log);
    }
}
