# NetLicensing Gateway

Spring Boot service between shops, billing and other systems and NetLicensing. IN: it saves their events, records what
each customer is owed and makes NetLicensing match. OUT: it tells other systems which licenses changed.
Java 25, Spring Boot 4, Maven, plain SQL on H2 (built in) or PostgreSQL.

## Layout

The modules are the packages below `src/main/java/com/labs64/netlicensing/gateway/`. `ModulesTest` fails the build if
one uses another that is not listed here. All may use `support`.

| Module | Does | May use |
|---|---|---|
| `web` | The endpoint | `inbox` |
| `inbox` | Verifies, parses, saves and applies events | `ledger`, `mapping`, `config` |
| `ledger` | What was bought and revoked, which licenses exist, changes, open problems | |
| `mapping` | YAML files and CEL expressions | |
| `config` | Settings, secret files, storage, accounts | `mapping`, `licensing` |
| `sync` | Makes NetLicensing match the ledger | `ledger`, `licensing`, `config` |
| `licensing` | The port to NetLicensing and its adapter | |
| `out` | Delivers changes to targets | `ledger`, `mapping`, `config` |
| `worker` | Decides when each part runs, holds the lease, cleans up | `inbox`, `sync`, `out`, `ledger` |
| `ops`, `check` | Operator commands, offline check | all but `web` and each other |

| Path | Content |
|---|---|
| `src/main/resources/sources/`, `src/main/resources/targets/` | Shipped mapping and target files |
| `src/main/resources/db/migration/` | The schema, as Flyway migrations |
| `schema/` | JSON Schemas of both kinds of files |
| `samples/` | Payloads used by tests, the check command and the smoke test |
| `docs/`, `deploy/ecs/` | Guides for vendors, an example for Amazon ECS |

## Adding a system

A new system never changes core code, and no class in `src/main/java` names one. There are two connection points:

- `EventSource` (in `inbox`) turns a request into events and records them in the ledger.
- `ChangeTarget` (in `out`) delivers one change.

A YAML file is enough for most systems: a source file (IN), a target file (OUT) or both. Write a Spring bean that
implements the interface only if a file cannot do it, for example for OAuth or several calls. `ExtensionTest` shows
both.

## Commands

```bash
mvn -B verify          # tests and coverage gate
local/smoke.sh         # build the image and send the samples against a fake NetLicensing
java -jar target/gateway.jar check src/main/resources/sources/example.yaml samples/example/purchase.txt
docker exec <container> gateway status   # the other commands are in docs/operations.md
```

With several JDKs on macOS: `export JAVA_HOME=$(/usr/libexec/java_home -v 25)`.

## Engine invariants

- Verification happens on the raw bytes before anything is parsed. No source is unverified.
- No NetLicensing key or secret is ever taken from a request.
- An event is saved before it is confirmed. Applying it writes to the ledger only, in one transaction; only `sync` calls
  NetLicensing.
- An event is identified by source, id and type. The same event twice creates nothing new and sends nothing.
- The order in which events arrive does not change what is owed. Exceptions: the first to `claim` a period keeps it,
  and the first customer to buy under a purchase number keeps that.
- A license is created at most once; an existing license is never re-activated. License numbers never change their form.
- A sync is retried without end, a delivery for 7 days. Every step can be cut off and done again.
- Only the holder of the lease works, but any container may receive events.
- SQL has to run unchanged on H2 and PostgreSQL; storage tests run on both. Released migrations are never edited.
- The formats are described in [docs/mapping-format.md](docs/mapping-format.md) and
  [docs/target-format.md](docs/target-format.md); keep them, `schema/mapping.schema.json`, `schema/target.schema.json`
  and the loaders in step.

## Security rules

- Never log bodies, headers, secrets, or exception messages from the NetLicensing client or CEL. Values with `@` are
  masked by `SafeLog`.
- A change never holds an e-mail address, event content or a secret. Commands never show event content.
- The address and secret of a target come from settings only, never from a file, an event or a request.
- Do not print or paste API keys, webhook secrets or buyer data into output, code, tests or issues.
- `docker-compose.yml` holds public dummy secrets and must never be pointed at a real account.

## Working method

Write a failing test first. NetLicensing facts that bite: a missing entity is HTTP 400 `NotFoundException`, not 404;
the client library does not encode numbers in URLs (the adapter does).
