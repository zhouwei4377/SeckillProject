package com.seckill.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.seckill.order.entity.OutboxEvent;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface OutboxEventMapper extends BaseMapper<OutboxEvent> {

    @Select("SELECT * FROM outbox_event WHERE status = #{status} ORDER BY created_at ASC LIMIT #{limit}")
    List<OutboxEvent> selectPendingByStatus(@Param("status") Integer status,
                                            @Param("limit") Integer limit);

    @Select("SELECT * FROM outbox_event WHERE status = 2 ORDER BY updated_at DESC LIMIT #{limit}")
    List<OutboxEvent> selectFailed(@Param("limit") Integer limit);

    @Select("SELECT COUNT(1) FROM outbox_event WHERE aggregate_type = #{aggregateType} " +
            "AND aggregate_id = #{aggregateId} AND event_type = #{eventType}")
    int countByAggregateAndType(@Param("aggregateType") String aggregateType,
                                @Param("aggregateId") String aggregateId,
                                @Param("eventType") String eventType);

    @Update("UPDATE outbox_event SET status = 0, retries = 0, last_error = NULL, updated_at = NOW() " +
            "WHERE status = 2 AND event_type = #{eventType}")
    int requeueFailedByEventType(@Param("eventType") String eventType);
}
