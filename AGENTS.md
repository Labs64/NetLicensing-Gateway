# NetLicensing Gateway

Spring Boot service that maps external events to NetLicensing licensees and licenses through YAML mapping files.
Java 25, Spring Boot 4, Maven. No database.

## Layout

| Path | Content |
|---|---|
| `src/main/java/com/labs64/netlicensing/gateway/mapping/` | Mapping model, loader, CEL expressions |
| `src/main/java/com/labs64/netlicensing/gateway/web/` | Endpoint |
| `src/main/java/com/labs64/netlicensing/gateway/inbox/` | Verification, parsing, runs the steps for an event |
| `src/main/java/com/labs64/netlicensing/gateway/ledger/` | What was bought and revoked, which licenses exist |
| `src/main/java/com/labs64/netlicensing/gateway/sync/` | Makes NetLicensing match the ledger |
| `src/main/java/com/labs64/netlicensing/gateway/licensing/` | The port to NetLicensing and its adapter |
| `src/main/resources/sources/` | Shipped mappings |
| `samples/` | Payloads used by tests, the check command and the smoke test |

## Commands

```bash
mvn -B verify          # tests and coverage gate
local/smoke.sh         # build the image and send the samples against a fake NetLicensing
java -jar target/gateway.jar check src/main/resources/sources/example.yaml samples/example/purchase.txt
```

With several JDKs on macOS: `export JAVA_HOME=$(/usr/libexec/java_home -v 25)`.

## Engine invariants

- Verification happens on the raw bytes before anything is parsed. No source is unverified.
- No NetLicensing key or secret is ever taken from a request.
- The same event twice creates nothing new; an existing license is never re-activated.
- The format is described in [docs/mapping-format.md](docs/mapping-format.md); keep it, `schema/mapping.schema.json`
  and the loader in step.

## Security rules

- Never log bodies, headers, secrets, or exception messages from the NetLicensing client or CEL. Values with `@` are
  masked by `SafeLog`.
- Do not print or paste API keys, webhook secrets or buyer data into output, code, tests or issues.
- `docker-compose.yml` holds public dummy secrets and must never be pointed at a real account.

## Working method

Write a failing test first. NetLicensing facts that bite: a missing entity is HTTP 400 `NotFoundException`, not 404;
the client library does not encode numbers in URLs (the adapter does).
