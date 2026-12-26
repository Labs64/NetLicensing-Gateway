<p align="center"><img src="assets/netlicensing-gateway-hero.svg" alt="NetLicensing Gateway: your shop sends an order, the Gateway creates the license in NetLicensing and your app validates it. A refund deactivates it, and your other systems are told about each change."></p>

# Labs64 NetLicensing Gateway

[![CI](https://github.com/Labs64/NetLicensing-Gateway/actions/workflows/ci.yml/badge.svg)](https://github.com/Labs64/NetLicensing-Gateway/actions/workflows/ci.yml)
[![NetLicensing Gateway Docker image](https://img.shields.io/badge/Docker-labs64%2Fnetlicensing--gateway-0db7ed.svg)](https://hub.docker.com/r/labs64/netlicensing-gateway)
[![📖 Documentation](https://img.shields.io/badge/📖%20Documentation-Wiki-AB6543.svg)](https://netlicensing.io/wiki/gateway)
[![NetLicensing](https://img.shields.io/badge/NetLicensing-IO-E14817.svg?logo=NetLicensing)](https://netlicensing.io)

The Gateway keeps the licenses in [NetLicensing](https://netlicensing.io) in line with what your customers bought.

- **IN:** a shop or billing system tells the Gateway about purchases, renewals and refunds. The Gateway saves each
  event, answers, and then creates or deactivates licenses. If NetLicensing cannot be reached, it tries again until it
  works. A refund may arrive before its purchase.
- **OUT:** the Gateway tells other systems, such as a CRM or an automation tool, which licenses have changed.

Each system is described by one YAML file: a [mapping file](docs/mapping-format.md) for what comes in, a
[target file](docs/target-format.md) for what goes out. A new system usually needs no Java.

## Connect your platform

| Source | Platform | Events | Setup |
|---|---|---|---|
| [`chargebee`](src/main/resources/sources/chargebee.yaml) | Chargebee | payment, full refund | [Chargebee](docs/platforms.md#chargebee) |
| [`fastspring`](src/main/resources/sources/fastspring.yaml) | FastSpring | purchase, renewal, refund, chargeback | [FastSpring](docs/platforms.md#fastspring) |
| [`shopify`](src/main/resources/sources/shopify.yaml) | Shopify | paid order, returned items | [Shopify](docs/platforms.md#shopify) |
| [`woocommerce`](src/main/resources/sources/woocommerce.yaml) | WooCommerce | completed, refunded, cancelled order | [WooCommerce](docs/platforms.md#woocommerce) |
| [`shop`](src/main/resources/sources/shop.yaml) | Any shop that can send [this JSON](docs/mapping-format.md#generic-shop-and-billing), directly or through a tool | purchase, refund | |
| [`billing`](src/main/resources/sources/billing.yaml) | The same for subscriptions | charge, refund, chargeback, end | |
| [`example`](src/main/resources/sources/example.yaml) | A form post with a shared token, the smallest file to copy | purchase, refund | |

For telling other systems, [`webhook`](src/main/resources/targets/webhook.yaml) sends every change, for tools such as
[n8n, Make and Zapier](docs/target-format.md#n8n-make-and-zapier).

Is your platform missing? Describe it in a [mapping file](docs/mapping-format.md), or send its events through a tool to
`shop` or `billing`. The [billing platform guides](https://netlicensing.io/wiki/billing-platforms) say how many of them
sign their webhooks and which events matter.

## Try it locally

You need a clone of this repository, Docker, bash, curl and openssl. This starts the Gateway next to a fake
NetLicensing, so no accounts are needed:

```bash
docker compose up --build --detach --wait
local/send-event.sh shop samples/shop/order-paid.json
docker compose exec gateway gateway status
docker compose exec gateway gateway explain ord-1-pro
docker compose down --volumes
```

`200` means that the event is saved. `status` counts what was done, and `explain` shows why a license exists. Right
after sending, events or purchases may still be waiting; ask again a few seconds later.

## Run it

Run one Gateway per vendor. Put your settings in a file that is not committed, for example `gateway.env`:

```bash
NETLICENSING_API_KEY=your-netlicensing-api-key
SHOP_SECRET=the-secret-your-shop-signs-with
SHOP_PRODUCT_NUMBER=your-netlicensing-product-number
SHOP_PRODUCTS=your-product-id=license-template-number,another-id=another-template
```

This switches the source `shop` on. For another platform, set [its variables](#sources) instead or as well.

```bash
docker run -d --name gateway -p 8080:8080 --env-file gateway.env -v gateway-data:/data --stop-timeout 90 \
    ghcr.io/labs64/netlicensing-gateway:3.1
```

To build the image yourself, use `docker build -t netlicensing-gateway .` and that name instead.

- **Keep the volume.** `/data` holds what was bought and which licenses exist. To run several containers, use
  [PostgreSQL](docs/operations.md#storage) instead of the volume.
- **Put the Gateway behind HTTPS.** Events arrive at `/webhooks/<source>`, for example `/webhooks/shop`.
  `-p 8080:8080` offers plain HTTP on every network interface. If the HTTPS proxy runs on the same host, use
  `-p 127.0.0.1:8080:8080` instead.
- `GET /actuator/health` reports whether the Gateway and its database are up.
- There is an [example for Amazon ECS](deploy/ecs/README.md).

### Settings

A source is on once its secret is set; it then also needs a product number. A target is on once it has an address and a
secret. To change a setting, [replace the container](docs/operations.md#changing-settings).

| Variable | Meaning |
|---|---|
| `NETLICENSING_API_KEY` | API key with the role Operation (`ROLE_APIKEY_OPERATION`) or higher |
| `NETLICENSING_BASE_URL` | Default `https://go.netlicensing.io/core/v2/rest` |
| `NETLICENSING_TIMEOUT` | Limit for one NetLicensing call, default `30s` |
| `WEBHOOK_URL`, `WEBHOOK_SECRET` | Address and secret of the target `webhook` |
| `GATEWAY_MAPPINGS_DIR` | Directory with your own mapping and target files |
| `GATEWAY_DATABASE_URL`, `GATEWAY_DATABASE_USER`, `GATEWAY_DATABASE_PASSWORD` | [PostgreSQL](docs/operations.md#storage) instead of the volume |
| `GATEWAY_EVENT_RETENTION` | Days to keep the content of events, default `30` |

#### Sources

Each source has these variables:

| Source | Secret | Product number, product map, ignored products |
|---|---|---|
| `chargebee` | `CHARGEBEE_WEBHOOK_AUTH` | `CHARGEBEE_PRODUCT_NUMBER`, `CHARGEBEE_PRODUCTS`, `CHARGEBEE_IGNORED_PRODUCTS` |
| `fastspring` | `FASTSPRING_WEBHOOK_SECRET` | `FASTSPRING_PRODUCT_NUMBER`, `FASTSPRING_PRODUCTS`, `FASTSPRING_IGNORED_PRODUCTS` |
| `shopify` | `SHOPIFY_WEBHOOK_SECRET` | `SHOPIFY_PRODUCT_NUMBER`, `SHOPIFY_PRODUCTS`, `SHOPIFY_IGNORED_PRODUCTS` |
| `woocommerce` | `WOOCOMMERCE_WEBHOOK_SECRET` | `WOOCOMMERCE_PRODUCT_NUMBER`, `WOOCOMMERCE_PRODUCTS`, `WOOCOMMERCE_IGNORED_PRODUCTS` |
| `shop` | `SHOP_SECRET` | `SHOP_PRODUCT_NUMBER`, `SHOP_PRODUCTS`, `SHOP_IGNORED_PRODUCTS` |
| `billing` | `BILLING_SECRET` | `BILLING_PRODUCT_NUMBER`, `BILLING_PRODUCTS`, `BILLING_IGNORED_PRODUCTS` |
| `example` | `EXAMPLE_TOKEN` | `EXAMPLE_PRODUCT_NUMBER`, `EXAMPLE_PRODUCTS` |

- `..._PRODUCT_NUMBER` is the NetLicensing product that receives the licensees.
- `..._PRODUCTS` is `id=template,id=template`: the platform's product id to license template number.
- `..._IGNORED_PRODUCTS` lists products you sell that need no license, separated by commas.
- `FASTSPRING_ACCEPT_TEST_EVENTS` and `SHOPIFY_ACCEPT_TEST_EVENTS` are `false` by default; `true` processes test orders.

A source of your own, say `myshop`, has `GATEWAY_SOURCES_MYSHOP_SECRET`, `GATEWAY_SOURCES_MYSHOP_PRODUCTNUMBER`,
`GATEWAY_SOURCES_MYSHOP_PRODUCTS` and `GATEWAY_SOURCES_MYSHOP_IGNOREDPRODUCTS`. A target of your own, say `mycrm`, has
`GATEWAY_TARGETS_MYCRM_URL` and `GATEWAY_TARGETS_MYCRM_SECRET`. Use names without hyphens to configure them this way.

Secrets can also come [from files](docs/operations.md#secrets-from-files).

### Your own files

Put your mapping and target files into one directory. Mount it and name it in `GATEWAY_MAPPINGS_DIR`, or build an image:

```dockerfile
FROM ghcr.io/labs64/netlicensing-gateway:3.1
COPY mappings/ /mappings/
ENV GATEWAY_MAPPINGS_DIR=/mappings
```

You can [try a mapping](docs/mapping-format.md#try-a-mapping) on a sample without NetLicensing.

## Watch it

The source gets a success as soon as its event is saved. It does not learn that, for example, a product is not mapped,
so watch the Gateway itself:

```bash
docker exec gateway gateway status
```

It lists what needs attention. The same appears as an `ERROR` in the log, with a summary every hour. Failed events and
licenses that cannot be updated are also sent to your targets, as `attention.needed`.
[Operating the Gateway](docs/operations.md) describes all commands.

## Buyer data

Events hold data of your buyers, such as e-mail addresses. The Gateway deletes the content of an event 30 days after it
was applied. [What is stored and for how long](docs/operations.md#buyer-data) has the details. The database is not
encrypted, so keep it on an encrypted disk.

## Upgrading

- **From 3.0:** the Gateway now needs a volume or PostgreSQL. Read
  [Upgrading from 3.0](docs/operations.md#upgrading-from-30) first.
- **From 2.x:** 3.0 was a rewrite. The MyCommerce connector, the FastSpring "remote server request" and the `/log`
  endpoints are gone. **Rotate every API key that was used with a 2.x connector:** 2.x wrote them into its logs.
  Before you switch, remove the remote server request fulfillment from your FastSpring products: orders wait while it
  fails. No license key is sent at checkout any more.

## Working with AI assistants

- [`AGENTS.md`](AGENTS.md) describes the code base for coding assistants.
- Skills in `.claude/skills/`: add a source or target, set up a deployment, troubleshoot a missing license.
- The [NetLicensing MCP server](https://github.com/Labs64/NetLicensing-MCP) lets an assistant inspect licensees and
  licenses.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Questions and bugs go to
[GitHub Issues](https://github.com/Labs64/NetLicensing-Gateway/issues).

## License

[Apache 2.0](LICENSE).
