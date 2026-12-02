# Mobile API and provider contract

All mobile route prefixes start with `/api/v1`. Authenticate with `Authorization: Bearer <accessToken>` after registration and login. Request and response bodies use JSON. Errors use `application/problem+json` with a machine-readable `code`. Mobile API amounts are integer paise in INR.

| Methods and routes | Behavior |
| --- | --- |
| `POST /auth/otp/request` | Send `phone` as an Indian mobile number. Android also sends an optional 11-character `appHash`. HTTP 202 returns `challengeId`, `expiresInSeconds`, `resendAfterSeconds` and `codeLength`. Resend uses the same endpoint. |
| `POST /auth/otp/verify` | Send `challengeId`, the received `code` as a string to preserve leading zeros, and `deviceName`. The response includes session tokens and `ownerId`. First verification creates the customer. |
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
| `GET /checkout/{id}/session`, `POST /checkout/{id}/confirm` | Fetch the authenticated owner’s order ID, payment session ID and environment. An empty confirmation POST requests server verification. |
| `GET /transactions`, `/transactions/{id}`, `/transactions/{id}/receipt` | Owner-scoped history, status, and receipts. History uses `limit` and an opaque `cursor`. |
| `POST /bbps/complaints/{paymentId}`, `GET /bbps/complaints/{id}` | Raise a complaint with `type` and `description` after successful BBPS payment, and track a registered complaint. |

