#!/usr/bin/env bash
# Builds the image and checks it with Docker, next to a fake NetLicensing and a fake CRM. Removes what it has started.
# Needs Docker, curl and openssl.
# Usage: local/smoke.sh [check...]    all checks, or those named, such as check_postgres
set -euo pipefail
cd "$(dirname "$0")/.."

RUN=gateway-smoke-$$-$RANDOM
IMAGE=$RUN:base
DERIVED=$RUN:derived
WIREMOCK=wiremock/wiremock:3.13.1
POSTGRES=postgres:18-alpine
PATIENCE=${PATIENCE:-90} # seconds
API=/core/v2/rest

mkdir -p target
FILES=$(mktemp -d "$PWD/target/$RUN.XXXXXX")
# the user of the Gateway has to read what is mounted from here
chmod 755 "$FILES"

clean_up() {
    # a second Ctrl-C must not cut it off
    trap '' INT TERM
    trap - EXIT
    containers=$(docker ps -aq --filter "label=run=$RUN") || true
    # -v: also the volumes without a name that some images ask for
    [ -z "$containers" ] || docker rm -fv $containers >/dev/null || true
    compose down --volumes >/dev/null 2>&1 || true
    volumes=$(docker volume ls -q --filter "label=run=$RUN") || true
    [ -z "$volumes" ] || docker volume rm $volumes >/dev/null || true
    docker network rm "$RUN" >/dev/null 2>&1 || true
    docker rmi -f "$DERIVED" "$IMAGE" >/dev/null 2>&1 || true
    rm -rf "$FILES"
}

compose() {
    GATEWAY_IMAGE=$IMAGE GATEWAY_PORT=0 FAKE_PORT=0 docker compose -p "$RUN" "$@"
}

# tools of the checks

# build <docker build option...>: quiet, unless it fails
build() {
    docker build --progress=plain "$@" >"$FILES/build.log" 2>&1 || {
        cat "$FILES/build.log" >&2
        fail "docker build"
    }
}

fail() {
    echo "FAIL: $1" >&2
    exit 1
}

# expect <actual> <expected> <what>
expect() {
    [ "$1" = "$2" ] || fail "$3: expected '$2', got '$1'"
}

# expect_in <text> <part> <what>
expect_in() {
    case "$1" in
        *"$2"*) ;;
        *) fail "$3: '$2' is missing in: $(printf '%s' "$1" | tail -c 500)" ;;
    esac
}

# expect_not_in <text> <part> <what>
expect_not_in() {
    case "$1" in
        *"$2"*) fail "$3" ;;
    esac
}

# wait_for <expected> <what> <command...>: until the command prints it
wait_for() {
    local expected=$1 what=$2 actual="" end=$((SECONDS + PATIENCE))
    shift 2
    while [ $SECONDS -lt $end ]; do
        actual=$("$@" 2>/dev/null) || true
        [ "$actual" != "$expected" ] || return 0
        sleep 0.5
    done
    fail "$what: expected '$expected' within $PATIENCE seconds, got '$actual'"
}

volume() {
    docker volume create --label "run=$RUN" "$RUN-$1" >/dev/null
}

# gateway <name> <docker run option...>: starts one and waits until it is up
gateway() {
    launch "$@"
    local url end=$((SECONDS + PATIENCE))
    while ! { url=$(url "$1") && curl -fs -o /dev/null "$url/actuator/health"; } 2>/dev/null; do
        [ "$(docker inspect -f '{{.State.Running}}' "$RUN-$1")" = true ] || fail "$1 has stopped"
        [ $SECONDS -lt $end ] || fail "$1 is not up after $PATIENCE seconds"
        sleep 0.5
    done
}

launch() {
    local name=$1
    shift
    docker run -d --name "$RUN-$name" --label "run=$RUN" --network "$RUN" -p 127.0.0.1::8080 \
        --env-file "$FILES/gateway.env" "$@" "${GATEWAY_IMAGE:-$IMAGE}" >/dev/null
}

