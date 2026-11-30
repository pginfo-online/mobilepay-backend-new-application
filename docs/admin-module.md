# MobilePay Admin API

The Admin Module runs in the MobilePay Spring Boot application and uses the same PostgreSQL database, Redis rate limiter, provider clients, and audit trail. Its routes share the existing `/api/v1/admin` namespace.

## Existing backend and design

| Existing capability | Admin integration |
| --- | --- |
| Customer accounts, PBKDF2 credentials, opaque bearer sessions, and email verification | Workforce authentication uses a dedicated IdP and a PostgreSQL staff directory. Support can find customers using a UUID or an exact email lookup, and operations can restrict new orders. |
| Razorpay capture verification and Payonclick prepaid, DTH, and BBPS fulfillment | Search across payments, inspect worker status, and follow order, capture, provider, and refund references. |
| Automatic Razorpay refunds after verified failure or reversal, with durable work stages | Monitor refund candidates and outcomes. Quarantined jobs with a known refund reference can re-enter the existing verification workflow. |
| Immutable INR ledger and normalized settlement evidence | Report on booked events, inspect journal entries, import and review evidence, and track reconciliation gaps. |
| Customer-initiated BBPS complaints | Support can inspect registration and live provider status and track an internal review state. |
| Razorpay merchant gateway account | View Razorpay disputes linked to local captures, including response deadlines and deducted amounts. |
| Audit and Redis rate limits | Attribute staff access and changes to staff identities. Sensitive changes use reason codes and transactional audit records. |

The platform research used published merchant tools as a reference for the capabilities of an internal operations API.

