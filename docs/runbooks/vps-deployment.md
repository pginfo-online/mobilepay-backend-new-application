# MobilePay Backend — VPS Deployment Runbook (`mobilepayapi.pginfo.business`)

This guide deploys the MobilePay backend (`mobilepay-api` + `mobilepay-worker`) onto an existing Ubuntu/Debian VPS without interfering with existing services, ports, Nginx virtual hosts, databases, or Redis instances.

---

## 1. Check the Existing VPS Environment

Inspect listening ports, existing systemd services, Nginx sites, Java, PostgreSQL, Redis, and disk/memory before installing or binding anything:

```bash
# OS, CPU, RAM, and disk
lsb_release -a && free -h && df -h

# Listening TCP ports (confirm 8080, 8086, 9091, 9092 are free; pick unused ports if any are taken)
sudo ss -tulpn

# Existing services and Nginx configs (do NOT modify existing files)
sudo systemctl list-units --type=service --state=running
ls -la /etc/nginx/sites-enabled/ /etc/nginx/conf.d/
sudo nginx -t

# Existing runtimes / databases
java -version 2>&1 || true
psql --version 2>&1 || true
redis-cli --version 2>&1 || true
sudo ufw status verbose || true
```

> If `8080`, `8086`, `9091`, or `9092` are already in use on your VPS, choose unused loopback ports (for example `18080`, `18086`, `19091`, `19092`) and update `SERVER_PORT`/`MANAGEMENT_PORT` in `/etc/mobilepay/*.env` and `upstream mobilepay_app` in Nginx accordingly.

---

## 2. Install Required Dependencies (Without Disturbing Existing Services)

### Java 25 (Eclipse Temurin)
```bash
sudo apt-get update
sudo apt-get install -y wget apt-transport-https gpg curl git ufw
wget -qO - https://packages.adoptium.net/artifactory/api/gpg/key/public | sudo gpg --dearmor -o /usr/share/keyrings/adoptium.gpg
echo "deb [signed-by=/usr/share/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb $(. /etc/os-release && echo "$VERSION_CODENAME") main" | sudo tee /etc/apt/sources.list.d/adoptium.list
sudo apt-get update
sudo apt-get install -y temurin-25-jdk
java -version
```

### Nginx & Certbot (skip if already installed)
```bash
sudo apt-get install -y nginx certbot python3-certbot-nginx
```

---

## 3. Clone Repository & Set Up Directories and Permissions

```bash
# Dedicated non-login service user
sudo groupadd --system mobilepay || true
sudo useradd --system --gid mobilepay --home-dir /opt/mobilepay --shell /usr/sbin/nologin mobilepay || true

# Isolated directories
sudo mkdir -p /opt/mobilepay/source /opt/mobilepay/releases /etc/mobilepay /var/log/mobilepay
sudo chown -R root:mobilepay /opt/mobilepay /etc/mobilepay
sudo chown -R mobilepay:mobilepay /var/log/mobilepay
sudo chmod 0750 /opt/mobilepay /etc/mobilepay /var/log/mobilepay

# Clone repository
sudo git clone https://github.com/pginfo-online/mobilepay-backend-new-application.git /opt/mobilepay/source
```

> Ensure your latest production-readiness commits are pushed to `origin/main` before cloning on the VPS.

---

## 4. Redis Setup (Isolated from Existing Services)

MobilePay uses Redis for distributed rate limiting (`mobilepay:rate:*`), Payonclick quota enforcement (`mobilepay:provider-rate:*`), and catalog caching (`mobilepay:catalogue:v1:*`). **Rate limiting fails closed (`503 RATE_LIMIT_UNAVAILABLE`) if Redis is unreachable.**

If Redis is not yet installed:
```bash
sudo apt-get install -y redis-server
sudo systemctl enable --now redis-server
```

