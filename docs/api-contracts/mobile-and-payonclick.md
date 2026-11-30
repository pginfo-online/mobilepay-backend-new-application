# Mobile API and provider contract

All mobile route prefixes start with `/api/v1`. Authenticate with `Authorization: Bearer <accessToken>` after registration and login. Request and response bodies use JSON. Errors use `application/problem+json` with a machine-readable `code`. Mobile API amounts are integer paise in INR.

| Methods and routes | Behavior |
| --- | --- |
| `POST /auth/otp/request` | Send `{"phone":"+919000000001"}`. HTTP 202 returns `challengeId`, `expiresInSeconds` and `resendAfterSeconds`. Resend uses the same endpoint. |
| `POST /auth/otp/verify` | Send `challengeId`, a four-character string `code` (preserve leading zeroes) and `deviceName`. Returns the existing session token shape plus `ownerId`. First verification creates the customer. |
| `POST /auth/phone/request`, `/auth/phone/verify` | A signed-in customer with a verified email and no linked number can link a phone. Use the same request and confirm with `challengeId` and `code` from the same session. Success returns HTTP 204. |
| `POST /auth/register`, `/auth/login`, `/auth/refresh` | Register with `email`, `password`, `displayName`. Log in with `email`, `password`, `deviceName`. Rotate with `token`. |
| `POST /auth/recovery`, `/auth/recovery/reset` | Request a recovery email by `email` and reset with `token`, `password`. |
| `POST /auth/email-verification`, `/auth/email-verification/confirm` | Request confirmation for the current email. A phone-only customer supplies `{"email":"address@example.com"}`. Confirm with the single-use `token` to bind that address. |
| `GET /auth/sessions`, `DELETE /auth/sessions/{id}`, `GET /me` | List own sessions, revoke a session, view profile, nullable `email`, nullable verified `phone`, and `emailVerified`. |
| `GET /recharge/{operators,operator,plans,quote}` | Prepaid operators, number lookup, plans by operator and circle or number, price and availability. |
| `GET /dth/{operators,operator,plans,quote}` | DTH operators, subscriber lookup, operator packages, price and availability. |
| `POST /recharge/payments`, `POST /dth/payments` | Create with `operatorId`, `number`, and `amountMinor`. Accepts 100–5,000,000 paise in whole rupees. |
| `GET /bbps/categories`, `/bbps/billers`, `/bbps/billers/{id}` | Browse categories, search billers, get the exact customer parameter definitions. |
| `POST /bbps/fetch` | Fetch with `billerId`, 10-digit `mobileNumber` and `customerParams` containing `paramName` and `paramValue`. Returns an owned, expiring `contextId`. |
| `POST /bbps/payments` | Create with `contextId` and `amountMinor`. Accepts 100–20,000,000 paise, subject to fetched amount rules. |
| `GET /checkout/config`, `POST /checkout/{id}/confirm` | Get the public Razorpay key and signal payment after verifying the Checkout signature on `paymentId`. |
| `GET /transactions`, `/transactions/{id}`, `/transactions/{id}/receipt` | Owner-scoped history, status, and receipts. History uses `limit` and an opaque `cursor`. |
| `POST /bbps/complaints/{paymentId}`, `GET /bbps/complaints/{id}` | Raise a complaint with `type` and `description` after successful BBPS payment, and track a registered complaint. |

