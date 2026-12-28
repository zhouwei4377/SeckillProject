package com.seckill.product.redis;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

/**
 * Redis Lua 脚本执行服务
 */
@Component
public class RedisLuaService {

    @Resource
    private RedisTemplate<String, Object> redisTemplate;

    private DefaultRedisScript<Long> decrScript;
    private DefaultRedisScript<Long> incrScript;
    private DefaultRedisScript<Long> orderDecrScript;
    private DefaultRedisScript<Long> orderRestoreScript;
    private DefaultRedisScript<Long> rollbackOrderDecrScript;

    @PostConstruct
    public void init() throws Exception {
        decrScript = new DefaultRedisScript<>();
        decrScript.setResultType(Long.class);
        org.springframework.core.io.Resource r = new ClassPathResource("scripts/seckill_decr.lua");
        try (InputStream in = r.getInputStream()) {
            byte[] bs = readAllBytes(in);
            String script = new String(bs, StandardCharsets.UTF_8);
            decrScript.setScriptText(script);
        }

        incrScript = new DefaultRedisScript<>();
        incrScript.setResultType(Long.class);
        org.springframework.core.io.Resource r2 = new ClassPathResource("scripts/seckill_revert.lua");
        try (InputStream in = r2.getInputStream()) {
            byte[] bs = readAllBytes(in);
            String script = new String(bs, StandardCharsets.UTF_8);
            incrScript.setScriptText(script);
        }

        orderDecrScript = loadScript("scripts/seckill_order_decr.lua");
        orderRestoreScript = loadScript("scripts/seckill_order_restore.lua");
        rollbackOrderDecrScript = loadScript("scripts/seckill_order_rollback.lua");
    }

    private byte[] readAllBytes(InputStream inputStream) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int read;
        while ((read = inputStream.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    public Long decr(String stockKey, int qty) {
        return redisTemplate.execute(decrScript, Collections.singletonList(stockKey), String.valueOf(qty));
    }

    public Long incr(String stockKey, int qty) {
        return redisTemplate.execute(incrScript, Collections.singletonList(stockKey), String.valueOf(qty));
    }

    public Long decrForOrder(String stockKey, int qty, Long orderId) {
        String dedupKey = orderKey(stockKey, "order-debit", orderId);
        return redisTemplate.execute(orderDecrScript, Arrays.asList(stockKey, dedupKey), String.valueOf(qty));
    }

    public Long restoreForOrder(String stockKey, int qty, Long orderId) {
        String dedupKey = orderKey(stockKey, "order-restore", orderId);
        return redisTemplate.execute(orderRestoreScript, Arrays.asList(stockKey, dedupKey), String.valueOf(qty));
    }

    public Long rollbackOrderDecr(String stockKey, int qty, Long orderId) {
        String dedupKey = orderKey(stockKey, "order-debit", orderId);
        return redisTemplate.execute(rollbackOrderDecrScript, Arrays.asList(stockKey, dedupKey), String.valueOf(qty));
    }

    private String orderKey(String stockKey, String operation, Long orderId) {
        // Keep Lua's multi-key operations in the same Redis Cluster hash slot as the stock key.
        return "{" + stockKey + "}:" + operation + ":" + orderId;
    }

    private DefaultRedisScript<Long> loadScript(String path) throws Exception {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setResultType(Long.class);
        org.springframework.core.io.Resource resource = new ClassPathResource(path);
        try (InputStream inputStream = resource.getInputStream()) {
            script.setScriptText(new String(readAllBytes(inputStream), StandardCharsets.UTF_8));
        }
        return script;
    }
}
