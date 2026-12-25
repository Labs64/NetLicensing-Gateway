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
   ARN. Use letters and digits only for the database password: in an environment variable, `${` and the like would be
   taken for a placeholder.
3. **Roles.** See below.
4. **Log group.** Create `/ecs/gateway-<VENDOR>`. The Gateway reports problems as `ERROR` lines, once per hour while any
   are open, which suits an alarm on a metric filter.
5. **Network.** The tasks accept port 8080 from the load balancer only, and reach PostgreSQL, NetLicensing, your targets
   and the AWS services by HTTPS.
6. **Service.** The target group checks `/actuator/health`. Two tasks are fine: both receive events, one of them works.

```bash
aws ecs register-task-definition --cli-input-json file://deploy/ecs/task-definition.json
aws ecs create-service --cluster <CLUSTER> --service-name gateway-<VENDOR> --task-definition gateway-<VENDOR> \
    --desired-count 1 --launch-type FARGATE --enable-execute-command --health-check-grace-period-seconds 60 \
    --network-configuration "awsvpcConfiguration={subnets=[<SUBNET_ID>],securityGroups=[<SECURITY_GROUP_ID>]}" \
    --load-balancers "targetGroupArn=<TARGET_GROUP_ARN>,containerName=gateway,containerPort=8080"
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

- `readonlyRootFilesystem` is `false` because ECS Exec does not work with a read-only file system. If you can do without
  the commands, set it to `true` and leave out `--enable-execute-command`. The Gateway then still needs a `/tmp` that
  user 10001 can write to. Fargate has no `tmpfs`, and a volume there belongs to root unless the image declares it, so
  build an image of your own with `VOLUME /tmp`.
- `stopTimeout` is 90 seconds because a stop waits for the running call to NetLicensing, at most 60 seconds or twice
  `NETLICENSING_TIMEOUT`. Fargate allows up to 120. What is cut off is done again by the next task, nothing is lost.
- `initProcessEnabled` cleans up after ECS Exec.
- There is no volume, as everything is in PostgreSQL.
