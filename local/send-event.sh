#!/usr/bin/env bash
# Sends a sample event to a gateway, signed the way the source would. Prints the HTTP status.
# Usage: local/send-event.sh <fastspring|example> <sample-file> [gateway-url]
# The defaults below are the dummy secrets of docker-compose.yml, not real ones.
set -euo pipefail

source_name=${1:?source: fastspring or example}
sample=${2:?sample file}
url=${3:-http://127.0.0.1:${GATEWAY_PORT:-8080}}

case "$source_name" in
    fastspring)
        secret=${FASTSPRING_WEBHOOK_SECRET:-local-webhook-secret}
        signature=$(openssl dgst -sha256 -hmac "$secret" -binary "$sample" | openssl base64)
        headers=(-H "X-FS-Signature: $signature" -H "Content-Type: application/json")
        ;;
    example)
        headers=(-H "X-Gateway-Token: ${EXAMPLE_TOKEN:-local-example-token}"
            -H "Content-Type: application/x-www-form-urlencoded")
        ;;
    *)
        echo "unknown source: $source_name" >&2
        exit 1
        ;;
esac

curl -s -o /dev/null -w '%{http_code}\n' "${headers[@]}" --data-binary "@$sample" "$url/webhooks/$source_name"