# stopped <name>: waits until it has stopped by itself, with an error, and prints its log
stopped() {
    wait_for exited "$1 stops by itself" docker inspect -f '{{.State.Status}}' "$RUN-$1"
    [ "$(docker inspect -f '{{.State.ExitCode}}' "$RUN-$1")" != 0 ] || fail "$1 has stopped without an error"
    docker logs "$RUN-$1" 2>&1
}

url() {
    local address
    address=$(docker port "$RUN-$1" 8080/tcp | head -n 1)
    [ -n "$address" ] && echo "http://$address"
}

# ops <name> <command...>: as an operator does
ops() {
    local name=$1
    shift
    docker exec "$RUN-$name" gateway "$@"
}

# event <sample> <order>: a file with the sample for an order of its own, so that the checks do not meet
event() {
    local file
    file=$FILES/$2-$(basename "$1")
    sed -e "s/ord-1/$2/g" -e "s/\"evt-/\"$2-evt-/" "samples/$1" >"$file"
    echo "$file"
}

# send <name> <source> <file>
send() {
    expect "$(./local/send-event.sh "$2" "$3" "$(url "$1")")" 200 "answer to $(basename "$3")"
}

# requests <path> <part of the body>: how many POST requests the fake has got
requests() {
    curl -fs -X POST "$FAKE/__admin/requests/count" \
        -d "{\"method\":\"POST\",\"urlPath\":\"$1\",\"bodyPatterns\":[{\"contains\":\"$2\"}]}" \
        | sed -n 's/.*"count" *: *\([0-9]*\).*/\1/p'
}

created() {
    requests "$API/license" "number=$1-pro-"
}

# the checks

check_order_restart_refund() {
    local log
    volume shop
    gateway shop -v "$RUN-shop:/data"
    expect "$(docker exec "$RUN-shop" id -u)" 10001 "user"
    send shop shop "$(event shop/order-paid.json order)"
    wait_for 3 "licenses of the order" created order
    wait_for "0 0 1" "purchases waiting, failed and done" purchases shop
    log=$(docker logs "$RUN-shop" 2>&1)
    expect_not_in "$log" "not a mounted volume" "warns although there is a volume"

    docker rm -f "$RUN-shop" >/dev/null
    gateway shop -v "$RUN-shop:/data"
    expect_in "$(ops shop status)" "Nothing needs attention." "status in a new container"
    expect_in "$(ops shop events)" "applied   shop/order-evt-1 order.paid" "events in a new container"
    send shop shop "$(event shop/order-paid.json order)"

    send shop shop "$(event shop/order-refunded.json order)"
    wait_for 1 "deactivated licenses" requests "$API/license/order-pro-3" "active=false"
    expect_in "$(ops shop explain order-pro)" "3 bought, 2 owed" "explain after the refund"
    expect "$(requests "$API/license/order-pro-2" "active=false")" 0 "other deactivated licenses"
    expect "$(created order)" 3 "licenses after the same order again"
}

purchases() {
    ops "$1" status | awk '$1 == "purchases" { print $2, $3, $4 }'
}

check_signed_changes() {
    gateway crm -e WEBHOOK_URL=http://fake:8080/crm -e WEBHOOK_SECRET=local-crm-secret
    send crm shop "$(event shop/order-paid.json crm)"
    wait_for 1 "message about a new license" requests /crm '\"license\":\"crm-pro-3\"'
    send crm shop "$(event shop/order-refunded.json crm)"
    wait_for 1 "message about a deactivated license" requests /crm '\"type\":\"license.deactivated\"'
    wait_for "0 0" "deliveries waiting and failed" deliveries crm
    expect_signed license.created
    expect_signed license.deactivated
}

deliveries() {
    ops "$1" targets | awk '$1 == "webhook" { print $2, $3 }'
}

