---
name: gateway-add-source
description: Use when connecting a new external system (shop, billing, CRM, automation tool) to NetLicensing through the Gateway, in either direction, or when changing an existing mapping or target file.
---

# Add a source or a target

First decide what is needed:

| The system | Needs |
|---|---|
| sends events | A source file |
| should hear about license changes | A target file |
| can send any JSON you like, or goes through n8n, Make or Zapier | Often nothing new: the shipped `shop`, `billing` and `webhook`, see `docs/target-format.md` |
| needs OAuth, or several calls for one event or change | A Java `EventSource` or `ChangeTarget`, see "Adding a system" in `AGENTS.md` |

No case changes core code. If yours seems to, stop and ask.

## Source file

1. Get a real sample payload and the source's documentation on how it signs requests. Do not invent field names.
   Replace buyer data with made-up values before saving it under `samples/<source>/`.
2. Agree on the facts: which id becomes the licensee number, which the license number, how products map to license
   templates, what a refund and a renewal look like, and which id tells one refund from another.
3. Copy the closest file in `src/main/resources/sources/`: `example.yaml` (form, token), `shop.yaml` or `billing.yaml`
   (JSON, Standard Webhooks), `shopify.yaml` or `woocommerce.yaml` (JSON, HMAC), `fastspring.yaml` (JSON, HMAC, batches). The format is in `docs/mapping-format.md`.
4. Check it offline after `mvn -B package -DskipTests`:
   `java -jar target/gateway.jar check src/main/resources/sources/example.yaml samples/example/purchase.txt`
   with your file and sample. Add `--products` and `--existing` as needed.
5. Write tests like `src/test/java/com/labs64/netlicensing/gateway/sources/FastSpringMappingTest.java`: purchase,
   repeated purchase, refund, repeated refund, refund before its purchase, two partial refunds, unmapped product. Then
   `mvn -B verify`.

Check before finishing:

- `events.id` differs between two refunds of one order.
- Numbers come from source ids, never from names or e-mail addresses, and cannot be the same as those of another source.
- Every refund path has a `reason`, so a repeat is harmless.
- If the source cannot sign or send a secret header, stop: the Gateway accepts no unverified source.

## Target file

1. Find out how the system signs in callers: Standard Webhooks, or a secret in a header. Anything else needs Java.
2. If the system has to know which of its records to update, a source has to record that id with `licensee.link`.
3. Write the file as in `docs/target-format.md`. It never holds an address or a secret; those are settings.
4. Print the messages with the same check: add `--target` and your file to a source and sample that create a license,
   and to one that takes it back.
5. Test it like `src/test/java/com/labs64/netlicensing/gateway/out/YamlTargetTest.java`.
