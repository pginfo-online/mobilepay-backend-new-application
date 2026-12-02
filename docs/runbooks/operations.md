# MobilePay operations

## Configure a deployment

1. Provision PostgreSQL, Redis and RabbitMQ with private addresses. Apply Flyway under the database migration role, then apply runtime grants. Enable TLS, set resource limits, and configure monitored backups.
2. Store the AES key, provider credentials, and webhook secrets in the deployment secret store. Configure test accounts, Payonclick approved static egress and permissions, Cashfree automatic capture, and verified outbound SMTP. Register callback routes with both providers.
3. Start staging with the management listener accessible to Prometheus on port 9091. Keep local Compose and its development passwords confined to a workstation. Use external alert routing and restrict dashboard access.
4. Keep `MOBILEPAY_MONEY_ENABLED=false` until approved to move funds. During an incident, set `MOBILEPAY_NEW_ORDERS_ENABLED=false` to pause new orders while retaining webhook processing, fulfillment recovery, and refunds. Keep a worker-enabled instance available.
5. Verify a known prepaid recharge, DTH recharge, fetched BBPS bill and approved ad-hoc BBPS bill in the agreed test environment. Cover a pending provider response, cancellation, customer refund, callback replay, and mismatched evidence. Check merchant and bank statements before financial production release.

## Switching the payment gateway

Pause new orders on the existing deployment. Allow pending checkouts, refunds and refundable gifts to settle, and reconcile remaining exceptions against the original merchant account. Historical ledger entries retain their original clearing account. New Android checkout requires the updated app and backend together.

Apply migrations through V10 and the runtime grants. Set `CASHFREE_KEY_ID`, `CASHFREE_KEY_SECRET` and `CASHFREE_ENVIRONMENT` on both API and worker. Use `sandbox` for acceptance testing and `production` for the live account. Set `CASHFREE_WEBHOOK_URL` to the public HTTPS endpoint that forwards to `/webhooks/cashfree`. Register the same URL in the matching Cashfree merchant dashboard with version 2025-01-01. Subscribe to payment success and dispute created, updated and closed events. Verify delivery and enable new orders after an approved end-to-end checkout and refund.

## Investigate a stuck payment

Check `payment`, `payment_work`, `audit_event`, `ledger_posting` and `reconciliation_issue` using the MobilePay UUID. The UUID is the Payonclick `client_reference` and Cashfree merchant order and refund ID. A Cashfree capture can only be recorded from a verified API read. For an unknown Payonclick submission, use the original UUID, wait for normal propagation, then look up the Payonclick reference. The first BBPS status check waits 120 seconds. A 404 after an uncertain call supplies no proof that the payment was never accepted. Never issue another payment solely to recover an unresolved result.

`GET /api/v1/admin/reconciliation/issues` displays known exceptions. Operations staff can requeue eligible lookups for eligible review jobs through `POST /api/v1/admin/reconciliation/{paymentId}/replay-read`. The replay route schedules provider reads against the original references. A confirmed outcome may advance the normal payment or refund workflow. An unknown Cashfree refund with no local refund ID requires reconciliation against the original capture and merchant refund ID before an operator takes any action. An unknown complaint outcome needs support review against the provider reference. Use the complaint queue to record that review. Finance staff can inspect Cashfree disputes and their response deadlines. [Admin API and access](../admin-module.md)

## Broker and Cloudinary

The broker delivery contains a payment UUID and outbox event type. The PostgreSQL scheduler can claim due work when RabbitMQ is unavailable. Monitor the oldest unpublished event, queue depth, and dead-letter queue. Restore broker connectivity, verify publisher confirms and queue bindings, then allow outbox delivery to catch up. A deliberate broker replay should republish only valid stored events. A duplicate event cannot acquire the same active database lease.

With Cloudinary credentials, successful payment receipts are encrypted before upload to an authenticated raw asset under a stable ID. Cloudinary uploads run separately from payment jobs. Use the authenticated MobilePay receipt endpoint for customer retrieval. Monitor `receipt_archive` for failed archives. Keep asset access restricted to approved service accounts.

## Validate capacity and recovery

Run `./mvnw -B clean verify` with Docker or isolated test services. Use the k6 history scenario against a seeded staging dataset with a test access token. Replace its operation mix with the measured traffic mix before capacity sign-off. Simulate provider slowdowns, duplicate and reordered callbacks, a lost commit response, RabbitMQ downtime, Redis failure, and loss of a PostgreSQL primary. Track provider quota, API p95/p99 latency, Hikari saturation, lock waits, oldest work, queue depth, and unresolved money. Restore a fresh backup and PITR point in an isolated network and verify journal and provider reconciliation before opening traffic.

## Payment notifications

Apply Flyway V2 and the current runtime grants before rolling out the notification API. The inbox reads committed outbox transitions, so it works independently of RabbitMQ publication and FCM delivery.

To enable FCM, set `FIREBASE_PUSH_ENABLED=true`, set `FIREBASE_PROJECT_ID` to the project configured in the Android build, and provide Application Default Credentials with permission to send FCM messages for that project. Use the deployment's workload identity or a mounted credential file. Keep the credential out of app builds and source control. Monitor `mobilepay.push.delivery` and the number and age of rows due in `notification_push`. Messages are retried with bounded backoff and may be delivered more than once. Revoked or expired sessions lose device delivery eligibility.

[Beginners' guide to FCM HTTP v1 authentication](https://firebase.google.com/docs/cloud-messaging/send/v1-api)
