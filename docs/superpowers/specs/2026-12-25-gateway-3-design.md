# NetLicensing Gateway 3.0: declarative source mappings

Status: approved, with FastSpring quantity honoured. Date: 2026-12-25.

## Intent

Rebuild the Gateway as a Spring Boot service, shipped as a Docker image, that maps events from any external source onto the NetLicensing entity model using declarative mapping files. FastSpring is the first source, not the product. There are no active customers, so backward compatibility is not required.

Today `master` does not compile (Spring 6/7 on a Java 11, `javax.*` code base), there are no tests, and the FastSpring integration leaks API keys and buyer data.

## Goals

1. Adding a source that fits the built-in building blocks needs a mapping file, a sample payload and a test, with no Java.
2. Spring Boot application, delivered as a Docker image.
3. Runs and can be tested locally with one `docker compose up`, without real accounts.
4. Test coverage enforced by the build.
5. FastSpring on webhooks: purchase, renewal, refund, chargeback.
6. The reported log leak is gone and cannot be exploited.
7. No open findings in GitHub code scanning or Dependabot.
8. AI resources that let an assistant add a source, set up and troubleshoot the Gateway without guessing.

## Non-goals

- MyCommerce (removed).
- Serving several vendors from one deployment.
- Returning license keys to the buyer at checkout.
- Polling, queues or file import as inputs.
- Creating products, product modules or license templates; they must exist.
- A database, a UI or a log viewer.
- Migrating data or keeping old URLs.

## Approaches

FastSpring protocol:

| | Trade-off |
|---|---|
| **Signed webhooks only (chosen)** | No key at checkout, one vendor per deployment; removes what leaked instead of guarding it |
| Hardened remote server request | API keys keep arriving in requests; needs a database and access control; first purchases only |
| Both | Most code and attack surface |

Extensibility:

| | Trade-off |
|---|---|
| **Mapping files and a generic engine (chosen)** | New sources without code; a mapping format to design and document |
| Java connector per source | Simpler and type-checked, but every source needs code and a release |
| Apache Camel routes | Many ready-made inputs; heavy, and the mapping and verification are still ours |

## Design

### Stack

Java 25, Spring Boot 4.2.x, Maven, executable jar, `netlicensing-client` 2.10.3 or later, CEL for expressions. Version `3.0.0-SNAPSHOT`.

### Endpoints

- `POST /webhooks/{source}`: the only business endpoint. Unknown or disabled source: `404`.
- `GET /actuator/health`: the only actuator endpoint exposed. It does not call NetLicensing.

### Sources and configuration

Mappings ship in the jar (`fastspring`, `example`) and can be added or overridden from a mounted directory. All are validated at startup, including every expression; an invalid one stops startup with file and line.

A source is enabled by configuration: its verification secret, NetLicensing product number, product map (external product id to license template number) and ignored product ids. The NetLicensing API key and base URL (default `https://go.netlicensing.io/core/v2/rest`) are global and can be overridden per source. Secrets come from environment variables.

### Mapping format (illustrative)

```yaml
source: fastspring
verify: { type: hmac-sha256, header: X-FS-Signature, encoding: base64 }
input: json                       # or form
events:
  each: body.events               # omit when the body is one event
  id: event.id
  type: event.type
  skip: "!event.live && !config.acceptTestEvents"
ack: processed-ids
on:
  order.completed:
    - licensee.ensure: { number: event.data.account.id, alias: event.data.account.contact.email }
    - forEach: event.data.items
      license.create:
        number: event.data.id + "-" + item.product
        quantity: item.quantity    # units numbered <number>-1 .. <number>-N
        template: config.products[item.product]
```

The exact keys may change during implementation; the capabilities below may not.

| Building block | Options |
|---|---|
| Verification (mandatory) | HMAC-SHA256 of the raw body (header, base64 or hex); shared token in a header |
| Input | JSON, form-encoded |
| Operations | `licensee.ensure`, `licensee.setProperty`, `license.create`, `license.deactivate` |
| Flow | `when`, `forEach` (over event data or configured products), reading a licensee's properties for use in later conditions |
| Missing license on deactivate | fail, skip, or fail only if none of the set exists |
| Acknowledgement | `all-or-nothing` (`200` or `500`); `processed-ids` (`200`, `202` with processed ids one per line, or `500`) |

Expressions can read the event, the source's non-secret configuration and values read earlier in the same rule. They cannot reach secrets, the network or the file system.

### Engine rules (apply to every source)

- Reject bodies over 1 MB. Verify in constant time before parsing; failure is `401`.
- Process events independently. Unknown event types are acknowledged and ignored.
- Numbers come from the source's own ids, so repeats and replays create nothing new. An existing license counts as done and is never re-activated.
- A product id that is neither mapped nor ignored fails the event.
- `license.create` with `quantity` makes that many units; more than 1000 fails the event.
- Deactivating part of a quantity tags each deactivated license with the return id, so a repeated or replayed return does not deactivate further units.
- Time-volume templates get `startDate=now`.
- The engine stores nothing; retries are the source's job.
- Deactivations of one order are serialized inside the process, so run a single instance.

### FastSpring mapping

