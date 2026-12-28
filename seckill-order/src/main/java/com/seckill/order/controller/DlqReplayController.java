package com.seckill.order.controller;

import com.seckill.order.service.DlqReplayService;
import com.seckill.order.service.OutboxEventService;
import com.seckill.order.entity.OutboxEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

@RestController
@RequestMapping("/api/admin")
public class DlqReplayController {

    @Resource
    private DlqReplayService dlqReplayService;

    @Resource
    private OutboxEventService outboxEventService;

    @Value("${seckill.admin.token:}")
    private String adminToken;

    @GetMapping("/dlq")
    public ResponseEntity<List<OutboxEvent>> listDlq(HttpServletRequest request) {
        authorize(request.getHeader("X-Admin-Token"));
        return ResponseEntity.ok(outboxEventService.fetchFailedEvents(100));
    }

    @PostMapping("/dlq/replay/{eventType}")
    public ResponseEntity<String> replay(@PathVariable String eventType, HttpServletRequest request) {
        authorize(request.getHeader("X-Admin-Token"));
        dlqReplayService.replay(eventType);
        return ResponseEntity.ok("failed outbox events requeued for " + eventType);
    }

    private void authorize(String presentedToken) {
        if (adminToken == null || adminToken.trim().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "admin API is not configured");
        }
        if (presentedToken == null || !MessageDigest.isEqual(
                adminToken.getBytes(StandardCharsets.UTF_8),
                presentedToken.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid admin token");
        }
    }
}
