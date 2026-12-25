---
name: gateway-setup
description: Use when deploying the Gateway for a vendor or connecting FastSpring, another source or a webhook target to it.
---

# Set up a deployment

Never ask the user to paste keys or secrets into the chat, and never print them. Have them write an env file
themselves.

1. In NetLicensing, the product and its license templates must exist. Note the product number, template numbers and an
   API key that may create and update licensees and licenses.
2. Try the sandbox first, as described under "Try it locally" in `README.md`.
3. Choose the storage: a volume on `/data` for one container, PostgreSQL for several. Either has to be on an encrypted
   disk and in the vendor's backups. See "Storage" in `docs/operations.md`; for Amazon ECS, `deploy/ecs/README.md`.
4. The user creates `gateway.env` as described under "Run it" in `README.md`. Every product of the source is mapped to a
   template or ignored.
5. If other systems should hear about license changes, the user adds `WEBHOOK_URL` and `WEBHOOK_SECRET`. For n8n, Make
   and Zapier, see `docs/target-format.md`: they need a small target file.
6. Start it with the command under "Run it", behind HTTPS.
7. `GET /actuator/health` returns `UP`. The log says `Enabled sources: [...]` and `Enabled targets: [...]` with the
   right names, and does not warn that `/data` is not a mounted volume.
8. In FastSpring create the webhook as `README.md` lists it, with expansion **on**.
9. Prove it: with `FASTSPRING_ACCEPT_TEST_EVENTS=true`, place a test order. `gateway status` counts one purchase as done
   and `gateway events` shows the event as applied. Look at the licensee in NetLicensing and, with a target, at
   `gateway targets`.
   Then the user sets it back to `false` and replaces the container as described under "Changing settings" in
   `docs/operations.md`; `docker restart` would keep the old value, and test orders would go on creating licenses. Check
   it: `docker exec <container> printenv FASTSPRING_ACCEPT_TEST_EVENTS` prints `false`, and `gateway events` shows
   another test order as `ignored`.
10. Agree on who looks at `gateway status`, or set an alarm on `ERROR` in the log: the source no longer reports problems.

To upgrade from 3.0, follow "Upgrading from 3.0" in `docs/operations.md` first.
