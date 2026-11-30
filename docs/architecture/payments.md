# Payments architecture

MobilePay is a modular monolith on Java 25 and Spring Boot 4.2.0. Spring MVC handles HTTP and Spring Security validates bearer sessions. Spring Data JPA maps the customer profile. JDBC handles concurrent financial writes and keyset pagination. Flyway applies the schema. Spring Boot and Springdoc document Java 25 support and the Boot 4.2 and Springdoc 3.2.1 pairing. [Spring Boot requirements](https://docs.spring.io/spring-boot/system-requirements.html) · [Springdoc compatibility](https://springdoc.org/#what-is-the-compatibility-matrix-of-springdoc-openapi-with-spring-boot)

| Module | Responsibility |
| --- | --- |
| Identity, Users | Email verification, PBKDF2 passwords, bearer sessions, recovery, customer profiles |
| Recharge, DTH, Bill Payments | Product amounts, operators and plans, owned bill contexts |
| Providers | Payonclick signing, contract endpoints, distributed quota and catalog cache |
| Payments | Checkout order, capture verification and fulfillment workflow |
| Wallet | Reservation and release of funds on individual orders |
| Ledger | Immutable debit and credit journals in integer paise |
| Transactions | Owner-scoped status, history and receipt retrieval |
| Refunds | Customer refunds on verified Cashfree captures |
| Reconciliation | Unknown outcomes, evidence matching and read-only replay |
| Risk, Audit | Account limits, atomic Redis throttles and immutable records of sensitive actions |
| Disputes, Notifications, Reporting | BBPS complaints, identity emails and receipt archival |
| Admin | Workforce access, support and risk controls, payment investigations, financial reporting and audit |

Customer payments go through Cashfree per order. The Payonclick operator uses its independently prefunded MAIN account. The wallet module tracks the order’s captured funds until fulfillment or refund. The customer price equals the requested recharge or bill amount. Recharge provider debits are recorded separately. The planned product modules for commissions, stored-value customer balances, broader provider routing, and notification channels require their own commercial and operational decisions.

## Order lifecycle

```mermaid
stateDiagram-v2
    [*] --> CREATED
    CREATED --> REJECTED
    CREATED --> EXPIRED
    CREATED --> PENDING_PAYMENT
    PENDING_PAYMENT --> FUNDED
    PENDING_PAYMENT --> EXPIRED
    EXPIRED --> FUNDED: verified late capture
    FUNDED --> PROCESSING
    FUNDED --> FAILED: checkout expired
    PROCESSING --> PENDING_PROVIDER
    PROCESSING --> UNKNOWN_PROVIDER
    PROCESSING --> SUCCESS
    PROCESSING --> FAILED
    PENDING_PROVIDER --> SUCCESS
    UNKNOWN_PROVIDER --> SUCCESS
    PENDING_PROVIDER --> FAILED
    UNKNOWN_PROVIDER --> FAILED
    SUCCESS --> REVERSED
    REVERSED --> REFUND_PENDING
    FAILED --> REFUND_PENDING
    REFUND_PENDING --> REFUNDED
```

Each create request has a customer-scoped idempotency key and request digest. An equivalent retry returns the existing payment. A PostgreSQL transaction writes the payment, work row, audit event, and outbox row. A second order cannot use the same bill context. Payment checkout uses the Cashfree payment session and a server-created order. Confirmation wakes a worker. The worker fetches the order’s payments and independently fetches the captured payment, verifying INR, amount, gateway reference and capture state. It also confirms the order is paid and checks for existing refunds before writing the reserve.

Workers claim due jobs with `FOR UPDATE SKIP LOCKED`, release the database connection before HTTP, and fence writes with a time-limited lease token. Before attempting an external mutation, the worker records a recovery stage. Uncertain order creation is recovered by merchant order ID. An uncertain Payonclick submission waits and resolves against the original MobilePay UUID and then Payonclick’s reference. Sparse idempotency and client-reference responses require a full status fetch to confirm amount and recipient. Signed webhooks are deduplicated wake signals. Responses and webhooks can arrive in any order. [Cashfree order lookup](https://www.cashfree.com/docs/api-reference/payments/latest/orders/get) · [Payonclick webhooks](https://payonclick.in/developer/reference/webhooks)

Once a capture is verified, a provider no-debit rejection or a confirmed provider refund triggers a normal Cashfree refund. Refund retries reuse the same documented Cashfree refund idempotency key. A second stage independently polls a known refund reference until verification. Unknown or mismatched results stay in reconciliation. [Cashfree refund idempotency](https://www.cashfree.com/docs/api-reference/payments/latest/refunds/create)

The outbox sends persistent messages to a quorum queue and marks rows published after broker acknowledgment and routing confirmation. Delivery can repeat. The worker’s database claim makes repeated wake messages safe. PostgreSQL polling processes due work during RabbitMQ downtime.

## Capacity

Payonclick documents 60 requests per minute per key. The default shared rolling window allows 45 calls across replicas and holds part of the quota for payment workers. More application replicas improve API capacity but provider throughput depends on contracted quotas and latency. Approved changes to merchant quotas, separate worker pools, PostgreSQL sizing, and realistic load and soak results determine deployment capacity. [Payonclick authentication and quotas](https://payonclick.in/developer/reference/authentication)
