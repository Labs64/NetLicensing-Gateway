# Operating the Gateway

How to see what the Gateway does, keep its data and upgrade it.

## Commands

A source gets a success as soon as its event is saved, so what goes wrong later shows up here: as an `ERROR` in the
log and in the commands below. Once an hour the log repeats how many problems are open, which suits an alarm. Your
[targets](target-format.md#changes) hear about some of them, as `attention.needed`.

The commands ask the running Gateway, so run them inside its container:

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
- Lists show the newest 100 entries. A value that may be an e-mail address is shown as `***`; to look it up, type the
  real one, which you find in the source system. Event content is never shown.
- A failed purchase is one whose last sync with NetLicensing failed. It is tried again by itself, at least once an hour.
- `retry` hands the work to the Gateway; look at `status` a little later. After
  [changing a setting](#changing-settings) you do not need it, as every start retries all failed events. A delivery
  that is sent again may arrive after later changes of the same license. It gets 7 more days.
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
  (`user:password@`, `user=`, `password=`) is refused, as it would show up in the log. Write an `@` elsewhere in it as
  `%40`.

The Gateway creates and upgrades its tables at the start. With the volume, the log then holds a warning that H2 is newer
than the version Flyway has been verified with. It is harmless.

**Several containers.** All of them receive events, one of them works on them. If that one stops, another takes over
within seconds; if it crashes, after 60 seconds or twice `NETLICENSING_TIMEOUT`, whichever is longer. The clocks of the
containers have to agree to within a few seconds.

**Backup.** Back up PostgreSQL as you do elsewhere. For a volume, stop the Gateway and copy `/data`:

```bash
docker stop gateway
docker run --rm -v gateway-data:/data:ro -v "$PWD:/backup" alpine tar czf /backup/gateway-data.tgz -C /data .
docker start gateway
```

To restore it, replace what is in the volume. Keep a copy of what is there now first. The second command reads the whole
archive before it deletes anything, so one that is missing or damaged leaves the volume as it was:

```bash
docker stop gateway
docker run --rm -v gateway-data:/data:ro -v "$PWD:/backup" alpine \
    tar czf /backup/gateway-data-before-restore.tgz -C /data .
docker run --rm -v gateway-data:/data -v "$PWD:/backup" alpine \
    sh -c 'tar tzf /backup/gateway-data.tgz >/dev/null && rm -rf /data/* && tar xzf /backup/gateway-data.tgz -C /data'
docker start gateway
```

The Gateway then does not know the events that came after the backup. Have the sources send them again if they can;
licenses that exist already are not created twice.

**Another NetLicensing account.** The Gateway does not move licenses. If you point a source to another account, a later
refund does not find the licenses there: the log says `outcome=missing`, and the license in the old account stays
active.

**Without a container.** `/data` usually does not exist there, so set `GATEWAY_DATA_DIR` to a directory that the Gateway
can write to.

## Buyer data

| What | Kept |
|---|---|
| Content of an applied event | `GATEWAY_EVENT_RETENTION` days after it was applied: 30 by default, at least 1 |
| Content of a failed event | Until it is applied; if you dismiss it, until that many days after it arrived |
| Content of an event that is ignored | Not stored |
| E-mail address of a customer | Until the licensee exists in NetLicensing |
| Changes for other systems | That many days after they were recorded, but not before every delivery has succeeded or was dismissed |
| Problems | Until they are solved; dismissed ones may stay |
| Properties that a mapping of your own sets with `licensee.ensure`, `licensee.setProperty` or `license.create` | For good |
| Ids and numbers: of events, customers, purchases, refunds, products, license templates and licenses, the keys of `claim`, and the customer's ids in other systems | For good, because they prevent duplicates |
| Quantities, times, and states with their reasons | For good |

What is kept for good should say nothing about a person. So do not put names, addresses or other buyer data into
properties, ids, numbers, keys or the `reason` of a `license.deactivate` in a mapping of your own. The shipped files set
no properties.

The Gateway does not encrypt the database, so keep it and its backups on encrypted disks.

## Changing settings

The Gateway reads its settings at the start, and Docker reads `--env-file` only when it creates a container. So
`docker restart` is not enough: remove the container and run it again. The volume keeps the data.

```bash
docker stop gateway
docker rm gateway
```

Then use the `docker run` command from [Run it](../README.md#run-it) again. If only a mounted file has changed, such as
a mapping, `docker restart gateway` is enough. To see which value a container has, ask for that one variable, but not
for a secret:

```bash
docker exec gateway printenv NETLICENSING_BASE_URL
```

The value of an environment variable is taken as it is: `${`, `#{` and backslashes have no special meaning, so a
password can hold any character. A blank one means the default. The same is true for the files below.

## Secrets from files

A file in `/run/secrets` that is named like an environment variable sets it, for example `NETLICENSING_API_KEY` or
`GATEWAY_TARGETS_MYCRM_SECRET`. That is where Docker puts secrets.

- An environment variable wins over a file, also a blank one.
- One newline at the end is not part of the value.
- User 10001 must be able to read the file, otherwise the Gateway does not start.
- The log names the files that are used, and those that are ignored because their names are not in capitals. It never
  shows what is in them.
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

If NetLicensing has not confirmed that a license was created and a refund follows, the license may still appear. The
Gateway then looks for it every 5 minutes for an hour after the attempt, and the purchase counts as waiting until then.

The Gateway writes to `/data` and `/tmp` only, so it runs with `--read-only --tmpfs /tmp`.

An example for Amazon ECS is in [deploy/ecs](../deploy/ecs/README.md).

## Upgrading from 3.0

3.0 kept no records, 3.1 does. License numbers stay the same.

1. **Storage.** Mount a volume on `/data` or set up PostgreSQL, see [Storage](#storage), and include it in your backups.
2. **Your own mapping files.** The Gateway refuses to start with `licensee.read`; use
   [`claim`](mapping-format.md#one-license-per-billing-period) instead. `ack` has no effect any more and can be removed.
3. **Ids of refunds.** The `example` of 3.0 used the order number as `events.id`. If your file does the same, several
   partial refunds of one order share an id, and only the first one counts. Give each refund an id of its own.
4. **Monitoring.** In 3.0 the source got an error when a product was not mapped. Now it gets a success, so watch
   `gateway status`, the hourly `ERROR` in the log, or a target that receives `attention.needed`.

The history starts empty. When a refund arrives for a purchase the Gateway does not know, it looks for the licenses in
NetLicensing once and takes them over, including what was refunded before. This has limits:

- **A subscription changed in the middle of a period.** The Gateway does not know which periods 3.0 has licensed. If
  FastSpring charges for such a change right after the upgrade without marking it as a plan change, that charge can get
  licenses it should not have.
  Compare such customers in NetLicensing.
- **`owner of the license is not certain`.** The Gateway found licenses but cannot tell whether they belong to this
  purchase, so it leaves them alone. That happens if both `A` and `A-1` exist, or if several sources use the same
  NetLicensing address and the license was not made from the template that this source has for the product. Look at the
  licenses in NetLicensing, deactivate by hand what was refunded, and `dismiss` the purchase number.
- **`licenses belong to different licensees`.** The licenses found under the number of one purchase have different
  owners, so the Gateway leaves them alone too. Do the same as above.
- **Two systems that cannot be told apart.** If two sources use the same NetLicensing address, sell the same product and
  use the same order numbers, a refund in one can deactivate a license of the other.
- **Mappings without `quantity`.** A refund of order `A` can take the license of an order `A-1` if `A` never had one.
- **Gaps in the numbering.** The Gateway looks for `A-1`, `A-2` and so on, and stops at the first number that is
  missing, as 3.0 did. Licenses after a gap stay active.
