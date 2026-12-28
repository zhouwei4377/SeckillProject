package com.seckill.order.service.impl;

import com.seckill.order.mapper.OutboxEventMapper;
import com.seckill.order.service.DlqReplayService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
@Slf4j
@Service
public class DlqReplayServiceImpl implements DlqReplayService {

    @Resource
    private OutboxEventMapper outboxEventMapper;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void replay(String eventType) {
        if (eventType == null || eventType.trim().isEmpty()) {
            throw new IllegalArgumentException("eventType is required");
        }
        int requeued = outboxEventMapper.requeueFailedByEventType(eventType);
        log.info("Outbox replay queued: eventType={}, count={}", eventType, requeued);
    }
}