Use a unique `Idempotency-Key` for each intended payment or complaint. Keep it stable across retries. Create returns HTTP 202 with a MobilePay payment ID. Poll the transaction until it provides `checkoutOrderId` in `PENDING_PAYMENT`. Pass that ID, the public key, amount, and INR to Razorpay Checkout. Send the Razorpay callback fields `razorpay_payment_id` and `razorpay_signature` as `paymentId` and `signature`. Display the final status and receipt from the transaction API. [Razorpay Checkout integration](https://razorpay.com/docs/payments/payment-gateway/web-integration/standard/integration-steps)

## Phone sign-in configuration

Apply Flyway V7 and the runtime [database grants](../../deployment/database/grants.sql) before enabling SMS. Set `SMS_ENABLED=true`, `SMS_SIMULATE=false`, and configure the `SMS_GATEWAY_*` settings in the API environment. The gateway must support HTTPS with a valid certificate. It receives the national ten-digit destination and the approved PGInfo text. The application requires a 2xx response with JSON status `"000"` before activating a challenge. Keep gateway query strings out of outbound proxy, HTTP debug, and tracing logs because this provider transmits credentials and message text in the query.

Codes expire after five minutes and permit three checks. A successful resend replaces the prior challenge. The default resend delay is 30 seconds. Shared Redis limits apply per number, per IP and across the gateway. HTTP 429 includes `Retry-After`. A gateway rejection returns `SMS_DELIVERY_FAILED`. An unavailable integration returns `SMS_UNAVAILABLE`. A used, invalid, exhausted or expired code returns `OTP_INVALID_OR_EXPIRED`. Set `SMS_HOURLY_LIMIT` to the agreed gateway budget. Set `SMS_OTP_KEY` to a private base64-encoded 32-byte key, or use the default derived from the configured data key with OTP-specific input. Rotating the key invalidates outstanding codes.

## Payonclick v1 coverage

The checked-in [Postman collection](../Payonclick-API-v1.postman_collection.json) supplies request and response fixtures. The live reference defines auth, partial responses, status delays, and error semantics.

| Upstream path | MobilePay use |
| --- | --- |
| `GET /ext/v1/balance` | Admin live account balances |
| `GET /ext/v1/recharge/operators`, `/operator-fetch`, `/plans`, `/quote` | Catalog, lookups, plans and preflight for PREPAID and DTH |
| `GET /ext/v1/recharge/balance`, `/transactions` | Admin live balance and paginated provider history |
| `POST /ext/v1/recharge/recharge` | Fulfillment after capture |
| `GET /ext/v1/recharge/transaction/{reference}`, `/transaction/by-client-reference/{reference}` | Original-reference status and recovery |
| `GET /ext/v1/bbps/categories`, `/billers`, `/biller/{id}` | Biller catalog and parameter rules |
| `GET /ext/v1/bbps/balance`, `/transactions` | Admin live balance and paginated provider history |
| `POST /ext/v1/bbps/bill/fetch`, `/bill/pay` | Fetch encrypted bill context and fulfill a verified checkout |
| `GET /ext/v1/bbps/transaction/{reference}`, `/transaction/by-client-reference/{reference}` | Delayed status and original-reference recovery |
| `POST /ext/v1/bbps/complaint`, `GET /ext/v1/bbps/complaint/{id}` | BBPS complaint registration and tracking |

Payonclick requires request HMAC over the exact raw path, query, and body digest, with a fresh nonce for every request. Money APIs require the approved server egress IP, appropriate key permissions, and the account’s TPIN. BBPS fetch returns a 15-minute token for exact and eligible ad-hoc payments. For exact bills, MobilePay requires the fetched amount and observes the supplied minimum where applicable. BBPS status checks begin at least 120 seconds after submission. Recharge uses whole rupees at Payonclick and starts post-submission polling after at least 35 seconds. [Signing](https://payonclick.in/developer/reference/request-signing) · [BBPS](https://payonclick.in/developer/reference/bbps-overview) · [Recharge](https://payonclick.in/developer/reference/recharge-overview)

Callback routes are `POST /webhooks/payonclick` and `POST /webhooks/razorpay`. Use the provider-configured HTTPS URL and keep raw bytes intact at the reverse proxy. Payonclick signs the body in `X-POC-Signature` and embeds its delivery ID in the signed envelope. Razorpay signs the raw body in `X-Razorpay-Signature`. MobilePay deduplicates by Payonclick delivery ID or Razorpay raw body digest and verifies money state through provider APIs. [Payonclick webhooks](https://payonclick.in/developer/reference/webhooks) · [Razorpay webhooks](https://razorpay.com/docs/webhooks/validate-test/)

## Payment updates

`GET /api/v1/notifications?limit=20&beforeId=…` returns the signed-in customer's committed payment transitions, an optional `nextBeforeId`, and `pushEnabled`. Each row contains `id`, `transactionId`, `status`, `service`, `createdAt`, and `read`. Mark a visible update as read with `POST /api/v1/notifications/{id}/read`. Repeating this request returns HTTP 204.

When push is enabled, `PUT /api/v1/notifications/device` with `{"token":"<FCM registration token>"}` associates the installation with the authenticated session. `DELETE /api/v1/notifications/device` removes the association. FCM data messages carry opaque event, session, and transaction IDs. Use the transaction endpoint to verify the current payment status.