| Platform | Published capabilities and MobilePay design decision |
| --- | --- |
| PhonePe Business | Transaction and settlement history, analytics, reconciliation, and merchant support informed the dashboard, evidence coverage, and investigation tools. [PhonePe Business analytics and support](https://www.phonepe.com/blog/merchant-solution/why-more-merchants-are-choosing-phonepe-a-smarter-way-to-do-business/) |
| Paytm for Business | Delegated roles, transaction/refund/settlement/dispute reports, and chargeback evidence submission informed the workforce directory, refund and reconciliation views, and separate dispute queue. [Paytm roles](https://business.paytm.com/support/can-i-have-multiple-user-who-can-access-my-merchant-dashboard-) · [Paytm reports](https://business.paytm.com/support/what-all-reports-are-available-on-merchant-dashboard-) · [Paytm chargeback support](https://business.paytm.com/support/how-can-i-share-the-proof-against-chargeback-raised) |
| Razorpay | Payment detail, settlements, refund actions, 2FA, least-privilege dashboard access, and dispute deadlines informed the operational views and staff authentication. [Payment dashboard](https://razorpay.com/docs/payments/payments/dashboard/) · [Security checklist](https://razorpay.com/security/checklist) · [Disputes API](https://razorpay.com/docs/api/disputes/fetch-all) |
| Stripe | Role-based team access informed the separation of staff administration, operational work, finance, support, and audit. [Stripe team roles](https://docs.stripe.com/get-started/account/teams/roles) |

The payment worker remains the source of truth for capture, fulfillment, and automatic refunds. Staff can requeue eligible lookups, and verified outcomes continue through the same state machine and journal. Dispute actions and evidence submission use the Razorpay dashboard. Manual refunds of fulfilled orders, bank payouts, and stored-value balance adjustments require separate provider, accounting, and approval workflows.

## Permissions and routes

All paths below are relative to `/api/v1/admin`. Every enabled staff identity can call `GET /me`. The staff directory assigns one role per identity.

| Route | Roles |
| --- | --- |
| `GET, POST /staff` and `PUT /staff/{id}` | Security administrator |
| `GET /customers`, `GET /customers/{id}`, `POST /customers/search` | Support, Operations |
| `PUT /customers/{id}/order-restriction` | Operations |
| `GET /payments`, `GET /payments/{id}` | Support, Operations, Finance, Auditor |
| `GET /refunds`, `GET /dashboard` | Operations, Finance, Auditor |
| `GET /payments/{id}/ledger`, `GET /reports/ledger`, `GET /reports/ledger.csv` | Finance, Auditor |
| `GET /complaints`, `GET /complaints/{id}`, `GET /complaints/{id}/provider-status`, `PUT /complaints/{id}/review` | Support, Operations |
| `GET /provider/balance`, `GET /provider/transactions`, `GET /disputes`, `GET /disputes/{id}` | Operations, Finance |
| `GET /reconciliation/issues`, `GET /reconciliation/{paymentId}/coverage` | Operations, Finance, Auditor |
| `GET /reconciliation/evidence` | Finance, Auditor |
| `POST /reconciliation/evidence` | Finance |
| `POST /reconciliation/{paymentId}/replay-read` | Operations |
| `GET /audit` | Security administrator, Auditor |

- Staff, customers, payments, refunds, and complaints return `items` and `nextCursor`. Send that cursor unchanged with the same filters on the next request. The default page size is 50 and the maximum is 100. Payments and refunds support `ownerId`, `kind`, `status`, and exact `reference` matching against gateway order, capture, provider, or refund references. Complaint filters are `paymentId` and `reviewStatus`.
- Refund listings show failed, reversed, pending-refund, and refunded payments. A failed or reversed row is a candidate in the automatic refund workflow. Use the payment's work stage and refund reference to investigate its progress.
- The dashboard groups payments created during the requested period by current payment status and service. Booked totals use immutable journal timestamps. Use ledger event types for captured funds, revenue, debits, reversals, and refunds. Reports take `from` (inclusive) and `to` (exclusive) as Asia/Kolkata business dates. The default range is seven days including today and the maximum is 31 days. Amounts are integer INR paise.
- Settlement evidence lists require `paymentId` and use the returned `nextCursor`. For reconciliation issues, continue from the last returned row using `afterSeen`, `afterPaymentId`, and `afterCode`. The evidence import contract remains in the database guide. Audit supports exact `staffId`, `subjectId`, and `action` filters and returns `nextBefore` for pagination through `before`. [Settlement evidence contract](database/postgresql.md)
- Razorpay disputes use upstream offset pagination. Send `nextSkip` as `skip` even if a page is empty, because the upstream page can contain disputes unrelated to MobilePay. The response includes the local payment ID and provider status. It omits customer evidence and documents. Balance and provider transaction routes retain their existing provider response contracts and require handling as sensitive operational data.
- Search for a customer by sending `{"email":"customer@example.test"}` to `POST /customers/search`. The response masks the email. Payment views omit encrypted targets, recipient data, request hashes, and checkout secrets.
- To add staff, send `subject`, `role`, and `reasonCode`. To change staff, send `role`, `enabled`, `revision`, and `reasonCode`. Delegable roles are `OPERATIONS`, `FINANCE`, `SUPPORT`, and `AUDITOR`. Security administrator accounts are provisioned by the database owner.
- To update an order restriction, send `restricted`, the current `restrictionRevision` as `revision`, and `reasonCode`. A restriction blocks new orders created after it commits. Customers retain access to their accounts, existing transactions, and in-progress orders.
- To update complaint review, send `status`, `revision`, and `reasonCode`. New complaints start at `OPEN` with revision 0. Staff can move them to `IN_REVIEW`, `ESCALATED`, or `CLOSED`. Reopen a closed case with `IN_REVIEW`. The review state is internal and the provider registration status is tracked separately.
- Updates with stale revisions return `409 ADMIN_REVISION_CONFLICT`. Use a short uppercase reason code such as `RISK_REVIEW` and keep personal data out of reason codes. Reads and state changes appear in the immutable audit log with the staff actor ID.

## Enable and roll out

1. Run Flyway through V6 as the schema owner. Apply the runtime grants and confirm the runtime role does not own the tables or have `BYPASSRLS`. V4 builds existing-table indexes concurrently. When using the standalone Flyway CLI, set `FLYWAY_POSTGRESQL_TRANSACTIONAL_LOCK=false` and use a direct database connection or a session pooler. If V4 fails partway, inspect the indexes it lists, remove the partially applied V4 indexes under the migration role, then repair the failed Flyway entry and rerun. Rehearse on a recent restore to estimate index build time and disk usage. [Flyway PostgreSQL locking](https://documentation.red-gate.com/flyway/reference/configuration/flyway-namespace/flyway-postgresql-namespace/flyway-postgresql-transactional-lock-setting)
2. Configure the workforce IdP to issue human user access tokens with an `at+jwt` type, an RS256 signature, a dedicated Admin API audience, a stable `sub`, and the signed `acr` value required by your MFA policy. The API requires an expiration and an issued-at timestamp and accepts tokens with a lifetime of up to 15 minutes. Configure TLS issuer and JWKS URLs in staging and production. For isolated local tests the `local` profile accepts loopback HTTP.
3. Seed the first security administrator as the table owner using the exact issuer and subject from the workforce IdP. Record the approving operator in the deployment change record.

   ```sql
   WITH new_staff AS (
       INSERT INTO admin_staff (issuer, subject, role)
       VALUES ('https://id.example.test/workforce', 'subject-from-idp', 'SECURITY_ADMIN')
       RETURNING id
   )
   INSERT INTO audit_event (subject_id, action, reason_code)
   SELECT id, 'SECURITY_ADMIN_BOOTSTRAPPED', 'INITIAL_ACCESS' FROM new_staff;
   ```

4. Set `MOBILEPAY_ADMIN_ISSUER`, `MOBILEPAY_ADMIN_JWK_SET_URI`, `MOBILEPAY_ADMIN_AUDIENCE`, `MOBILEPAY_ADMIN_REQUIRED_ACR`, and `MOBILEPAY_ADMIN_ENABLED=true` on the API process. Protect the route at the operator network or identity-aware proxy. For browser clients configure the exact HTTPS origin in `MOBILEPAY_CORS_ALLOWED_ORIGINS`.
5. Sign in through the IdP and verify `GET /api/v1/admin/me`. Provision the remaining staff through the directory API. Test each role's intended routes, denial on disallowed routes, and offboarding before enabling operator traffic.

The module defaults to disabled. Existing provider and reconciliation URLs use the new workforce bearer. Provision existing operators and switch their tooling at rollout. Customer bearer tokens, including accounts with the legacy `ADMIN` database role, have no admin privileges. Disabling a staff record takes effect on the next request even if its token is still valid. For emergency shutdown, disable the module or remove the staff member's access in the staff directory.

The checked-in example environment file uses placeholders. Rotate any credentials previously copied from the repository through the relevant systems. For a payload encryption key already in use, coordinate re-encryption or expiry of existing payloads before retiring the original key. [Database operations](database/postgresql.md) · [Security controls](security/controls.md)

## Local email and password sign-in

For an isolated database, activate the `local` profile and set `MOBILEPAY_ADMIN_LOCAL_PASSWORD_ENABLED=true`. The password endpoint is disabled in staging and production, including when either profile is active alongside `local`.

To seed credentials, point `MOBILEPAY_ADMIN_LOCAL_PASSWORD_SEED_FILE` at an owner-readable JSON file. Use a unique generated password of 16 to 128 characters per staff account. The database owner runs the first startup to apply Flyway and seed the directory. Each entry has this shape.

```json
[
  {"email":"admin@mobilepay.test","password":"replace-with-a-generated-secret","role":"SECURITY_ADMIN"},
  {"email":"operations@mobilepay.test","password":"replace-with-a-different-secret","role":"OPERATIONS"}
]
```

Seeded accounts keep their existing password hashes and roles when the app restarts. After seeding, clear the seed file setting before removing the plaintext seed file. The application stores PBKDF2 password hashes and SHA-256 digests of access tokens. Local staff use a separate identity namespace. Local security administrators manage existing local staff through the directory and provision new local staff through the seed.

Send `email` and `password` to `POST /api/v1/admin/auth/login`. In Swagger, execute that endpoint, then paste `accessToken` into **Authorize**. The token expires after ten minutes. Another sign-in replaces the current session. Call `DELETE /api/v1/admin/auth/session` with the token to sign out.
