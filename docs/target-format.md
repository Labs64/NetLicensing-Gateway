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

The built-in target `webhook` sends every change in full, so an automation tool needs settings only.

## Changes

| Type | Sent when |
|---|---|
| `license.created` | A license was created |
| `license.deactivated` | A license was deactivated |
| `attention.needed` | An event failed, a sync failed 5 times, or a customer id clashed; once per problem |

| Field | Value |
|---|---|
| `id` | Id of the change, the same for every attempt |
| `type`, `version`, `at` | Type, `1`, and the time in UTC. A later version may add fields without a new `version` |
| `source` | The source that caused it |
| `customer` | Licensee number |
| `customerIds` | The customer's ids in other systems, by system, as recorded with `licensee.link` |
| `license`, `product`, `template` | License number, product id of the source, license template number |
| `reason` | Why a license was deactivated, for example the refund id, or what needs attention |
| `reference` | For `attention.needed`: the event id or purchase number |

Fields that do not apply are absent. A change never holds an e-mail address, event content or a secret. A value that
may be an e-mail address is replaced by `***`; such an entry in `customerIds` is left out.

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
  Otherwise the order is not promised.
- `when` is checked again before each attempt. A change that is no longer wanted by then, because the file was changed,
  is dropped.
- A target that is switched on hears about changes from then on. If one is switched off, what still waits for it is
  kept for 7 days after the change.
