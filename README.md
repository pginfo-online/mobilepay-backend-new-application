# MobilePay backend

MobilePay exposes prepaid recharge, DTH recharge, and Bharat Connect bill payments through Payonclick. Customers fund each order through Cashfree Checkout. PostgreSQL owns the order, balance postings, and recovery state. Redis protects authentication and the provider quota and caches public catalog data. RabbitMQ delivers durable payment events from a PostgreSQL outbox.

## Run locally

Use Docker with Compose v2.24 or later.

```sh
test -f .env || cp .env.example .env
docker compose up --build
```

Open [Swagger UI](http://localhost:8080/swagger-ui/index.html). Readiness is available at [localhost:8080/actuator/health/readiness](http://localhost:8080/actuator/health/readiness). PostgreSQL, Redis, and RabbitMQ stay on the Compose network.

The default configuration starts with payment creation disabled. Set `MOBILEPAY_DATA_KEY` using `openssl rand -base64 32` to enable encrypted bill fetch contexts. To run end to end, configure Payonclick credentials and its webhook secret, set `CASHFREE_KEY_ID`, `CASHFREE_KEY_SECRET` and `CASHFREE_ENVIRONMENT` on the API and worker, and enable `MOBILEPAY_MONEY_ENABLED`. Use Cashfree test credentials for development and confirm Payonclick’s environment with your account manager. Its published URL is a production origin.

Start the optional monitoring services with `docker compose --profile monitoring up -d`. Grafana is available on loopback at [localhost:3000](http://localhost:3000).

## Run with Supabase and local Redis

Use the supplied Supabase session-pooler host on port 5432 as a JDBC URL. Put the username and password in `DATABASE_USER` and `DATABASE_PASSWORD`. The configured `.env` uses `sslmode=verify-full` with the local Supabase CA file `.env.supabase-ca.crt`. On a fresh Supabase database, `currentSchema=mobilepay` and `SPRING_FLYWAY_SCHEMAS=mobilepay` keep MobilePay tables in a dedicated schema. The first startup applies the Flyway migrations.

Start Redis locally and check that `redis-cli ping` returns `PONG`. On macOS with Homebrew, use `brew services start redis` if Redis is stopped. Run from this directory with Java 25.

```sh

(
  export JAVA_HOME="/Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home"
  export PATH="$JAVA_HOME/bin:$PATH"
  java -version
  ./mvnw -version
  set -a
  . ./.env
  set +a
  SPRING_PROFILES_ACTIVE=local SPRING_FLYWAY_SCHEMAS=mobilepay \
    SERVER_ADDRESS=0.0.0.0 \
    MOBILEPAY_RABBIT_ENABLED=false MANAGEMENT_HEALTH_RABBIT_ENABLED=false \
    ./mvnw -e spring-boot:run
)



```

Verify the server at [readiness](http://localhost:8080/actuator/health/readiness) and open [Swagger UI](http://localhost:8080/swagger-ui/index.html). To test from a phone, keep it on the same Wi-Fi and use `http://192.168.1.81:8080/` as the Android debug API URL. Keep the terminal running while using the [Android client](../MobilepayAndroid/README.md).

Sign-in and account creation can be tested with payment creation disabled. Recharge and bill catalogues require Payonclick credentials. Full test checkout also requires the Payonclick TPIN and both providers’ webhook secrets. Keep the same `MOBILEPAY_DATA_KEY` for the database so previously encrypted records remain readable.

[Supabase TLS setup](https://supabase.com/docs/guides/platform/ssl-enforcement)

## Build and verify

```sh
java -version
./mvnw -B clean verify
```

Use Java 25. Maven runs through the included wrapper. The test suite uses WireMock and isolated PostgreSQL, Redis, and RabbitMQ containers when Docker is available. For isolated services started outside Docker, supply `MOBILEPAY_TEST_DB_URL`, `MOBILEPAY_TEST_REDIS_URL`, optional `MOBILEPAY_TEST_DB_USER` and `MOBILEPAY_TEST_DB_PASSWORD`, and optional `MOBILEPAY_TEST_RABBITMQ_URL`. Use a disposable test database. The suite creates accounts, payments, and journal entries. The read-only k6 scenario is in `deployment/load/read-only.js`.

- [Admin API architecture, permissions, and rollout](docs/admin-module.md)
- [Mobile API and Payonclick endpoint mapping](docs/api-contracts/mobile-and-payonclick.md)
- [Workflow and module boundaries](docs/architecture/payments.md)
- [Database ownership and recovery](docs/database/postgresql.md)
- [Security and credential handling](docs/security/controls.md)
- [Operating and validating the deployment](docs/runbooks/operations.md)