# expect_signed <type>: as a receiver checks one of the messages
expect_signed() {
    local request id timestamp signature
    request=$(curl -fs -X POST "$FAKE/__admin/requests/find" -d "{\"method\":\"POST\",\"urlPath\":\"/crm\",
        \"bodyPatterns\":[{\"contains\":\"\\\"type\\\":\\\"$1\\\"\"},{\"contains\":\"crm-pro-3\"}]}")
    id=$(field webhook-id "$request")
    timestamp=$(field webhook-timestamp "$request")
    field bodyAsBase64 "$request" | openssl base64 -d -A >"$FILES/message"
    signature=$({ printf '%s.%s.' "$id" "$timestamp"; cat "$FILES/message"; } \
        | openssl dgst -sha256 -hmac local-crm-secret -binary | openssl base64)
    expect_in "$(cat "$FILES/message")" "\"type\":\"$1\"" "message"
    expect "$(field webhook-signature "$request")" "v1,$signature" "signature of $1"
}

# field <name> <json>: the first one with this name, whatever its case
field() {
    printf '%s\n' "$2" | grep -i "\"$1\" *:" | head -n 1 | sed 's/^[^:]*: *"\(.*\)".*$/\1/'
}

check_kill() {
    volume kill
    # slow enough to be killed during the call
    curl -fs -o /dev/null -X POST "$FAKE/__admin/mappings" -d @- <<EOF
{ "priority": 1,
  "request": { "method": "POST", "urlPath": "$API/license", "bodyPatterns": [{ "contains": "number=kill-pro-" }] },
  "response": { "status": 200, "fixedDelayMilliseconds": 1500, "headers": { "Content-Type": "application/xml" },
    "body": "<netlicensing xmlns=\"http://netlicensing.labs64.com/schema/context\"><infos/><items><item type=\"License\"><property name=\"number\">L001</property><property name=\"active\">true</property></item></items></netlicensing>" } }
EOF
    gateway kill -v "$RUN-kill:/data"
    send kill shop "$(event shop/order-paid.json kill)"
    wait_for 1 "first license" created kill
    docker kill "$RUN-kill" >/dev/null
    docker rm "$RUN-kill" >/dev/null
    [ "$(created kill)" -lt 3 ] || fail "was done before it was killed"

    gateway kill -v "$RUN-kill:/data"
    wait_for "0 0 1" "purchases after the kill" purchases kill
    expect "$(ops kill explain kill-pro | grep -c 'kill-pro-[123] active')" 3 "licenses after the kill"
}

check_second_container() {
    volume twice
    gateway first -v "$RUN-twice:/data"
    launch second -v "$RUN-twice:/data"
    expect_in "$(stopped second)" "Another Gateway uses the data directory /data" "message"
    expect_in "$(ops first status)" "Nothing needs attention." "the first one goes on"
}

check_without_volume() {
    gateway lost
    expect_in "$(docker logs "$RUN-lost" 2>&1)" "/data is not a mounted volume" "warning"
}

check_volume_of_root() {
    volume root
    # not empty, as Docker gives an empty one the owner that the image wants
    docker run --rm --label "run=$RUN" --user 0 -v "$RUN-root:/data" --entrypoint sh "$IMAGE" \
        -c 'touch /data/file && chown 0:0 /data && chmod 755 /data'
    launch root -v "$RUN-root:/data"
    expect_in "$(stopped root)" "Cannot write to the data directory /data" "message"
}

check_read_only() {
    volume read
    gateway read --read-only --tmpfs /tmp -v "$RUN-read:/data"
    send read shop "$(event shop/order-paid.json read)"
    wait_for 3 "licenses" created read
    wait_for "0 0 1" "purchases" purchases read
    expect "$(curl -s "$(url read)/actuator/health")" '{"status":"UP"}' "health"
    # ECS Exec runs commands as root
    expect_in "$(docker exec --user 0 "$RUN-read" gateway status 2>&1)" "Nothing needs attention." "status as root"
    docker stop -t 90 "$RUN-read" >/dev/null
    expect "$(docker inspect -f '{{.State.ExitCode}}' "$RUN-read")" 143 "exit code after a stop"
}

