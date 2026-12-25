---
name: gateway-setup
description: Use when deploying the Gateway for a vendor or connecting FastSpring (or another configured source) to their NetLicensing account.
---

# Set up a deployment

Never ask the user to paste keys or secrets into the chat, and never print them. Have them write an env file
themselves.

1. In NetLicensing, the product and its license templates must exist. Note the product number, template numbers and an
   API key that may create and update licensees and licenses.
2. Try the sandbox first: `docker compose up --build --detach --wait`, then
   `local/send-event.sh fastspring samples/fastspring/order-completed.json` (expect `200`), then
   `docker compose down`.
3. The user creates `gateway.env` as described under "Run it" in `README.md`. Map every FastSpring product path to a
   template, or list it in `FASTSPRING_IGNORED_PRODUCTS`.
4. `docker build -t netlicensing-gateway .` and `docker run --env-file gateway.env -p 8080:8080 netlicensing-gateway`,
   behind HTTPS. One instance only.
5. `GET /actuator/health` returns `UP`. The log says `Enabled sources: [fastspring]`.
6. In FastSpring create the webhook as `README.md` lists it, with expansion **on**.
7. Prove it: with `FASTSPRING_ACCEPT_TEST_EVENTS=true`, place a test order, check the log for `processed` and look at
   the licensee in NetLicensing. Then set it back to `false` and restart.
