Contributions are welcome as pull requests.

## Rules

- A new source is a mapping file in `src/main/resources/sources/`, sample payloads in `samples/` and tests. A new target
  is a file in `src/main/resources/targets/` and tests. Java only if a file cannot do it; see [AGENTS.md](AGENTS.md).
- Write the test first. The build fails below 90% line or 80% branch coverage.
- Never log request bodies, headers, secrets or buyer data.
- Update the description of a format and its schema together with the code:
  [docs/mapping-format.md](docs/mapping-format.md) and `schema/mapping.schema.json`, or
  [docs/target-format.md](docs/target-format.md) and `schema/target.schema.json`.

## Build and test

You need JDK 25, Maven 3.9 and Docker.

```bash
mvn -B verify
local/smoke.sh
```