check_postgres() {
    # what Spring would take for a placeholder or an expression, and a newline as an editor adds it
    local log password='p${a}w#{1}'
    docker run -d --name "$RUN-postgres" --label "run=$RUN" --network "$RUN" --network-alias database \
        -e POSTGRES_USER=gateway -e "POSTGRES_PASSWORD=$password" "$POSTGRES" >/dev/null
    # with an address, as it does not listen there until it is set up
    wait_for ready "PostgreSQL" docker exec "$RUN-postgres" sh -c 'pg_isready -q -h 127.0.0.1 -U gateway && echo ready'
    mkdir "$FILES/secrets"
    printf '%s\n' "$password" >"$FILES/secrets/GATEWAY_DATABASE_PASSWORD"
    # only bound by its name
    printf 'http://fake:8080/crm\r\n' >"$FILES/secrets/GATEWAY_TARGETS_WEBHOOK_URL"
    printf 'local-crm-secret\n' >"$FILES/secrets/GATEWAY_TARGETS_WEBHOOK_SECRET"

    gateway pg -v "$FILES/secrets:/run/secrets:ro" -e GATEWAY_DATABASE_USER=gateway \
        -e GATEWAY_DATABASE_URL=jdbc:postgresql://database/gateway
    send pg shop "$(event shop/order-paid.json pg)"
    wait_for 3 "licenses" created pg
    wait_for 1 "message" requests /crm '\"license\":\"pg-pro-3\"'
    wait_for "0 0" "deliveries waiting and failed" deliveries pg
    expect "$(docker exec "$RUN-postgres" psql -U gateway -Atc 'SELECT state FROM event')" APPLIED "event in PostgreSQL"
    log=$(docker logs "$RUN-pg" 2>&1)
    expect_not_in "$log" "not a mounted volume" "warns although PostgreSQL is used"
    expect_not_in "$log" 'p${a}' "the password is in the log"
    expect_not_in "$log" local-crm-secret "the secret of the target is in the log"
}

check_derived_image() {
    mkdir -p "$FILES/derived/mappings"
    sed 's/^source: example$/source: myshop/' src/main/resources/sources/example.yaml >"$FILES/derived/mappings/myshop.yaml"
    cat >"$FILES/derived/Dockerfile" <<EOF
FROM $IMAGE
COPY mappings/ /mappings/
ENV GATEWAY_MAPPINGS_DIR=/mappings
EOF
    build -t "$DERIVED" "$FILES/derived"

    # no server, no settings, only the image
    expect_in "$(docker run --rm --label "run=$RUN" --entrypoint gateway -v "$PWD/samples:/samples:ro" "$DERIVED" \
        check /mappings/myshop.yaml /samples/example/purchase.txt 2>&1)" "create license 1001-pro-2" "check"

    GATEWAY_IMAGE=$DERIVED gateway derived -e GATEWAY_SOURCES_MYSHOP_SECRET=local-token \
        -e GATEWAY_SOURCES_MYSHOP_PRODUCTNUMBER=P001 -e GATEWAY_SOURCES_MYSHOP_PRODUCTS=pro=E001
    expect "$(curl -s -o /dev/null -w '%{http_code}' -H 'X-Gateway-Token: local-token' \
        -H 'Content-Type: application/x-www-form-urlencoded' \
        -d 'event=purchase&order_id=derived&customer_id=c1&product=pro&quantity=2' \
        "$(url derived)/webhooks/myshop")" 200 "answer"
    wait_for 2 "licenses" created derived
}

