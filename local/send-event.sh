#!/usr/bin/env bash
# Sends a sample event to a gateway, signed the way the source would. Prints the HTTP status.
# Usage: local/send-event.sh <source> <sample-file> [gateway-url]
# The defaults below are the dummy secrets of docker-compose.yml, not real ones.
set -euo pipefail

source_name=${1:?source: shop, billing, chargebee, fastspring, shopify, woocommerce or example}
sample=${2:?sample file}
url=${3:-http://127.0.0.1:${GATEWAY_PORT:-8080}}

# Sets the headers of standardwebhooks.com for a secret that is used as text.
standard_webhooks() {
    local id timestamp signature
    id=msg-$(date +%s)-$$
    timestamp=$(date +%s)
    signature=$({ printf '%s.%s.' "$id" "$timestamp"; cat "$sample"; } \
        | openssl dgst -sha256 -hmac "$1" -binary | openssl base64)
    headers=(-H "webhook-id: $id" -H "webhook-timestamp: $timestamp" -H "webhook-signature: v1,$signature"
        -H "Content-Type: application/json")
}

# A header with the HMAC-SHA256 of the body, in base64.
hmac_header() {
    headers=(-H "$1: $(openssl dgst -sha256 -hmac "$2" -binary "$sample" | openssl base64)"
        -H "Content-Type: application/json")
}

case "$source_name" in
    fastspring)
        hmac_header X-FS-Signature "${FASTSPRING_WEBHOOK_SECRET:-local-webhook-secret}"
        ;;
    shopify)
        hmac_header X-Shopify-Hmac-Sha256 "${SHOPIFY_WEBHOOK_SECRET:-local-shopify-secret}"
        ;;
    woocommerce)
        hmac_header X-WC-Webhook-Signature "${WOOCOMMERCE_WEBHOOK_SECRET:-local-woocommerce-secret}"
        ;;
    chargebee)
        headers=(-H "Authorization: ${CHARGEBEE_WEBHOOK_AUTH:-Basic bG9jYWw6bG9jYWwtcGFzc3dvcmQ=}"
            -H "Content-Type: application/json")
        ;;
    example)
        headers=(-H "X-Gateway-Token: ${EXAMPLE_TOKEN:-local-example-token}"
            -H "Content-Type: application/x-www-form-urlencoded")
        ;;
    shop)
        standard_webhooks "${SHOP_SECRET:-local-shop-secret}"
        ;;
    billing)
        standard_webhooks "${BILLING_SECRET:-local-billing-secret}"
        ;;
    *)
        echo "unknown source: $source_name" >&2
        exit 1
        ;;
esac

curl -s -o /dev/null -w '%{http_code}\n' "${headers[@]}" --data-binary "@$sample" "$url/webhooks/$source_name"
