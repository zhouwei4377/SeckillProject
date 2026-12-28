-- Apply once before deploying the idempotent order outbox publisher.
-- Resolve existing duplicate aggregate/event rows before adding this index.
ALTER TABLE `outbox_event`
  ADD UNIQUE KEY `uk_outbox_aggregate_event`
  (`aggregate_type`, `aggregate_id`, `event_type`);
