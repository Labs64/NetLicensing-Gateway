---
name: gateway-add-source
description: Use when connecting a new external system (shop, billing, CRM) to NetLicensing through the Gateway, or adding an event type to an existing mapping.
---

# Add a source

1. Get a real sample payload and the source's documentation on how it signs requests. Do not invent field names.
   Replace buyer data with made-up values before saving it under `samples/<source>/`.
2. Agree on the facts: which id becomes the licensee number, which the license number, how products map to license
   templates, what a refund and a renewal look like.
3. Copy `src/main/resources/sources/example.yaml` (form, token) or `src/main/resources/sources/fastspring.yaml` (JSON,
   HMAC, batches). The format is in `docs/mapping-format.md`.
4. Check it offline after `mvn -B package -DskipTests`:
   `java -jar target/gateway.jar check src/main/resources/sources/example.yaml samples/example/purchase.txt`
   with your file and sample. Add `--products` and `--existing` as needed.
5. Write tests like `src/test/java/com/labs64/netlicensing/gateway/sources/FastSpringMappingTest.java`: purchase,
   repeated purchase, refund, repeated refund, unmapped product. Then `mvn -B verify`.

Check before finishing:

- Numbers come from source ids, never from names or e-mail addresses.
- Every refund path has a `reason`, so a replay is harmless.
- If the source cannot sign or send a secret header, stop: the Gateway accepts no unverified source.
