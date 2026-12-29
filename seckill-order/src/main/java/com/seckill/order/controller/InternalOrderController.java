package com.seckill.order.controller;

import com.seckill.order.service.SeckillOrderService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@RestController
@RequestMapping("/internal/order")
public class InternalOrderController {

    @Resource
    private SeckillOrderService seckillOrderService;

    @Value("${seckill.internal.token:}")
    private String internalToken;

    @PostMapping("/cancelExpired")
    public int cancelExpired(@RequestHeader(value = "X-Internal-Token", required = false) String token) {
        authorize(token);
        return seckillOrderService.cancelExpiredOrders();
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
