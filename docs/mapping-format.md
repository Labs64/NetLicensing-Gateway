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
| `ack` | `all-or-nothing` (default: `200` or `500`) or `processed-ids` (`200`, `202` with ids, or `500`) |
| `on` | Event type to list of steps. Other types are acknowledged and ignored |

## Expressions

Every value in `events` and in steps is a [CEL](https://cel.dev) expression, except `as`, `onMissing`, `requireMatch`
and `units: all`. A literal text therefore needs two pairs of quotes: `'"fsSeq_" + item.id'`.

Variables: `event`, `config` (`products`, `productIds`, `acceptTestEvents`, `productNumber`) and names introduced with
`as`. A missing field is an error that fails the event; test with `has(event.a.b)`.

## Steps

One operation per step, optionally with `when`.

| Operation | Arguments | Effect |
|---|---|---|
| `licensee.ensure` | `number`, `alias`, `properties` | Create the licensee unless it exists |
| `licensee.read` | `number`, `as` | Its custom properties; fails if the licensee is missing |
| `licensee.setProperty` | `number`, `name`, `value` | Set one custom property |
| `license.create` | `licensee`, `number`, `product`, `quantity`, `properties` | Create from the template mapped to `product`. With `quantity`, creates `number-1` to `number-N` (at most 1000) |
| `license.deactivate` | `number`, `product`, `units`, `reason`, `onMissing` | Set inactive. With `units` (a count or `all`), acts on `number-1..N`, highest first |
| `forEach` | `as`, `do`, `requireMatch` | Run steps per list item. `requireMatch` fails if nothing was found to deactivate |

## Rules of the engine

- Derive numbers from the source's own ids. A repeated event then creates nothing new, and an existing license is never
  re-activated.
- A `product` that is ignored is skipped; one that is neither mapped nor ignored fails the event.
- A count in `units` needs a `reason` (the refund id), stored with the license so a repeat deactivates nothing more.
- `onMissing: fail` (default) makes the source retry, `skip` carries on.
- Time-volume templates get `startDate=now`.
- Steps are not a transaction: a retried event runs again from the start.
- Never build a number from personal data: numbers are logged.

## Try a mapping

```bash
java -jar target/gateway.jar check src/main/resources/sources/fastspring.yaml samples/fastspring/order-completed.json
```

It prints the writes it would make. `--products id=template,...` checks the product map; `--existing n1,n2` declares
licensees and licenses that already exist.