Use a unique `Idempotency-Key` for each intended payment or complaint. Keep it stable across retries. Create returns HTTP 202 with a MobilePay payment ID. Poll the transaction until it provides `checkoutOrderId` in `PENDING_PAYMENT`. Fetch the checkout session, open Cashfree Android Checkout and request confirmation on callback. Display the status and receipt from the transaction API. [Cashfree Android Checkout](https://www.cashfree.com/docs/payments/online/mobile/android)

## Phone sign-in configuration

Apply Flyway V7 and the runtime [database grants](../../deployment/database/grants.sql) before enabling SMS. Set `SMS_ENABLED=true`, `SMS_SIMULATE=false`, and configure the `SMS_GATEWAY_*` settings in the API environment. The gateway requires a valid HTTPS certificate and receives the ten-digit national destination. The application activates a challenge after a 2xx response with JSON status `"000"`. Exclude gateway query strings from access, HTTP debug, and tracing logs because they contain credentials and the message.

Set `SMS_DEFAULT_APP_HASH` to the hash derived from the package name and the certificate that actually signs the distributed APK. For Google Play releases use the Play **app signing** certificate. The server always chooses the approved hash from configuration. Configure the matching DLT IDs and sender. The default Retriever format uses the supplied aiBus text and generates a six-digit code. Set `OTP_LENGTH=4` when the approved template requires four digits. For another approved brand or format, set `SMS_MESSAGE_TEMPLATE` with `{code}`, a final `{appHash}` line, and literal `\n` to express line breaks in the environment. The rendered UTF-8 message must fit in 140 bytes. With no configured hash the existing four-digit PGInfo template remains available for legacy deployments. Coordinate activation of the six-digit template with the Android rollout because older apps only accept four digits. Android also accepts manual entry, paste and system autofill. [Android SMS Retriever server guide](https://developers.google.com/identity/sms-retriever/verify)

For an SMSIdea account provisioned on a branded hostname, set the documented HTTPS endpoint as `SMS_GATEWAY_URL` and the account's hostname as `SMS_GATEWAY_HOST` when SMSIdea routes by the HTTP Host header. TLS validates the URL hostname. [SMSIdea API](https://www.smsidea.co.in/SMS/DevAPI.aspx)

Codes expire after five minutes and permit three checks. A successful resend replaces the prior challenge. The default resend delay is 30 seconds. Shared Redis limits apply per number, per IP and across the gateway. HTTP 429 includes `Retry-After`. A gateway rejection returns `SMS_DELIVERY_FAILED`. An unavailable integration returns `SMS_UNAVAILABLE`. A used, invalid, exhausted or expired code returns `OTP_INVALID_OR_EXPIRED`. Set `SMS_HOURLY_LIMIT` to the agreed gateway budget. Set `SMS_OTP_KEY` to a private base64-encoded 32-byte key. The current fallback is `MOBILEPAY_DATA_KEY`. Rotating the key invalidates outstanding codes.

## Payonclick v1 coverage

The checked-in [Postman collection](../Payonclick-API-v1.postman_collection.json) has 110 operations and 127 saved responses. MobilePay implements the 21 account balance, BBPS, and recharge operations below. Free DMT, PPI Wallet, AEPS, UPI Cash Point, Micro ATM, and identity verification are outside the currently integrated customer flows. The collection's DMT examples use `/ext/v1/dmt` while the live Free DMT reference uses `/ext/v1/freedmt`. Reconcile the version and account permissions with Payonclick before integrating those flows. [Payonclick reference](https://payonclick.in/developer/reference/request-signing)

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

| Finding | Handling |
| --- | --- |
| Sparse duplicate and client-reference responses omit attributes required to prove fulfillment. | The worker looks up the original reference and validates the full response before settling. |
| `INVALID_BILL_TOKEN` can describe an expired or previously spent token. | Keep the payment unresolved and look up the original client reference. An ambiguous transport failure or a delayed lookup miss also stays in reconciliation. |
| A valid quote can come back for a different service, operator, or amount. | The worker verifies all three before creating checkout. Gift creation uses the operator catalogue and the same worker preflight as standard recharge. |
| Some examples cover only success and duplicates. Provider throttles may have empty or non-JSON bodies. | Preserve HTTP rate-limit status and use bounded retries for status reads. Exercise rejection, timeouts, partial results and duplicate callbacks with fixtures. |
| Provider quotas constrain throughput for live quote, lookup and status calls. | Redis caps per-key requests and reserves headroom for submission and reconciliation. Confirm contracted quotas, propagation windows and egress permissions with Payonclick, then measure backlog and end-to-end latency under load. |

Callback routes are `POST /webhooks/payonclick` and `POST /webhooks/cashfree`. Keep the raw body intact at the reverse proxy. Payonclick signs it via `X-POC-Signature` and embeds the delivery ID in the signed envelope. Cashfree signs `x-webhook-timestamp` followed by the raw body. MobilePay deduplicates Payonclick deliveries by delivery ID and Cashfree success by order and payment ID, with a body digest fallback for older payloads. The worker verifies money state through provider APIs. [Payonclick webhooks](https://payonclick.in/developer/reference/webhooks) · [Cashfree webhook signatures](https://www.cashfree.com/docs/api-reference/webhooks/payloads-and-signatures)

Set `CASHFREE_WEBHOOK_URL` to the public HTTPS `/webhooks/cashfree` endpoint on the worker so new orders include `order_meta.notify_url`. Register the same route in the Cashfree merchant dashboard for events such as disputes. Cashfree Create Order recovery reuses the same merchant order ID and idempotency key. The worker verifies order, amount, currency, capture and refund evidence before fulfillment. A verified capture received after the checkout expires enters the refund workflow. [Cashfree Create Order](https://www.cashfree.com/docs/api-reference/payments/latest/orders/create-order)

## Research applied to onboarding and payment status

RBUS documents number-and-OTP registration and NoBroker documents OTP delivery and recovery. Public material does not identify their Android SMS APIs. MobilePay uses Google's SMS Retriever contract for automatic entry and keeps paste and manual entry available. The six-digit challenge and rate limits follow the relevant NIST out-of-band guidance. [RBUS FAQ](https://www.rbus.co.in/faq/) · [NoBroker OTP help](https://www.nobroker.in/forum/why-am-i-not-receiving-otp-while-trying-to-book-a-home-service/) · [Android SMS Retriever](https://developers.google.com/identity/sms-retriever/overview) · [NIST authentication guidance](https://pages.nist.gov/800-63-4/sp800-63b.html)

PhonePe documents OTP attempt limits and account safety messaging. Paytm and Google Pay distinguish pending status from final confirmation and give users a route back to transaction details. MobilePay follows those observable practices with a visible resend timer, server-confirmed transaction state, and a status action during uncertain checkout. [PhonePe safety](https://www.phonepe.com/trust-and-safety/) · [Paytm pending payments](https://paytm.com/support/payments/paytm-order-pending-or-payment-not-confirmed-what-to-do) · [Google Pay transaction status](https://support.google.com/pay/india/answer/16920039?hl=en-IN)

## Payment updates

`GET /api/v1/notifications?limit=20&beforeId=…` returns the signed-in customer's committed payment transitions, an optional `nextBeforeId`, and `pushEnabled`. Each row contains `id`, `transactionId`, `status`, `service`, `createdAt`, and `read`. Mark a visible update as read with `POST /api/v1/notifications/{id}/read`. Repeating this request returns HTTP 204.

When push is enabled, `PUT /api/v1/notifications/device` with `{"token":"<FCM registration token>"}` associates the installation with the authenticated session. `DELETE /api/v1/notifications/device` removes the association. FCM data messages carry opaque event, session, and transaction IDs. Use the transaction endpoint to verify the current payment status.
