Contributions are welcome as pull requests.

## Rules

- A new source is a mapping file in `src/main/resources/sources/`, sample payloads in `samples/` and tests. Java only
  if a building block is missing.
- Write the test first. The build fails below 90% line or 80% branch coverage.
- Never log request bodies, headers, secrets or buyer data.
- Update [docs/mapping-format.md](docs/mapping-format.md) and `schema/mapping.schema.json` together with the format.

## Build and test

You need JDK 25, Maven 3.9 and Docker.

```bash
mvn -B verify
local/smoke.sh
```
