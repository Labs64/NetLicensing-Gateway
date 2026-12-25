# Operating the Gateway

A source system gets a success as soon as its event is saved, so what goes wrong later shows up here: as an `ERROR` in
the log, as an `attention.needed` change for your [targets](target-format.md), and in the commands below.

They ask the running Gateway, so run them inside its container:

```bash
docker exec <container> java -jar gateway.jar ops status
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

The commands use the Unix socket `/tmp/gateway.sock`, which only the user of the Gateway can open. Set
`GATEWAY_OPS_SOCKET` in the container to move it. If it cannot be created, for example because `/tmp` is read-only, the
Gateway logs a warning and runs without the commands.
