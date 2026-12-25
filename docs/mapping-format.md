# Mapping files

A mapping describes one source. Built-in files are in `src/main/resources/sources/`; your own go into the directory
named by `GATEWAY_MAPPINGS_DIR` and replace a built-in file with the same `source`. `schema/mapping.schema.json` gives
editors validation; add this first line to a file:

```yaml
# yaml-language-server: $schema=https://raw.githubusercontent.com/Labs64/NetLicensing-Gateway/master/schema/mapping.schema.json
```

## Top level

| Key | Value |
|---|---|
| `source` | Name, served at `/webhooks/<source>`; lower-case letters, digits, hyphens |
| `verify` | `{ type: hmac-sha256, header: H, encoding: base64 or hex }` or `{ type: token, header: H }` |
| `input` | `json` (default) or `form` (all values are text) |
| `events` | `id`, `type`, optional `each` (list of events, from `body`) and `skip` |
| `ack` | Accepted with a warning, but has no effect since 3.1 |
| `on` | Event type to list of steps. Other types are acknowledged and ignored |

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
| `licensee.setProperty` | `number`, `name`, `value` | Set one custom property of a licensee that a `licensee.ensure` has named, in this or another event |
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

The first order to claim a period wins: if a mid-period charge arrives before the renewal of that period, the charge is
licensed and the renewal is not.

## Rules

- `events.id` must be different for every event of the source. A second event with the same id counts as a repetition and
  changes nothing, so a purchase and its refund must not share one. At most 500 characters.
- Derive numbers from the source's own ids. A repeated event then creates nothing new, and an existing license is never
  re-activated.
- A `product` that is ignored is skipped; one that is neither mapped nor ignored fails the event.
- A count in `units` needs a `reason` (the refund id), stored with the license so a repeat deactivates nothing more.
  Without a `reason`, all revocations of one `number` count as the same.
- A `license.deactivate` without its purchase waits for it. `onMissing: fail` (default) reports that, `skip` does not.
- Time-volume templates get `startDate=now`.
- The steps of an event are one transaction: an event that fails leaves nothing behind.
- Never build a number from personal data: numbers are logged.

## Try a mapping

```bash
java -jar target/gateway.jar check src/main/resources/sources/fastspring.yaml samples/fastspring/order-completed.json
```

It prints the writes it would make, and what is left waiting for its purchase. `--products id=template,...` checks the
product map; `--existing n1,n2` declares licensees and licenses that already exist.
