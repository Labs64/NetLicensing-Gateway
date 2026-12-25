# The Gateway on Amazon ECS

An example for running one Gateway per vendor on Fargate. **It was not deployed:** `task-definition.json` was only
checked for valid JSON and against the AWS documentation, so try it with a test account first. Replace everything in
`<...>`.

| Per vendor | Shared |
|---|---|
| Service, task definition, target group, log group | Cluster, load balancer with HTTPS |
| Database and login | PostgreSQL server |
| Secret in Secrets Manager, two IAM roles | |

## Set up

1. **Database.** Create a database and a login that owns it and can open no other. The Gateway creates its tables at the
   start. `sslmode=require` encrypts the connection but does not check who answers; for `verify-full`, add the
   certificate of the authority to an image of your own and name it with `sslrootcert`.
2. **Secret.** Create one secret with a JSON object that holds the three keys of the example. `<SECRET_ARN>` is its full
   ARN.
3. **Roles.** See below.
4. **Log group.** Create `/ecs/gateway-<VENDOR>`. The Gateway reports problems as `ERROR` lines, once per hour while any
   are open, which suits an alarm on a metric filter.
5. **Network.** The tasks accept port 8080 from the load balancer only. They reach PostgreSQL, and by HTTPS
   NetLicensing, your targets, the AWS services and `ghcr.io`, where the image comes from. In a private subnet that
   takes a NAT gateway. In a public one, add `assignPublicIp=ENABLED` to the network configuration below; without it
   the image cannot be pulled.
6. **Service.** The target group has the target type `ip` and checks `/actuator/health`. Two tasks are fine: both
   receive events, one of them works.

```bash
aws ecs register-task-definition --cli-input-json file://deploy/ecs/task-definition.json
aws ecs create-service --cluster <CLUSTER> --service-name gateway-<VENDOR> --task-definition gateway-<VENDOR> \
    --desired-count 1 --launch-type FARGATE --enable-execute-command --health-check-grace-period-seconds 60 \
    --network-configuration "awsvpcConfiguration={subnets=[<SUBNET_ID>],securityGroups=[<SECURITY_GROUP_ID>]}" \
    --load-balancers "targetGroupArn=<TARGET_GROUP_ARN>,containerName=gateway,containerPort=8080"
```

## Changing settings and secrets

The Gateway reads both at the start, and a running task keeps what it was started with: it
[does not receive a changed secret](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/secrets-envvar-secrets-manager.html).

- After changing a value in Secrets Manager, start new tasks:

  ```bash
  aws ecs update-service --cluster <CLUSTER> --service gateway-<VENDOR> --force-new-deployment
  ```

- After changing a variable or anything else in `task-definition.json`, register it again and point the service to the
  new revision. Without a revision number, that is the latest one:

  ```bash
  aws ecs register-task-definition --cli-input-json file://deploy/ecs/task-definition.json
  aws ecs update-service --cluster <CLUSTER> --service gateway-<VENDOR> --task-definition gateway-<VENDOR>
  ```

## Rights

| Who | Needs | On |
|---|---|---|
| Execution role | `secretsmanager:GetSecretValue`, and `kms:Decrypt` if the secret has a key of your own | the secret of this vendor |
| Execution role | `logs:CreateLogStream`, `logs:PutLogEvents` | the log group of this vendor |
| Task role | `ssmmessages:CreateControlChannel`, `ssmmessages:CreateDataChannel`, `ssmmessages:OpenControlChannel`, `ssmmessages:OpenDataChannel`, for the commands below | `*`, as they know no resources |
| Operators | `ecs:ExecuteCommand`, `ecs:DescribeTasks` | the cluster and its tasks |

The Gateway itself calls no AWS service. Whoever may run commands in the container can read its secrets, so give
`ecs:ExecuteCommand` to few people.

## Commands

```bash
aws ecs execute-command --cluster <CLUSTER> --task <TASK_ID> --container gateway --interactive \
    --command "/usr/local/bin/gateway status"
```

The commands are described in [docs/operations.md](../../docs/operations.md). With two tasks, ask any of them.

## Why it is set like this

- `readonlyRootFilesystem` is `false` because
  [ECS Exec needs a writable one](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/ecs-exec.html), and the
  commands go through ECS Exec. If you can do without them, set it to `true`, leave out `--enable-execute-command` and
  give the Gateway a `/tmp` in memory, which
  [Fargate offers since January 2026](https://aws.amazon.com/about-aws/whats-new/2026/01/amazon-ecs-tmpfs-mounts-aws-fargate-managed-instances):

  ```json
  "linuxParameters": { "initProcessEnabled": true, "tmpfs": [{ "containerPath": "/tmp", "size": 64 }] }
  ```

- `stopTimeout` is 90 seconds to let [a stop](../../docs/operations.md#stopping-and-read-only-containers) finish.
  Fargate allows up to 120.
- `initProcessEnabled` cleans up after ECS Exec.
- There is no volume, as everything is in PostgreSQL.
