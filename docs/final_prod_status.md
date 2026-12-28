# Production Readiness Status

The repository contains production-oriented patterns, but it is **not yet approved for real production traffic**. The changes in progress harden the seckill order/inventory path; they do not replace staging acceptance, security review, or operational readiness work.

## Implemented or being hardened

- Redis Lua stock reservation, rollback, and restore operations keyed by order ID
- Database stock change records and CAS inventory updates
- Request idempotency and a per-user/product distributed lock in order creation
- Durable order-created/cancelled events through the Outbox
- Bounded Outbox retry and authenticated failed-event inspection/replay
- Internal order-to-product token validation
- Java 8 CI workflow and focused regression tests

Existing databases require the SQL constraints documented in `prod-ready-runbook.md`; the repository does not currently execute migrations automatically.

## Remaining production gates

- Authenticate public user APIs; do not trust the request body's `userId`
- Verify payment-provider signatures and amounts, and implement late-payment refund handling
- Replace placeholder payment and scheduled-job logic with provider-backed workflows
- Add production metrics, alerting, tracing, and tested recovery runbooks
- Run Java 8 CI, staging load tests, concurrency/failure tests, and disaster-recovery exercises
- Complete a security review and validate secrets, network policies, TLS, backups, and Redis/MySQL/Kafka HA settings
