# PostgreSQL

The Flyway migration creates the schema, unique financial references, customer indexes, outbox scheduler indexes and database-enforced status transitions. The journal table stores one debit account, one credit account, and one positive paise amount per economic event. The `ledger_posting` view emits matching signed entries. Triggers prevent updates, deletes and truncation for ledger, audit and imported settlement evidence. The runtime role also lacks those privileges.

## Roles and migrations

Provision a database owner or restricted schema owner for migration, a separate `mobilepay_runtime` login, and an operations role for approvals and read-only access. Set passwords or workload identities through the deployment platform. Run Flyway under the migration role using the files in `src/main/resources/db/migration`. The migration tool must keep Flyway history and use the documented schema. Apply `deployment/database/grants.sql` as the schema owner after each migration and run the application under the restricted role. The `prod` profile defaults Flyway off. Local Compose enables Flyway for fast iteration.

Enable encrypted backups, off-site retention and WAL archiving/PITR. Monitor replication lag and reserve PostgreSQL connections for operations. Start by budgeting Hikari pool limits across all API and worker replicas. Collect query plans and transaction write volume before deciding on partitioning. Restore into an isolated environment, validate journal balance and reference uniqueness, then verify old pending payments against provider records before enabling writes.

## Settlement evidence

Admin exports map gateway and provider activity to the stable MobilePay payment ID. Normalize each settlement line to a source, immutable evidence ID, payment UUID, status, external reference, gross INR paise, and event time. Derive the bank’s per-capture gross allocation using its authorized settlement reports and fee adjustments. Feed normalized lines to `POST /api/v1/admin/reconciliation/evidence`. Evidence is immutable and uses a unique source/id key. Matching verifies external reference, amount, and the corresponding local journal entry. The import response also flags evidence without a local payment and duplicates. Query `GET /api/v1/admin/reconciliation/{paymentId}/coverage` for expected evidence that has yet to be imported. Provider rows use `DEBITED` for the gross debit and `REFUNDED` for a confirmed reversal. Store the raw exports under controlled access and compare expected capture and refund populations against import coverage.

Capture, fulfillment and reversal are distinct from the later bank settlement. Gateway fees, settlement timing and non-INR settlement contracts require their own accounting rules. Normalize those with the financial operator before enabling automated reconciliation.
