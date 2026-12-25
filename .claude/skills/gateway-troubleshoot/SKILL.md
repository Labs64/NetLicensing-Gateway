---
name: gateway-troubleshoot
description: Use when a buyer is missing a license, a license was not deactivated, or a source reports failing webhook deliveries to the Gateway.
---

# Trace a failed or missing license

Never paste payloads, keys or buyer data into the chat or into issues.

1. Find the event in the logs (`docker logs <container>`, or `docker compose logs gateway` in the sandbox) by event id
   or license number. Lines carry source, event, operation, number and outcome.
2. Match the message:

| Log or response | Cause | Fix |
|---|---|---|
| `404` | Source not enabled | Set its secret, product number and API key; restart |
| `verification failed` (`401`) | Secret differs, or a proxy changed the body | Set the same secret on both sides |
| `unreadable body` (`400`) | Payload does not fit `events` | Compare with the sample under `samples/` |
| `unmapped product X` | Product not in the map | Add it, or list it as ignored |
| `alias already belongs to another licensee` | Same e-mail on two accounts | Decide in NetLicensing which licensee keeps the alias |
| `expression failed at file:line` | Field missing, often webhook expansion off | Turn expansion on, or guard with `has()` |
| `processed: nothing to do` | Billing period already licensed (proration, or a renewal arriving late), or product ignored | Compare with the order in the source; create any owed license in NetLicensing by hand |
| `Timeout` | NetLicensing did not answer in time | Check its availability; the retry follows |
| `nothing to deactivate` | Refund arrived before the purchase was processed | Fix the purchase event first; the retry follows |
| `status 401` or `403` | API key wrong or lacking rights | Replace the key |

3. Get the event processed again. Repeating is safe. FastSpring retries for 7 days; older events are listed by its API
   under `/events/unprocessed` (see FastSpring's webhook documentation).
4. To reproduce offline, save the payload with buyer data replaced and run the `check` command from
   `docs/mapping-format.md`.
