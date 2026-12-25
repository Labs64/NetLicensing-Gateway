<img src="https://repository-images.githubusercontent.com/73901823/f634b580-38ce-11eb-8e5f-71b6f1e79d3b">

# Labs64 NetLicensing Gateway

[![CI](https://github.com/Labs64/NetLicensing-Gateway/actions/workflows/ci.yml/badge.svg)](https://github.com/Labs64/NetLicensing-Gateway/actions/workflows/ci.yml)
[![NetLicensing](https://img.shields.io/badge/NetLicensing-IO-E14817.svg?logo=NetLicensing)](https://netlicensing.io)

The Gateway keeps the licenses in [NetLicensing](https://netlicensing.io) in line with what your customers bought.

- **IN:** a shop or billing system tells the Gateway about purchases, renewals and refunds. The Gateway saves each
  event, answers, and then creates or deactivates licenses. If NetLicensing cannot be reached, it tries again until it
  works. A refund may arrive before its purchase.
- **OUT:** the Gateway tells other systems, such as a CRM or an automation tool, which licenses have changed.

Each system is described by one YAML file: a [mapping file](docs/mapping-format.md) for what comes in, a
[target file](docs/target-format.md) for what goes out. A new system usually needs no Java.

These are included:

| File | Direction | For |
|---|---|---|
| [`fastspring`](src/main/resources/sources/fastspring.yaml) | IN | FastSpring webhooks: purchase, renewal, refund, chargeback |
| [`shop`](src/main/resources/sources/shop.yaml) | IN | Any shop that can send [this JSON](docs/mapping-format.md#generic-shop-and-billing), directly or through a tool |
| [`billing`](src/main/resources/sources/billing.yaml) | IN | The same for subscriptions |
| [`example`](src/main/resources/sources/example.yaml) | IN | A form post with a shared token, the smallest file to copy |
| [`webhook`](src/main/resources/targets/webhook.yaml) | OUT | Every change, for tools such as [n8n, Make and Zapier](docs/target-format.md#n8n-make-and-zapier) |

## Try it locally

You need a clone of this repository, Docker, bash, curl and openssl. This starts the Gateway next to a fake
NetLicensing, so no accounts are needed:

```bash
docker compose up --build --detach --wait
local/send-event.sh fastspring samples/fastspring/order-completed.json
docker compose exec gateway gateway status
docker compose exec gateway gateway explain ord-1-pro-monthly
docker compose down --volumes
```

`200` means that the event is saved. `status` counts what was done, and `explain` shows why a license exists. Right
after sending, events or purchases may still be waiting; ask again a few seconds later.

## Run it

Run one Gateway per vendor. Put your settings in a file that is not committed, for example `gateway.env`:

```bash
NETLICENSING_API_KEY=your-netlicensing-api-key
FASTSPRING_WEBHOOK_SECRET=the-hmac-secret-you-set-in-fastspring
FASTSPRING_PRODUCT_NUMBER=your-netlicensing-product-number
FASTSPRING_PRODUCTS=fastspring-product-path=license-template-number,another-path=another-template
```

```bash
docker run -d --name gateway -p 8080:8080 --env-file gateway.env -v gateway-data:/data --stop-timeout 90 \
    ghcr.io/labs64/netlicensing-gateway:3.1
```

To build the image yourself, use `docker build -t netlicensing-gateway .` and that name instead.

- **Keep the volume.** `/data` holds what was bought and which licenses exist. To run several containers, use
  [PostgreSQL](docs/operations.md#storage) instead of the volume.
- **Put the Gateway behind HTTPS.** Events arrive at `/webhooks/<source>`, for example `/webhooks/fastspring`.
  `-p 8080:8080` offers plain HTTP on every network interface. If the HTTPS proxy runs on the same host, use
  `-p 127.0.0.1:8080:8080` instead.
- `GET /actuator/health` reports whether the Gateway and its database are up.
- There is an [example for Amazon ECS](deploy/ecs/README.md).

### Settings

A source is on once its secret is set; it then also needs a product number. A target is on once it has an address and a
secret. To change a setting, [replace the container](docs/operations.md#changing-settings).

| Variable | Meaning |
|---|---|
| `NETLICENSING_API_KEY` | API key that may create and update licensees and licenses |
| `NETLICENSING_BASE_URL` | Default `https://go.netlicensing.io/core/v2/rest` |
| `NETLICENSING_TIMEOUT` | Limit for one NetLicensing call, default `30s` |
| `FASTSPRING_WEBHOOK_SECRET` | The webhook's HMAC SHA256 secret |
| `FASTSPRING_PRODUCT_NUMBER` | NetLicensing product that receives the licensees |
| `FASTSPRING_PRODUCTS` | `id=template,id=template`: FastSpring product path to license template number |
| `FASTSPRING_IGNORED_PRODUCTS` | Products you sell that need no license, separated by commas |
| `FASTSPRING_ACCEPT_TEST_EVENTS` | Default `false`; `true` to process test orders |
| `SHOP_SECRET`, `SHOP_PRODUCT_NUMBER`, `SHOP_PRODUCTS`, `SHOP_IGNORED_PRODUCTS` | The same for `shop` |
| `BILLING_SECRET`, `BILLING_PRODUCT_NUMBER`, `BILLING_PRODUCTS`, `BILLING_IGNORED_PRODUCTS` | The same for `billing` |
| `EXAMPLE_TOKEN`, `EXAMPLE_PRODUCT_NUMBER`, `EXAMPLE_PRODUCTS` | The same for `example` |
| `WEBHOOK_URL`, `WEBHOOK_SECRET` | Address and secret of the target `webhook` |
| `GATEWAY_MAPPINGS_DIR` | Directory with your own mapping and target files |
| `GATEWAY_DATABASE_URL`, `GATEWAY_DATABASE_USER`, `GATEWAY_DATABASE_PASSWORD` | [PostgreSQL](docs/operations.md#storage) instead of the volume |
| `GATEWAY_EVENT_RETENTION` | Days to keep the content of events, default `30` |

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

## FastSpring

In FastSpring, add a webhook with:

- URL `https://your-host/webhooks/fastspring`
- an HMAC SHA256 secret (the same value as `FASTSPRING_WEBHOOK_SECRET`)
- **webhook expansion on**
- events `order.completed`, `subscription.charge.completed`, `return.created`, `chargeback.created`

What happens:

- The licensee number is the FastSpring account id, its alias the buyer's e-mail. Your application validates with
  either; no license key is sent at checkout.
- Buying three of a product creates three licenses, numbered `<order>-<product>-1` to `-3`.
- A renewal creates licenses once per billing period. Trials get no license until the first charge.
- Subscription add-ons are licensed and renewed with their subscription.
- A return deactivates as many licenses as were returned; a money-only partial refund of one item deactivates it.
- A chargeback deactivates the whole order, as far as its products are still in `FASTSPRING_PRODUCTS`.
- A product that is neither mapped nor ignored fails the event. Add it to the settings and
  [replace the container](docs/operations.md#changing-settings): failed events are then applied again.
- If a buyer's e-mail already belongs to another licensee, the licenses wait until you have decided in NetLicensing
  which licensee keeps it.

Known limits:

- **Changes in the middle of a period.** Licenses are created once per billing period. A charge for seats added in
  between creates none, and the log warns `already claimed by another`. Create these licenses by hand.
- **Such a charge arriving too early.** The Gateway takes it for a renewal. If it arrives before the renewal of
  its period, it is licensed and the renewal is not. If it arrives before the first order, both are licensed.
- **A period that is paid again, or a renewal that failed.** A period can stay without a license, and `gateway status`
  shows nothing: see [One license per billing period](docs/mapping-format.md#one-license-per-billing-period).
- **A refund of such a charge** is reported as `purchase not found`, as there is no license to take back. You can
  [dismiss](docs/operations.md#commands) it.
- **Co-term group renewals** (`subscription.group.charge.completed`) are not handled.

## Upgrading

- **From 3.0:** the Gateway now needs a volume or PostgreSQL. Read
  [Upgrading from 3.0](docs/operations.md#upgrading-from-30) first.
- **From 2.x:** 3.0 was a rewrite. The MyCommerce connector, the FastSpring "remote server request" and the `/log`
  endpoints are gone. **Rotate every API key that was used with a 2.x connector:** 2.x wrote them into its logs.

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
