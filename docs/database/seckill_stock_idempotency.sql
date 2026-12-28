-- Apply once before deploying the idempotent stock API.
-- Resolve any existing duplicate (order_id, change_type) rows before adding this index.
ALTER TABLE `t_stock_change_log`
  ADD UNIQUE KEY `uk_stock_change_order_type` (`order_id`, `change_type`);
