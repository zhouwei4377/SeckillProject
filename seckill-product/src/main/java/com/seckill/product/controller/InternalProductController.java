package com.seckill.product.controller;

import com.seckill.product.service.SeckillProductService;
import com.seckill.common.exception.SeckillException;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.server.ResponseStatusException;

import javax.annotation.Resource;
import javax.validation.Valid;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Positive;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 内部调用的商品相关接口（服务间调用）
 */
@Slf4j
@RestController
@RequestMapping("/internal/product")
public class InternalProductController {

    @Resource
    private SeckillProductService seckillProductService;

    @Value("${seckill.internal.token:}")
    private String internalToken;

    @GetMapping("/{productId}/seckillPrice")
    public ResponseEntity<java.math.BigDecimal> getSeckillPrice(
            @PathVariable("productId") Long productId,
            @RequestHeader(value = "X-Internal-Token", required = false) String token) {
        authorize(token);
        try {
            return ResponseEntity.ok(seckillProductService.getSeckillPrice(productId));
        } catch (SeckillException e) {
            log.warn("内部查询秒杀价被业务规则拒绝 productId={}, code={}", productId, e.getErrorCode());
            return ResponseEntity.status(e.getHttpStatus()).build();
        } catch (Exception e) {
            log.warn("内部查询秒杀价异常 productId={}, err={}", productId, e.getMessage());
            return ResponseEntity.status(500).build();
        }
    }

    @PostMapping("/{productId}/decreaseStock")
    public ResponseEntity<Boolean> decreaseStock(@PathVariable("productId") Long productId,
                                                 @RequestHeader(value = "X-Internal-Token", required = false) String token,
                                                 @Valid @RequestBody DecreaseStockRequest req) {
        authorize(token);
        try {
            boolean ok = seckillProductService.decreaseStock(productId, req.getQuantity(), req.getOrderId());
            return ResponseEntity.ok(ok);
        } catch (SeckillException e) {
            log.warn("内部扣减库存被业务规则拒绝 productId={}, quantity={}, code={}",
                    productId, req == null ? null : req.getQuantity(), e.getErrorCode());
            return ResponseEntity.status(e.getHttpStatus()).body(false);
        } catch (Exception e) {
            log.warn("内部扣减库存异常 productId={}, quantity={}, err={}",
                    productId, req == null ? null : req.getQuantity(), e.getMessage());
            return ResponseEntity.status(500).body(false);
        }
    }

    @PostMapping("/{productId}/restoreStock")
    public ResponseEntity<Boolean> restoreStock(@PathVariable("productId") Long productId,
                                                @RequestHeader(value = "X-Internal-Token", required = false) String token,
                                                @Valid @RequestBody RestoreStockRequest req) {
        authorize(token);
        try {
            boolean ok = seckillProductService.restoreStock(productId, req.getQuantity(), req.getOrderId());
            return ResponseEntity.ok(ok);
        } catch (Exception e) {
            log.warn("内部恢复库存异常 productId={}, quantity={}, err={}",
                    productId, req == null ? null : req.getQuantity(), e.getMessage());
            return ResponseEntity.status(500).body(false);
        }
    }

    @Data
    public static class DecreaseStockRequest {
        @NotNull
        @Min(1)
        private Integer quantity;

        @NotNull
        @Positive
        private Long orderId;
    }

    @Data
    public static class RestoreStockRequest {
        @NotNull
        @Min(1)
        private Integer quantity;

        @NotNull
        @Positive
        private Long orderId;
    }

    private void authorize(String token) {
        if (internalToken == null || internalToken.trim().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "internal service token is not configured");
        }
        if (token == null || !MessageDigest.isEqual(
                internalToken.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid internal service token");
        }
    }
}