If Redis is already running on the VPS for other apps, **do not flush or alter their DB**. Instead, either:
1. Use a dedicated Redis database index (e.g., `/1`) with authentication in `/etc/mobilepay/api.env` and `/etc/mobilepay/worker.env`:
   `REDIS_URL=redis://:YOUR_REDIS_PASSWORD@127.0.0.1:6379/1`
2. Or verify Redis persistence and `noeviction` policy so rate-limit/quota keys are not evicted under memory pressure (`maxmemory-policy noeviction`).

Test Redis connectivity:
```bash
redis-cli -n 1 ping
# Or with password:
redis-cli -a 'YOUR_REDIS_PASSWORD' -n 1 ping
```

---

## 5. Database Setup (PostgreSQL 17 or External Supabase)

### Option A: Local PostgreSQL on VPS (Recommended for low latency)
Install PostgreSQL if not already installed, then create isolated roles and database:
```bash
sudo -u postgres psql <<'SQL'
CREATE ROLE mobilepay_migrator WITH LOGIN PASSWORD 'STRONG_MIGRATOR_PASSWORD';
CREATE ROLE mobilepay_runtime WITH LOGIN PASSWORD 'STRONG_RUNTIME_PASSWORD';
CREATE DATABASE mobilepay OWNER mobilepay_migrator;
SQL
```

Build the JAR (Step 6) or run Flyway once under `mobilepay_migrator`, then apply least-privilege grants:
```bash
# Run Flyway migration once using the migrator role:
cd /opt/mobilepay/source
SPRING_PROFILES_ACTIVE=prod \
FLYWAY_ENABLED=true \
MOBILEPAY_DATA_KEY="$(openssl rand -base64 32)" \
DATABASE_URL="jdbc:postgresql://127.0.0.1:5432/mobilepay" \
DATABASE_USER="mobilepay_migrator" \
DATABASE_PASSWORD="STRONG_MIGRATOR_PASSWORD" \
REDIS_URL="redis://:YOUR_REDIS_PASSWORD@127.0.0.1:6379/1" \
MOBILEPAY_RABBIT_ENABLED=false \
./mvnw -B -DskipTests spring-boot:run -Dspring-boot.run.arguments="--server.port=0 --management.server.port=0"
# Stop with Ctrl+C once "Started MobilepayApplication" appears (migrations V1 & V2 are now applied).

# Apply runtime least-privilege grants as the schema owner:
PGPASSWORD='STRONG_MIGRATOR_PASSWORD' psql -h 127.0.0.1 -U mobilepay_migrator -d mobilepay -f /opt/mobilepay/source/deployment/database/grants.sql
```

### Option B: External Supabase PostgreSQL
Use the Supabase session-pooler JDBC URL (`port 5432`) with TLS verification:
```bash
sudo cp /opt/mobilepay/source/.env.supabase-ca.crt /etc/mobilepay/supabase-ca.crt
sudo chown root:mobilepay /etc/mobilepay/supabase-ca.crt
sudo chmod 0640 /etc/mobilepay/supabase-ca.crt
```
Set `DATABASE_URL=jdbc:postgresql://<host>:5432/postgres?currentSchema=mobilepay&sslmode=verify-full&sslrootcert=/etc/mobilepay/supabase-ca.crt` and `FLYWAY_ENABLED=true` on initial rollout (or run Flyway with `SPRING_FLYWAY_SCHEMAS=mobilepay`).

---

## 6. Build the Application Artifact

```bash
cd /opt/mobilepay/source
sudo ./mvnw -B -ntp clean package -DskipTests
RELEASE_TS=$(date +%Y%m%d%H%M%S)
sudo mkdir -p "/opt/mobilepay/releases/$RELEASE_TS"
sudo cp target/mobilepay-0.0.1-SNAPSHOT.jar "/opt/mobilepay/releases/$RELEASE_TS/mobilepay.jar"
sudo ln -sfn "/opt/mobilepay/releases/$RELEASE_TS" /opt/mobilepay/current
sudo chown -R root:mobilepay /opt/mobilepay/releases /opt/mobilepay/current
sudo chmod 0750 "/opt/mobilepay/releases/$RELEASE_TS"
sudo chmod 0640 "/opt/mobilepay/releases/$RELEASE_TS/mobilepay.jar"
```

