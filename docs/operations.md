# Operating the Gateway

A source system gets a success as soon as its event is saved, so what goes wrong later shows up here: as an `ERROR` in
the log, as an `attention.needed` change for your [targets](target-format.md), and in the commands below.

They ask the running Gateway, so run them inside its container:

```bash
docker exec <container> gateway status
```

| Command | Shows or does |
|---|---|
| `status` | How many events, purchases and deliveries wait, have failed or are done; the oldest that waits; every open problem |
| `events [--failed]` | The latest events with time, state, source, id, type and reason |
| `explain <number>` | Why a license exists or does not. Takes a purchase number (`ord-1-pro`) or a license number (`ord-1-pro-2`) |
| `targets` | Waiting and failed deliveries of each target, and the last success still on record |
| `retry <id>` | Applies a failed event again, or sends a failed delivery again |
| `retry --failed` | The same for everything that has failed |
| `dismiss <id>` | Stops reporting a problem |

| Exit code | Meaning |
|---|---|
| 0 | Done; for `status`: nothing needs attention |
| 1 | Nothing found or done, wrong use, or the command failed |
| 2 | The Gateway is not running here, or gave no complete answer within 30 seconds |
| 3 | `status` only: something needs attention |

- An `<id>` is an event id, or `<change id>/<target>` for a delivery. An event id stands for all events that have it. If
  sources share an id or number, `<source>/<id>` names one of them.
- Lists show the newest 100 entries. A value that may be an e-mail address is shown as `***`; type the real one to look
  it up. Event content is never shown.
- A failed purchase is one whose last sync with NetLicensing failed. It is tried again by itself, at least once an hour.
- `retry` hands the work to the Gateway; look at `status` a little later. A changed setting needs a restart instead,
  which also retries all failed events. A delivery that is sent again may arrive after later changes of the same
  license. It gets 7 more days.
- `dismiss` takes a failed event, one whose source is gone or that the database keeps refusing, a failed delivery, or
  the reference of any other problem in `status`, such as a refund with `purchase not found`. It changes no license, nor
  what the Gateway knows about purchases and refunds. A dismissed event is never applied.
- Another kind of problem is reported again if it is solved and comes back, or if its reason changes. What the Gateway
  keeps trying or checking by itself, a sync that fails again and again or a refund that waits for its purchase, stays
  quiet while the reason is the same. Anything else is also reported again when another event causes it, such as one
  more refund that exceeds the purchase.

The commands use the Unix socket `/tmp/gateway.sock`, which only the user of the Gateway and root can open. Set the
environment variable `GATEWAY_OPS_SOCKET` of the container to move it. If it cannot be created, for example because
`/tmp` is read-only, the Gateway logs a warning and runs without the commands.

`gateway check` tries a mapping file on a sample. It needs no running Gateway, only the image:

```bash
docker run --rm -v "$PWD:/work" --entrypoint gateway <image> check /work/myshop.yaml /work/sample.json
```

## Storage

What was bought and which licenses exist is kept in one of two places:

- **A volume on `/data`**, for one container. A second one on the same volume stops with a message. A directory of the
  host works too if user 10001 can write to it. Without a volume the Gateway starts with a warning, and its history is
  gone with the container.
- **PostgreSQL**, for any number of containers: `GATEWAY_DATABASE_URL` (`jdbc:postgresql://host/database`),
  `GATEWAY_DATABASE_USER` and `GATEWAY_DATABASE_PASSWORD`. `/data` is not used then. A URL that holds a login
  (`user:password@`, `user=`, `password=`) is refused, as it would show up in the log; write an `@` that belongs to
  something else as `%40`.

The content of events is deleted `GATEWAY_EVENT_RETENTION` days after they were applied: 30 by default, at least 1.

## Values of settings

The value of an environment variable is taken as it is: `${`, `#{` and backslashes have no special meaning, so a
password can hold any character. A blank one means the default. The same is true for the files below.

## Secrets from files

A file in `/run/secrets` that is named like an environment variable sets it, for example `NETLICENSING_API_KEY` or
`GATEWAY_TARGETS_MYCRM_SECRET`. That is where Docker puts secrets.

- An environment variable wins over a file, also a blank one.
- One newline at the end is not part of the value.
- User 10001 must be able to read the file, otherwise the Gateway does not start.
- The log names the files that are used, never what is in them.
- `GATEWAY_OPS_SOCKET` has to be a variable, as the commands do not look for files.

In Kubernetes, mount a secret whose keys are named like the variables. The token of the service account has to be off:
Kubernetes would mount it inside the same directory, which is read-only, and the container would not be created. The
Gateway does not need it.

```yaml
spec:
  automountServiceAccountToken: false
  containers:
    - name: gateway
      image: <image>
      volumeMounts:
        - { name: secrets, mountPath: /run/secrets, readOnly: true }
  volumes:
    - name: secrets
      secret: { secretName: <secret> }
```

## Stopping and read-only containers

A stop waits for the running call to NetLicensing, at most 60 seconds or twice `NETLICENSING_TIMEOUT`, whichever is
longer. Docker gives a container only 10 seconds by default. A shorter time loses nothing, because work that is cut off
is safely done again after the next start. To let it finish, start the container with `--stop-timeout 90`.

The Gateway writes to `/data` and `/tmp` only, so it runs with `--read-only --tmpfs /tmp`.

An example for Amazon ECS is in [deploy/ecs](../deploy/ecs/README.md).
