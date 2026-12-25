<img src="https://repository-images.githubusercontent.com/73901823/f634b580-38ce-11eb-8e5f-71b6f1e79d3b">

# Labs64 NetLicensing Gateway

[![CI](https://github.com/Labs64/NetLicensing-Gateway/actions/workflows/ci.yml/badge.svg)](https://github.com/Labs64/NetLicensing-Gateway/actions/workflows/ci.yml)
[![NetLicensing](https://img.shields.io/badge/NetLicensing-IO-E14817.svg?logo=NetLicensing)](https://netlicensing.io)

The Gateway turns events from external systems into [NetLicensing](https://netlicensing.io) licensees and licenses.
Each source is described by one [mapping file](docs/mapping-format.md): how to verify its requests, where the events
are, and what each event does. A new source needs no Java.

Shipped sources:

| Source | What it does |
|---|---|
| [`fastspring`](src/main/resources/sources/fastspring.yaml) | FastSpring webhooks: purchase, renewal, refund, chargeback |
| [`example`](src/main/resources/sources/example.yaml) | A form post with a shared token; copy it to add your own |

## Try it locally

You need Docker. This starts the Gateway next to a fake NetLicensing API, so no accounts are needed:

```bash
docker compose up --build --detach --wait
local/send-event.sh fastspring samples/fastspring/order-completed.json
docker compose logs gateway
docker compose down
```

`local/smoke.sh` does the same and checks the results.

## Run it

The Gateway serves one vendor per deployment and stores nothing. Run **one instance**: refunds of the same order are
serialized inside the process.

Put your settings in a file that is not committed, for example `gateway.env`:

```bash
NETLICENSING_API_KEY=your-netlicensing-api-key
FASTSPRING_WEBHOOK_SECRET=the-hmac-secret-you-set-in-fastspring
FASTSPRING_PRODUCT_NUMBER=your-netlicensing-product-number
FASTSPRING_PRODUCTS=fastspring-product-path=license-template-number,another-path=another-template
```

```bash
docker build -t netlicensing-gateway .
docker run --env-file gateway.env -p 8080:8080 netlicensing-gateway
```

Released versions are published as `ghcr.io/labs64/netlicensing-gateway`. Put the Gateway behind HTTPS.
`GET /actuator/health` reports whether it is up.

### Settings

| Variable | Meaning |
|---|---|
| `NETLICENSING_API_KEY` | API key that may create and update licensees and licenses |
| `NETLICENSING_BASE_URL` | Default `https://go.netlicensing.io/core/v2/rest` |
| `NETLICENSING_TIMEOUT` | Limit for one NetLicensing call, default `30s` |
| `FASTSPRING_WEBHOOK_SECRET` | Enables the source. The webhook's HMAC SHA256 secret |
| `FASTSPRING_PRODUCT_NUMBER` | NetLicensing product that receives the licensees |
| `FASTSPRING_PRODUCTS` | `id=template,id=template`: FastSpring product path to license template number |
| `FASTSPRING_IGNORED_PRODUCTS` | Products you sell that need no license |
| `FASTSPRING_ACCEPT_TEST_EVENTS` | Default `false`; `true` to process test orders |
| `EXAMPLE_TOKEN`, `EXAMPLE_PRODUCT_NUMBER`, `EXAMPLE_PRODUCTS` | The same for the example source |
| `GATEWAY_MAPPINGS_DIR` | Directory with your own mapping files |

For a source of your own, say `myshop`, set `GATEWAY_SOURCES_MYSHOP_SECRET`, `GATEWAY_SOURCES_MYSHOP_PRODUCTNUMBER`
and `GATEWAY_SOURCES_MYSHOP_PRODUCTS`. Use a source name without hyphens to configure it this way.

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
- A return deactivates as many licenses as were returned; a money-only partial refund of one item deactivates it.
  A chargeback deactivates the whole order.
- A product that is neither mapped nor ignored fails the event, and FastSpring retries it for 7 days.
- A buyer e-mail that already belongs to another licensee also fails the event.
- Subscription add-ons are licensed and renewed with their subscription.

Known limits. In these cases the event is acknowledged, so check the licensee by hand:

- Licenses are created once per billing period. A proration charge (for example seats added mid-period) and a renewal
  that arrives after a later one create nothing; the log says `processed: nothing to do`.
- Co-term group renewals (`subscription.group.charge.completed`) are not handled.
- If a chargeback arrives while its order is still being retried, the retry can create the remaining licenses.

## Check a mapping without NetLicensing

```bash
mvn -B package
java -jar target/gateway.jar check src/main/resources/sources/example.yaml samples/example/purchase.txt
```

## Upgrading from 2.x

3.0 is a rewrite: the MyCommerce connector, the FastSpring "remote server request" and the `/log` endpoints are gone.
**Rotate every API key that was used with a 2.x connector:** 2.x wrote them into its logs.

## Working with AI assistants

- [`AGENTS.md`](AGENTS.md) describes the code base for coding assistants.
- Skills in `.claude/skills/`: add a source, set up a deployment, troubleshoot a missing license.
- The [NetLicensing MCP server](https://github.com/Labs64/NetLicensing-MCP) lets an assistant inspect licensees and
  licenses.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Questions and bugs go to
[GitHub Issues](https://github.com/Labs64/NetLicensing-Gateway/issues).

## License

[Apache 2.0](LICENSE).