---

## 7. Configure Production Environment Variables

Generate one persistent AES-256 data key (back it up securely — losing it makes encrypted DB payloads unreadable):
```bash
openssl rand -base64 32
```

Copy the environment templates for the API and Worker processes:
```bash
sudo cp /opt/mobilepay/source/deployment/env/api.env.example /etc/mobilepay/api.env
sudo cp /opt/mobilepay/source/deployment/env/worker.env.example /etc/mobilepay/worker.env
sudo chown root:mobilepay /etc/mobilepay/api.env /etc/mobilepay/worker.env
sudo chmod 0640 /etc/mobilepay/api.env /etc/mobilepay/worker.env
```

Edit `/etc/mobilepay/api.env` and `/etc/mobilepay/worker.env`:
- Set the **exact same** `MOBILEPAY_DATA_KEY`, `DATABASE_*`, `REDIS_URL`, `RABBITMQ_URL` (or set `MOBILEPAY_RABBIT_ENABLED=false` and `MANAGEMENT_HEALTH_RABBIT_ENABLED=false` if not running RabbitMQ), `PAYONCLICK_*`, `CASHFREE_*`, and SMTP (`SPRING_MAIL_HOST`, `MOBILEPAY_MAIL_FROM`, etc.).
- Note: in `prod` profile, `mobilepay.require-verified-email=true`. When `MOBILEPAY_MONEY_ENABLED=true`, `SPRING_MAIL_HOST` and `MOBILEPAY_MAIL_FROM` **must** be non-blank or startup validation fails.
- Keep `MOBILEPAY_MONEY_ENABLED=false` during initial smoke tests, then switch to `true` when ready for live/sandbox payments.

---

## 8. Configure Dedicated Systemd Services (API + Worker)

Install both unit files:
```bash
sudo cp /opt/mobilepay/source/deployment/systemd/mobilepay-api.service /etc/systemd/system/
sudo cp /opt/mobilepay/source/deployment/systemd/mobilepay-worker.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now mobilepay-api.service
sudo systemctl enable --now mobilepay-worker.service
```

Verify both services are healthy on loopback:
```bash
sudo systemctl status mobilepay-api.service mobilepay-worker.service
curl -fsS http://127.0.0.1:9091/actuator/health/readiness
curl -fsS http://127.0.0.1:9092/actuator/health/readiness
```

---

## 9. Configure Nginx & Obtain SSL Certificate (`mobilepayapi.pginfo.business`)

Ensure DNS `A` (and optional `AAAA`) record for `mobilepayapi.pginfo.business` points to your VPS IP.

1. First, create a temporary HTTP server block so Certbot can issue the certificate before referencing `/etc/letsencrypt/live/...`:
```bash
sudo mkdir -p /var/www/certbot
sudo tee /etc/nginx/sites-available/mobilepayapi.pginfo.business.conf > /dev/null <<'NGINX'
server {
    listen 80;
    listen [::]:80;
    server_name mobilepayapi.pginfo.business;

    location /.well-known/acme-challenge/ {
        root /var/www/certbot;
    }

    location / {
        return 404;
    }
}
NGINX
sudo ln -sf /etc/nginx/sites-available/mobilepayapi.pginfo.business.conf /etc/nginx/sites-enabled/mobilepayapi.pginfo.business.conf
sudo nginx -t && sudo systemctl reload nginx
```

2. Issue the TLS certificate with Certbot:
```bash
sudo certbot certonly --webroot -w /var/www/certbot -d mobilepayapi.pginfo.business
```

3. Replace the temporary config with the hardened production Nginx config:
```bash
sudo cp /opt/mobilepay/source/deployment/nginx/mobilepay.conf /etc/nginx/sites-available/mobilepayapi.pginfo.business.conf
sudo nginx -t && sudo systemctl reload nginx
sudo systemctl status certbot.timer
```

