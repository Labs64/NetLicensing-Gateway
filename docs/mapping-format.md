# Mapping files

A mapping describes one source. Built-in files are in `src/main/resources/sources/`; your own go into the directory
named by `GATEWAY_MAPPINGS_DIR` and replace a built-in file with the same `source`. The same directory can hold
[target files](target-format.md), which describe what goes out. `schema/mapping.schema.json` gives editors validation;
add this first line to a file:

```yaml
# yaml-language-server: $schema=https://raw.githubusercontent.com/Labs64/NetLicensing-Gateway/master/schema/mapping.schema.json
```

## Top level

| Key | Value |
|---|---|
| `source` | Name, served at `/webhooks/<source>`; lower-case letters, digits, hyphens |
| `verify` | `{ type: hmac-sha256, header: H, encoding: base64 or hex }`, `{ type: token, header: H }` or `{ type: standard-webhooks }`, see [Verification](#verification) |
| `input` | `json` (default) or `form` (all values are text) |
| `events` | `id`, `type`, optional `each` (list of events, from `body`) and `skip` |
| `ack` | Accepted with a warning, but has no effect since 3.1 |
| `on` | Event type to list of steps. Other types are acknowledged and ignored |

## Verification

| `type` | The request carries |
|---|---|
| `hmac-sha256` | In `header`, the HMAC-SHA256 of the body with the source's secret, in `encoding` |
| `token` | In `header`, the secret itself |
| `standard-webhooks` | The headers `webhook-id`, `webhook-timestamp` and `webhook-signature` of [Standard Webhooks](https://www.standardwebhooks.com). Their names are fixed, so the mapping gives no `header` |

For `standard-webhooks`, a secret that starts with `whsec_` is base64 after that prefix; any other is used as text. A
timestamp more than 5 minutes before or after the Gateway's clock is rejected, and the log says so.

## Expressions

Every value in `events` and in steps is a [CEL](https://cel.dev) expression, except `as`, `onMissing`, `requireMatch`
and `units: all`. A literal text therefore needs two pairs of quotes: `'"order-" + item.id'`.

Variables: `event`, `config` (`products`, `productIds`, `acceptTestEvents`, `productNumber`) and names introduced with
`as`. A missing field is an error that fails the event; test with `has(event.a.b)`.

## Steps

One operation per step, optionally with `when`. A step whose `when` is not true is skipped.

Steps write to the Gateway's own ledger. It records what each customer is owed, and the Gateway then makes NetLicensing
match, so the order in which events arrive does not change the result.

| Operation | Arguments | Effect |
|---|---|---|
| `licensee.ensure` | `number`, `alias`, `properties` | Create the licensee unless it exists; an existing one gets the properties it lacks |
| `licensee.setProperty` | `number`, `name`, `value` | Set one custom property of a licensee. If it does not exist yet, this waits for a `licensee.ensure` in this or another event, and is reported if none arrives |
| `licensee.link` | `number`, `system`, `id` | Record the licensee's id in another system, such as a CRM. A new id replaces the old one. An id that belongs to another licensee is reported and not recorded; the event still succeeds |
| `claim` | `key`, `by`, `as` | `as` is true for later steps if `key` is free or already held by the same `by` |
| `license.create` | `licensee`, `number`, `product`, `quantity`, `properties` | Create from the template mapped to `product`. With `quantity`, creates `number-1` to `number-N` (at most 1000). If the number was bought before, the larger quantity counts |
| `license.deactivate` | `number`, `product`, `units`, `reason`, `onMissing` | Take back what was bought under `number`: a count of `units`, highest first, or `all` (default). The purchase may arrive later and is then reduced |
| `forEach` | `as`, `do`, `requireMatch` | Run steps per list item. With `requireMatch`, its `license.deactivate` steps are reported once, and only if none of them finds its purchase; if none of them runs, the event fails |

### One license per billing period

A subscription can be charged more than once in a period, for example when seats are added. `claim` lets only the first
order of a period create licenses:

```yaml
- claim:
    key: event.subscription.id + "#" + string(event.subscription.sequence)
    by: event.order.id
    as: mine
  when: event.status == "successful"
- license.create: { licensee: event.account, number: event.order.id, product: event.product }
  when: mine
```

The same order can claim the period again, so a repeated event is harmless. If the `claim` step is skipped, `mine` is
false and the period stays free. `claim` replaces `licensee.read`, which was removed in 3.1.

The first order to claim a period keeps it: a claim is never released. A lost claim logs the warning
`already claimed by another` with the event id. The event counts as applied and `gateway status` shows nothing, so watch
the log. A buyer who should get a license can lose the claim this way:

- A charge in the middle of a period arrives before the renewal of that period: the charge is licensed, the renewal is
  not.
- The renewal fails, for example for an unmapped product, and such a charge is applied before the renewal is tried
  again: the charge takes the period, and the renewal then creates nothing.
- The charge that holds the period is refunded or charged back, and the period is paid again: the new payment creates no
  license.

In each case, create the missing license in NetLicensing by hand.

## Rules

- `events.id` must differ between events of the same type. A second event with the same id and type counts as a
  repetition and changes nothing, unless the first one failed, or was ignored and no longer is. An order number is
  therefore not enough for refunds: an order can have several, so use the id of the refund. At most 500 characters, and
  200 for `events.type`.
- Derive numbers from the source's own ids. A repeated event then creates nothing new, and an existing license is never
  re-activated.
- A `number` belongs to the first licensee that buys it. A purchase of another licensee under the same `number` creates
  nothing and is reported.
- Sources that use the same NetLicensing address must not produce the same license number. If two systems can have the
  same order numbers, start the numbers of one with a text of its own:
  `'"shop2-" + event.order.id + "-" + item.product'`.
- A `product` that is ignored is skipped, also if it is mapped as well, and also by a refund or chargeback. To stop
  selling a product, leave it in the product map. One that is neither mapped nor ignored fails a purchase.
- `config.productIds` holds the products in the map now. A step that goes through it to take back a whole order misses
  products that you have removed from the map since.
- A count in `units` needs a `reason` (the refund id), stored with the license so a repeat deactivates nothing more.
  Without a `reason`, all revocations of one `number` count as the same.
- One event must not deactivate the same `number` under the same `reason` twice if either time names a count in `units`:
  only the larger count would be kept, so the event fails. Twice `all` is harmless. Another event may repeat both.
- A `license.deactivate` without its purchase waits for it. `onMissing: fail` (default) reports that, `skip` does not.
- Time-volume templates get `startDate=now`, unless `properties` holds a `startDate`.
- The steps of an event are one transaction: an event that fails leaves nothing behind.
- Never build a number from personal data: numbers are logged.

## Generic shop and billing

Two shipped sources, `shop` and `billing`, take JSON in the format below, from a system that can produce it or from a
tool such as n8n in between. Both verify with `standard-webhooks`. Their [settings](../README.md#settings) start with
`SHOP_` and `BILLING_`.

For another verification or format, copy the mapping and change its `source`. How to send from n8n, Make or Zapier is
described [with the targets](target-format.md#n8n-make-and-zapier).

```json
{
  "id": "evt-1",
  "type": "charge.paid",
  "customer": { "id": "acc-1", "email": "jane@example.com", "links": [{ "system": "mycrm", "id": "crm-77" }] },
  "subscription": { "id": "sub-1", "period": "2026-12" },
  "charge": { "id": "ch-1", "items": [{ "product": "pro-monthly", "quantity": 2 }] }
}
```

`shop` has `order` where `billing` has `charge`, and no `subscription`. All ids, products and `period` are texts.
`quantity` is a number from 1 to 1000. List each product once in a purchase.

| Source | `type` | Besides `id` and `type` | Effect |
|---|---|---|---|
| `shop` | `order.paid` | `customer`, `order` with `items` | Licenses `<order id>-<product>-<n>` for each item |
| `shop` | `order.refunded` | `order.id`, `refund.id`, optional `order.items` | Take back the listed quantities, or the whole order if there is no `items`. That covers the products in `SHOP_PRODUCTS` |
| `billing` | `charge.paid` | `customer`, `charge` with `items`, optional `subscription` | Licenses `<charge id>-<product>-<n>`, once per subscription period |
| `billing` | `charge.refunded` | `charge.id`, `refund.id`, optional `charge.items` | As for the shop |
| `billing` | `chargeback.created` | `charge.id` | Take back the whole charge, as far as its products are in `BILLING_PRODUCTS` |
| `billing` | `subscription.ended` | `charge.id` | For an immediate end: take back that charge. An end of the period needs no event |

- `customer.email` and `customer.links` are optional.
- `subscription.period` is any text that is the same for all charges of one period, and differs for the next. A charge
  without `subscription`, or without its `period`, is a one-time purchase.
- A second charge in a period creates no license, also if the first one was refunded or charged back, see
  [One license per billing period](#one-license-per-billing-period). Its refund changes nothing and is not reported.
- A purchase needs at least one item: without `items`, with an empty list or one that holds only `null`, the event
  fails. In `billing` this also leaves the period free.
- List each product once in a refund too: a second line with the same product fails the event.
- A refund takes back the whole order or charge only if `items` is missing or `null`. An empty list, or one that holds
  only `null`, fails the event and takes nothing back.
- `refund.id` makes a repeated refund harmless.
- In `billing`, a `charge.refunded`, `chargeback.created` or `subscription.ended` that names a charge the Gateway does
  not know, for example by a mistyped id, is not reported (`onMissing: skip`): the sender gets a success and the
  licenses stay active. To check one, run [`gateway explain`](operations.md#commands) `<charge id>-<product>`. For the id
  that was sent, `no purchase has arrived, only refunds` means that it has not reached any license; the right charge
  still shows all its licenses as owed.
- `id` identifies the event, together with `type`. Send the same one when you send an event again.
- Order and charge ids must differ between all sources on one NetLicensing address. They must not be made up of
  another id plus `-` and a product: order `o` with product `a-1` and order `o-a` with product `1` would both be `o-a-1`.

Samples are in `samples/shop/` and `samples/billing/`.

## Try a mapping

```bash
java -jar target/gateway.jar check src/main/resources/sources/fastspring.yaml samples/fastspring/order-completed.json
```

It prints the writes it would make, and what is left waiting for its purchase.

| Option | Use |
|---|---|
| `--products id=template,...` | Check with your product map. Without it every product counts as mapped, but `config.productIds` is empty. An event that goes through it, such as a chargeback, then finds nothing, and the check asks for this option |
| `--existing n1,n2` | Licensees and licenses that already exist |
| `--target <file>` | Also print the [messages](target-format.md) a target would get |

Without a local build, use the image as shown in [Operating the Gateway](operations.md#commands).
