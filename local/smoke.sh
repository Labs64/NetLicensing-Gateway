#!/usr/bin/env bash
# Builds the image, starts it next to a fake NetLicensing API and sends the sample events.
set -euo pipefail
cd "$(dirname "$0")/.."

GATEWAY=http://127.0.0.1:${GATEWAY_PORT:-8080}
FAKE=http://127.0.0.1:${FAKE_PORT:-8089}

trap 'docker compose down --volumes >/dev/null 2>&1' EXIT
docker compose up --build --detach --wait

expect() { [ "$1" = "$2" ] || { echo "FAIL: $3: expected $2, got $1"; docker compose logs gateway; exit 1; }; }

expect "$(./local/send-event.sh fastspring samples/fastspring/order-completed.json)" 200 "FastSpring order"
expect "$(./local/send-event.sh example samples/example/purchase.txt)" 200 "example purchase"
expect "$(FASTSPRING_WEBHOOK_SECRET=wrong ./local/send-event.sh fastspring samples/fastspring/order-completed.json)" 401 "bad signature"
expect "$(curl -s -o /dev/null -w '%{http_code}' "$GATEWAY/fastspring/log/P001")" 404 "old log endpoint"

# 5 from the FastSpring order, 2 from the example purchase; they are created shortly after the answer
for _ in $(seq 20); do
    created=$(curl -s -X POST "$FAKE/__admin/requests/count" \
        -d '{"method":"POST","urlPath":"/core/v2/rest/license"}' | tr -dc '0-9')
    [ "$created" -ge 7 ] && break
    sleep 1
done
expect "$created" 7 "licenses created"
expect "$(docker compose exec -T gateway id -u)" 10001 "non-root user"
echo "OK"