---

## 10. Firewall Configuration (Without Affecting Existing Services)

```bash
# Inspect current rules first
sudo ufw status numbered

# Only add HTTP/HTTPS if not already allowed; do NOT reset UFW or expose 8080/8086/9091/9092/5432/6379/5672
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw status
```

---

## 11. Verify Deployment & APIs

```bash
# Internal Actuator readiness & Prometheus metrics (never exposed publicly)
curl -fsS http://127.0.0.1:9091/actuator/health/readiness
curl -fsS http://127.0.0.1:9092/actuator/health/readiness
curl -fsS http://127.0.0.1:9091/actuator/prometheus | head -n 20

# Public HTTPS checks (unauthenticated actuator/root must be 404; protected API must be 401)
curl -i https://mobilepayapi.pginfo.business/actuator/health
curl -i https://mobilepayapi.pginfo.business/api/v1/me

# Auth register + login + authenticated /me test
curl -i -X POST https://mobilepayapi.pginfo.business/api/v1/auth/register \
  -H 'Content-Type: application/json' \
  -d '{"email":"verify@pginfo.business","password":"StrongTestPassword!2026","displayName":"Verify User"}'

curl -sS -X POST https://mobilepayapi.pginfo.business/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"verify@pginfo.business","password":"StrongTestPassword!2026","deviceName":"vps-smoke-check"}'

# Webhook signature verification check (invalid signature must return 401)
curl -i -X POST https://mobilepayapi.pginfo.business/webhooks/cashfree \
  -H 'Content-Type: application/json' \
  -H 'x-webhook-timestamp: 1700000000000' \
  -H 'x-webhook-signature: invalid' \
  -d '{}'
```

---

## 12. Monitoring Logs & Restarting

```bash
# Live systemd logs
sudo journalctl -u mobilepay-api -f
sudo journalctl -u mobilepay-worker -f

# Rolling file logs & Nginx access/error logs
tail -f /var/log/mobilepay/mobilepay-api.log
tail -f /var/log/mobilepay/mobilepay-worker.log
sudo tail -f /var/log/nginx/mobilepay.access.log /var/log/nginx/mobilepay.error.log

# Graceful restart (drains HTTP requests & up to 25s of in-flight worker tasks)
sudo systemctl restart mobilepay-worker.service
sudo systemctl restart mobilepay-api.service
```

---

## 13. Safe Future Updates & Rollback

```bash
cd /opt/mobilepay/source
sudo git pull --ff-only origin main
sudo ./mvnw -B -ntp clean package -DskipTests

RELEASE_TS=$(date +%Y%m%d%H%M%S)
sudo mkdir -p "/opt/mobilepay/releases/$RELEASE_TS"
sudo cp target/mobilepay-0.0.1-SNAPSHOT.jar "/opt/mobilepay/releases/$RELEASE_TS/mobilepay.jar"
sudo chown -R root:mobilepay "/opt/mobilepay/releases/$RELEASE_TS"
sudo chmod 0750 "/opt/mobilepay/releases/$RELEASE_TS"
sudo chmod 0640 "/opt/mobilepay/releases/$RELEASE_TS/mobilepay.jar"

# If new Flyway migrations exist, run Flyway under mobilepay_migrator and re-apply grants.sql BEFORE switching symlink.
sudo ln -sfn "/opt/mobilepay/releases/$RELEASE_TS" /opt/mobilepay/current

# Restart worker first, then API
sudo systemctl restart mobilepay-worker.service
sudo systemctl restart mobilepay-api.service

# Verify readiness
curl -fsS http://127.0.0.1:9091/actuator/health/readiness
curl -fsS http://127.0.0.1:9092/actuator/health/readiness
```

To roll back to a previous release:
```bash
ls -1 /opt/mobilepay/releases
sudo ln -sfn /opt/mobilepay/releases/<PREVIOUS_TS> /opt/mobilepay/current
sudo systemctl restart mobilepay-worker.service mobilepay-api.service
```
