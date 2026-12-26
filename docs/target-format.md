# Target files

A target is a system that hears which licenses changed, such as a CRM or a chat. A target file says which changes it
hears about and what the messages look like. The built-in ones are in `src/main/resources/targets/`; your own go into
the directory named by `GATEWAY_MAPPINGS_DIR`, next to your [source files](mapping-format.md), and replace a built-in
one with the same `target`. A file with `target` at the top level is a target, one with `source` a source.
`schema/target.schema.json` gives editors validation.

```yaml
target: mycrm
auth: standard-webhooks
on:
  license.created:
    when: '"mycrm" in change.customerIds'
    send:
      contact: change.customerIds["mycrm"]
      license: change.license
      product: change.product
```

| Key | Value |
|---|---|
| `target` | Name; lower-case letters, digits, hyphens |
| `auth` | `standard-webhooks` (default) or `{ type: header, header: H }`, see [Messages](#messages) |
| `on` | Change type to `{ when, send }`, both optional; `{}` sends every change of that type in full |
| `when` | The change is sent only if this is true. A value that is neither true nor false is an error, as in `send` |
| `send` | The fields of the message. Without it, the message is the whole change |

`when` and the values in `send` are [CEL](https://cel.dev) expressions with one variable, `change`. A literal text needs
two pairs of quotes: `'"active"'`. A value can be a text, an integer, a fraction, true or false, a list or a map; use
`string(...)` for anything else. A field whose value is `null` is left out. A missing field is an error: the message is
not sent, and the delivery fails with the file and line. Test with `has(change.reason)`.

To see the messages for a sample without sending anything, add `--target` to the offline check. It needs no address or
secret:

```bash
java -jar target/gateway.jar check src/main/resources/sources/shop.yaml samples/shop/order-paid.json --target mycrm.yaml
```

## Switching a target on

A target is on once it has an address and a secret. They come from settings only, never from the file:

| Target | Settings |
|---|---|
| `webhook` | `WEBHOOK_URL`, `WEBHOOK_SECRET` |
| your own, say `mycrm` | `GATEWAY_TARGETS_MYCRM_URL`, `GATEWAY_TARGETS_MYCRM_SECRET`. Use a name without hyphens to configure it this way |

The address must be `https` or `http` and must not hold a user name. Plain `http` is meant for a neighbouring container
and logs a warning. With only one of both settings the Gateway does not start.

The built-in target `webhook` sends every change in full and signs it.

## Changes

| Type | Sent when |
|---|---|
| `license.created` | A license was created |
| `license.deactivated` | A license was deactivated |
| `attention.needed` | Something needs an operator, see below. Sent once per problem |

| Field | Value |
|---|---|
| `id` | Id of the change, the same for every attempt |
| `type`, `version`, `at` | Type, `1`, and the time in UTC. A later version may add fields without a new `version` |
| `source` | The source that caused it |
| `customer` | Licensee number |
| `customerIds` | The customer's ids in other systems, by system, as recorded with `licensee.link` |
| `license`, `product`, `template` | License number, product id of the source, license template number |
| `reason` | Why a license was deactivated, for example the refund id, or what needs attention |
| `reference` | For `attention.needed`: the event id, purchase number or customer number |

`attention.needed` is sent when

- an event has failed, keeps being refused by the database, or waits because its source is not configured;
- a sync with NetLicensing has failed 5 times;
- the id of a customer in another system belongs to another customer already;
- a refund finds licenses of 3.0 whose owner is not certain;
- a purchase arrives under a number that belongs to another licensee.

Other problems, such as a refund without its purchase or a failed delivery, appear only in the log and in
`gateway status`.

Fields that do not apply are absent. A change never holds an e-mail address, event content or a secret. A value that
may be an e-mail address is replaced by `***`; such an entry in `customerIds` is left out. If your customer numbers are
e-mail addresses, `customer` is therefore always `***`: record an id of the other system with `licensee.link` and use
`customerIds`.

## Messages

Each message is JSON, sent with `POST`. The header `webhook-id` holds the id of the change.

| `auth` | The request also carries |
|---|---|
| `standard-webhooks` | `webhook-timestamp` and `webhook-signature` of [Standard Webhooks](https://www.standardwebhooks.com). A secret that starts with `whsec_` is base64 after that prefix; any other is used as text |
| `{ type: header, header: H }` | The secret itself in the header `H`, for systems with a simple API key |

- Any `2xx` answer within 10 seconds counts as delivered. Its content is ignored. Redirects are not followed.
- Every other result is tried again after 1 minute, doubling to at most 1 hour. 7 days after the first attempt the
  delivery is given up and reported in the log.
- A message can arrive more than once. Use `webhook-id` to drop repetitions.
- The changes of one license arrive in order; a later one waits until the earlier one is delivered or given up.
  Otherwise the order is not promised. A delivery that was given up and is sent again with `gateway retry` can arrive
  after later changes of its license, so compare `at`.
- `when` is checked again before each attempt. A change that is no longer wanted by then, because the file was changed,
  is dropped.
- A target that is switched on hears about changes from then on. If one is switched off, what still waits for it is
  kept for 7 days after the change.

## n8n, Make and Zapier

None of the three has a setting that checks Standard Webhooks, according to their documentation in December 2026. Let
the Gateway send its secret in a header instead. For that, put this file into the directory named by
`GATEWAY_MAPPINGS_DIR`. It replaces the built-in target `webhook` and keeps its settings `WEBHOOK_URL` and
`WEBHOOK_SECRET`:

```yaml
target: webhook
auth: { type: header, header: x-make-apikey }
on:
  license.created: {}
  license.deactivated: {}
  attention.needed: {}
```

`x-make-apikey` is the name that Make asks for; for n8n and Zapier you can choose another. Each tool answers with a
success once it has taken the message. The Gateway then counts it as delivered, even if the workflow fails later. Use
`webhook-id`, or `id` in the body, to drop repetitions.

To send events to the Gateway, use the [generic format](mapping-format.md#generic-shop-and-billing). The simplest way is
a copy of `shop.yaml` or `billing.yaml` with a `source` of its own and
`verify: { type: token, header: X-Gateway-Token }`. The tool then sends the secret of that source in this header. The sections below say whether it can sign instead, which
the shipped `shop` and `billing` ask for: the header `webhook-signature` is `v1,` followed by the base64 HMAC-SHA256 of
`<webhook-id>.<webhook-timestamp>.<body>`, with the timestamp in seconds and exactly the body that is sent.

This section follows the linked documentation; it was not tried with the tools themselves.

### n8n

- **Receive:** the [Webhook node](https://docs.n8n.io/integrations/builtin/core-nodes/n8n-nodes-base.webhook) with the
  authentication **Header auth**, whose credential holds the header's name and the secret. Set `WEBHOOK_URL` to the
  production URL, which works once the workflow is published. A signature would have to be checked by nodes of your own.
- **Send:** the [HTTP Request node](https://docs.n8n.io/integrations/builtin/core-nodes/n8n-nodes-base.httprequest) with
  **Header auth**. It can also send a signature: the
  [Crypto node](https://docs.n8n.io/integrations/builtin/core-nodes/n8n-nodes-base.crypto) makes an HMAC with SHA256 and
  BASE64. Send the body as **Raw**.

### Make

- **Receive:** a [custom webhook](https://apps.make.com/gateway) with an API key, which is the value of
  `WEBHOOK_SECRET`. The header has to be `x-make-apikey`. If the queue of the webhook is full, Make answers with an
  error and the Gateway tries again.
- **Send:** the [HTTP module](https://apps.make.com/http) with the secret as an API key or in a header. For a signature,
  the function [`sha256`](https://help.make.com/text-and-binary-functions) makes an HMAC if it gets a key, and can return
  base64.

### Zapier

- **Receive:** the trigger [Catch Raw Hook](https://help.zapier.com/hc/en-us/articles/8496288690317) of Webhooks by
  Zapier, which needs a paid plan. We found no setting that checks who is calling: whoever knows the address can start
  the Zap, so keep it secret. This trigger passes on the headers, so a
  [filter](https://help.zapier.com/hc/en-us/articles/8496276332557) as the first step can compare the secret. Use a
  header name without underscores: a user
  [reported](https://community.zapier.com/code-webhooks-52/unable-to-access-custom-headers-from-catch-raw-hooks-51220)
  that one with underscores got lost. The body arrives as text.
- **Send:** a [POST or Custom Request](https://help.zapier.com/hc/en-us/articles/8496326446989) of Webhooks by Zapier
  with the secret under **Headers**. For the nested lists of the generic format, use Custom Request, which sends the JSON
  as you typed it. We found no built-in way to sign; it would take a
  [code step](https://help.zapier.com/hc/en-us/articles/8496310939021).
