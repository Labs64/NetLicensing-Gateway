---
name: gateway-troubleshoot
description: Use when a buyer is missing a license, a license was not deactivated, another system did not hear about a change, a source reports failing webhook deliveries, or the Gateway reports a problem.
---

# Trace a missing or wrong license

Never paste payloads, keys or buyer data into the chat or into issues.

Where a fix changes a setting, replace the container as described under "Changing settings" in `docs/operations.md`.
`docker restart` would keep the old value. Failed events are applied again at the start.

1. Ask the Gateway what needs attention: `docker exec <container> gateway status`, or in the sandbox
   `docker compose exec gateway gateway status`.
2. Ask about the purchase: `gateway explain <number>` takes a purchase number (`ord-1-pro`) or a license number
   (`ord-1-pro-2`). It shows the events behind it, how many licenses are owed, the last sync and the deliveries.
3. If it says `Nothing is known about`, look for the event with `gateway events`. If it is not there either, the source
   did not get it through: look in its delivery log for the answer of the Gateway.

| Answer | Cause | Fix |
|---|---|---|
| `404` | No source of this name is enabled | Correct the name at the end of the address, or set the secret of the source. The log lists the `Enabled sources` |
| `401`, log `verification failed` | Secret differs, a proxy changed the body, or for `standard-webhooks` a clock is wrong | Set the same secret on both sides; check the clocks |
| `400`, log `unreadable body` | Payload does not fit `events` in the mapping | Compare with the samples under `samples/` |
| `413` | Body larger than 1 MB | Send fewer events at once |
| `500`, log `not saved` | The database cannot be reached | Fix it; the source has to send the event again |

4. If it is there, match the reason that `status`, `events` or `explain` shows:

| Reason | Cause | Fix |
|---|---|---|
| `unmapped product X` | Product not in the map | Add it to the settings, or list it as ignored |
| `expression failed at file:line` | Field missing, in FastSpring often webhook expansion off | Turn expansion on and have the source send it again, or guard with `has()` |
| `source not configured` | Its secret or file is gone | Put it back (after a mapping file, `docker restart <container>`), or `dismiss` the event |
| `alias already belongs to another licensee` | Same e-mail on two accounts | Decide in NetLicensing which licensee keeps the alias; the next try succeeds |
| `Timeout`, `ConnectException` or a `5xx` status | NetLicensing cannot be reached | Wait; it is tried again at least once an hour |
| `licensee not found` | A property or a purchase for a licensee that no event has named and NetLicensing does not have | Have the source send the customer, or create the licensee; the next try succeeds |
| status `401` or `403` | API key wrong or lacking rights | Replace the key in the settings |
| `license belongs to another licensee` | Two sources or customers use the same number | Compare both in NetLicensing. Give one source a prefix, or build the number from an id that no two orders share; create an owed license by hand |
| `purchase not found` | A refund whose purchase never arrived, or one of a charge that created no license | Have the source send the purchase; if there is none, `dismiss` it |
| `refund exceeds purchase` | More was refunded than bought | Compare with the source, then `dismiss` it |
| `owner of the license is not certain` | Licenses of 3.0 that may belong to another purchase | See "Upgrading from 3.0" in `docs/operations.md` |
| `licenses belong to different licensees` | Licenses of 3.0 under one purchase number have different owners | The same |
| `link belongs to another customer` | Two customers have the same id in another system | Correct it in the source; the license is not affected |

5. If the event was applied but there is no license, look in the log for its id. `already claimed by another` means that
   another order holds the billing period: create an owed license by hand. `status` shows nothing of this. Why it
   happens is listed under "One license per billing period" in `docs/mapping-format.md`. `nothing to do` without it
   usually means that the products are ignored.
6. If another system did not hear about it, look at `gateway targets` and the deliveries in `gateway explain`. One
   that waits is tried again by itself, at least once an hour. For one that has failed, fix the cause and use
   `gateway retry <change id>/<target>`.

`gateway retry <event id>` applies a failed event again. Repeating is always safe.
To reproduce it offline, save the payload with buyer data replaced and use `check`, see `docs/mapping-format.md`.
All commands are described in `docs/operations.md`.