Webhook expansion must be on. Subscription add-ons (`parentSubscription`) are licensed and renewed with their subscription; add-ons of a trial get nothing until charged.

| Event | Action |
|---|---|
| `order.completed` | Ensure licensee (number = account id, alias = buyer e-mail), `quantity` licenses per mapped item on that licensee, numbered `<order id>-<product path>-<n>`. Trial subscription: no license. Paid subscription: record `sequence` in `fsSeq_<subscription id>` |
| `subscription.charge.completed` | If successful and `sequence` is higher than recorded, create as many licenses as the subscription quantity and record it |
| `return.created` | Deactivate the returned quantity of `<original.id>-<product>-<n>`, highest `n` first |
| `chargeback.created` | Deactivate every unit of `<order>-<product>` for all mapped products |

### Example source

A small token-verified, form-encoded purchase notification. It shows that the engine is not shaped around FastSpring and serves as the template for new sources.

### Offline mapping check

A command that takes a mapping and a sample payload and prints the operations it would run, without calling NetLicensing.

### Security

- No NetLicensing key or secret is accepted from a request.
- Logs hold source, event id and type, operation, entity numbers and outcome. Never bodies, headers or secrets, including through exception messages. Values containing `@` are masked.
- Mapping files are trusted operator configuration: they decide what the operator's API key creates and deactivates.
- Container runs as a non-root user; only the HTTP port is exposed.
- Regression tests assert that secrets and buyer data appear in neither logs nor responses, and that the old `/fastspring/log/*` path returns `404`.

### Local run and test

`docker compose up` starts the gateway and a fake NetLicensing API (WireMock). A script signs sample events and posts them. Pointing at a real NetLicensing account is documented.

### Tests

JUnit 5 with WireMock: engine building blocks, both shipped mappings with sample payloads, duplicates, partial failure, invalid mappings, leak regressions. JaCoCo fails the build below 90% line and 80% branch coverage. CI also builds the image and runs the compose flow once.

### AI resources

| File | For | Content |
|---|---|---|
| `AGENTS.md` | Any coding assistant | Layout, build, test and run commands, engine rules, security rules |
| `CLAUDE.md` | Claude Code | Imports `AGENTS.md`, so there is one source of truth |
| `.claude/skills/gateway-add-source` | Integrator | Write a mapping from a sample payload, check it offline, add tests |
| `.claude/skills/gateway-setup` | Vendor | Configure a source and NetLicensing, then prove it with a test event |
| `.claude/skills/gateway-troubleshoot` | Operator | Trace a failed or missing license and get the event processed again |

A JSON Schema for mapping files gives editors and assistants validation. README links these and the NetLicensing MCP server. No resource holds secrets, each tells the assistant not to print keys or buyer data, and every command in them is run once during verification. No Gateway MCP server and no `llms.txt`.

### Delivery

- Multi-stage Dockerfile, `linux/amd64` and `linux/arm64`.
- CI builds and tests every pull request and publishes the image on version tags.
- Work happens on a branch and arrives as a pull request.

### Security findings

As of 2026-12-25: 2 code scanning alerts (polynomial regex in `FastSpringController`, missing workflow permissions) and 25 Dependabot alerts (Bouncy Castle, Santuario, Spring Data, commons-lang3, Jersey).

- Both code scanning causes go away: the old controller is removed, and workflows declare minimal `permissions`.
- Dependencies behind the alerts are removed or upgraded. Check the resolved tree, including what `netlicensing-client` brings in, before merging.
- Alerts close only after the merge to `master` and a rescan, so verify both pages then.
- An alert with no fixed version is raised with the owner, not silently dismissed.
- Fix `dependabot.yml` (empty `package-ecosystem`) to cover Maven, Docker and GitHub Actions.

### Removed

MyCommerce, the old FastSpring code and log endpoint, H2 and JPA, Jersey server, Spring XML configuration, WAR/Tomcat packaging, `dockerfiles/`, the ngrok service, and the Labs64 code-analysis plugins. README, CONTRIBUTING and the issue template are rewritten to match.

## Decisions

1. FastSpring quantity is honoured: N units give N licenses on the buyer's licensee (the old `quantityToLicensee=false` behaviour, not one licensee per unit).
2. An unmapped, unignored product fails the event, so a paid order does not vanish silently.
3. A refund arriving before its licenses exist fails and is retried; same for a chargeback that finds no license.
4. A money-only partial refund of a single unit deactivates that unit.
5. An e-mail already used as another licensee's alias fails the event.
6. Images go to GitHub Container Registry.
7. Inputs are webhooks and HTTP posts only; the engine writes licensees and licenses only.

## Left to the builder, verify before relying on it

- Real FastSpring payload shapes, in particular that `data` holds the object on each event's reference page.
- Where the quantity sits in the renewal and return payloads, and how long FastSpring waits for a response.
- NetLicensing limits on licensee and license numbers, and alias behaviour.
- The lowest API key role that can create licensees and licenses.
- That the CEL Java library supports the needed expressions on Java 25.

## Outside the code (owner actions)

- Take down or replace the hosted 2.8.5 instance at `gateway.netlicensing.io`.
- Rotate every API key that was used with the FastSpring or MyCommerce connectors.