# The sandbox of the README, with every shipped source.
check_compose() {
    compose up --detach --wait --quiet-pull >/dev/null 2>&1 || fail "docker compose up: $(compose logs 2>&1)"
    local url FAKE
    url=http://$(compose port gateway 8080)
    FAKE=http://$(compose port netlicensing 8080)
    expect "$(./local/send-event.sh fastspring samples/fastspring/order-completed.json "$url")" 200 "FastSpring order"
    expect "$(./local/send-event.sh example samples/example/purchase.txt "$url")" 200 "example purchase"
    expect "$(./local/send-event.sh shop samples/shop/order-paid.json "$url")" 200 "shop order"
    expect "$(./local/send-event.sh billing samples/billing/charge-paid.json "$url")" 200 "billing charge"
    expect "$(./local/send-event.sh shopify samples/shopify/order-paid.json "$url")" 200 "Shopify order"
    expect "$(./local/send-event.sh woocommerce samples/woocommerce/order-completed.json "$url")" 200 "WooCommerce order"
    expect "$(./local/send-event.sh chargebee samples/chargebee/payment-succeeded.json "$url")" 200 "Chargebee payment"
    expect "$(FASTSPRING_WEBHOOK_SECRET=wrong ./local/send-event.sh fastspring \
        samples/fastspring/order-completed.json "$url")" 401 "bad signature"
    expect "$(SHOP_SECRET=wrong ./local/send-event.sh shop samples/shop/order-paid.json "$url")" 401 \
        "bad standard-webhooks signature"
    expect "$(curl -s -o /dev/null -w '%{http_code}' "$url/fastspring/log/P001")" 404 "old log endpoint"
    # 5 from the FastSpring order, 2 from the example purchase, 3 from the shop order, 2 from the billing charge,
    # 3 each from Shopify, WooCommerce and Chargebee
    wait_for 21 "licenses" requests "$API/license" number=
}

ALL="check_order_restart_refund check_signed_changes check_kill check_second_container check_without_volume
    check_volume_of_root check_read_only check_postgres check_derived_image check_compose"

trap clean_up EXIT
trap 'exit 130' INT TERM

build -t "$IMAGE" .
docker network create --label "run=$RUN" "$RUN" >/dev/null
docker run -d --name "$RUN-fake" --label "run=$RUN" --network "$RUN" --network-alias fake -p 127.0.0.1::8080 \
    -v "$PWD/local/wiremock:/home/wiremock:ro" "$WIREMOCK" >/dev/null
FAKE=$(url fake)
wait_for 200 "the fake NetLicensing" curl -s -o /dev/null -w '%{http_code}' "$FAKE/__admin/mappings"

cat >"$FILES/gateway.env" <<'EOF'
NETLICENSING_BASE_URL=http://fake:8080/core/v2/rest
NETLICENSING_API_KEY=local-api-key
SHOP_SECRET=local-shop-secret
SHOP_PRODUCT_NUMBER=P001
SHOP_PRODUCTS=pro=E001
GATEWAY_OPS_SOCKET=
EOF

failed=""
[ $# -gt 0 ] || set -- $ALL
for check in "$@"; do
    started=$SECONDS
    # not as a condition, which would switch off "set -e" in the check
    set +e
    (set -e; "$check")
    code=$?
    set -e
    if [ $code -eq 0 ]; then
        echo "ok   $check ($((SECONDS - started)) s)"
    else
        echo "FAIL $check"
        failed="$failed $check"
        for container in $(docker ps -aq --filter "label=run=$RUN" --filter "ancestor=$IMAGE"); do
            echo "--- log of $(docker inspect -f '{{.Name}}' "$container")"
            docker logs --tail 40 "$container" 2>&1 | cut -c 1-400
        done
    fi
    # the next one starts with a clean slate, apart from the fake
    for container in $(docker ps -aq --filter "label=run=$RUN"); do
        [ "$(docker inspect -f '{{.Name}}' "$container")" = "/$RUN-fake" ] || docker rm -fv "$container" >/dev/null
    done
done
[ -z "$failed" ] || { echo "FAILED:$failed"; exit 1; }
echo "OK"
