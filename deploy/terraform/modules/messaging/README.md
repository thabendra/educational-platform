# modules/messaging (PLT-12)

SPARTA's SNS topics and SQS queues, created from `topology.json`. That file is generated:

```sh
python deploy/ci/gen-messaging.py      # contracts/asyncapi/events.yaml -> topology.json
```

Never edit `topology.json` or add a topic or queue in Terraform: change `events.yaml` (add-only, CON-01), run the
generator, and commit both. CI fails when they don't agree.

| Per        | Resources                                                                                           |
|------------|-----------------------------------------------------------------------------------------------------|
| topic      | `aws_sns_topic` (standard, data KMS key)                                                             |
| queue      | `aws_sqs_queue.dlq` (`<queue>-dlq`), `aws_sqs_queue.queue` (redrive after `max_receive`), the DLQ's redrive-allow policy (its own queue only) |
| consumer queue | `aws_sns_topic_subscription` (raw delivery, filter on the `type` message attribute)              |

ARNs are built from `region`, `account_id` and the name, the same rule as the services, so an offline plan shows
them. The module test (`messaging.tftest.hcl`) runs with a mock provider: `terraform init && terraform test`.

## Permissions (`permissions.tf`)

Least privilege, one direction each, all from `topology.json`:

| Where                 | Who may                                                                                    |
|-----------------------|--------------------------------------------------------------------------------------------|
| topic policy          | `sns:Publish`: only the sender's role `sparta-<sender>`                                     |
| consumer queue policy | `sqs:SendMessage`: only `sns.amazonaws.com` for its own topic (`aws:SourceArn`)              |
| work queue policy     | `sqs:SendMessage`: only the sender's role (Video → `sparta-jobs`, Worker → `sparta-results`) |
| output `iam_statements` | per role, for the iam module's `messaging_statements`: publish on its topic, send on its work queue, receive on its queues, the data key (GenerateDataKey for senders, Decrypt); KEDA: `GetQueueAttributes` on `sparta-jobs` |
| output `key_grants`   | for the kms module's `data_key_service_grants`: SNS and SQS may use the data key for these topics and queues only |

Role ARNs are built (`arn:aws:iam::<account>:role/sparta-<role>`), so this module never reads the iam module and
the two can't form a cycle. Resource policies name the account as principal and the role in an `aws:PrincipalArn`
condition, because SNS and SQS refuse a policy whose principal doesn't exist yet. LocalStack enforces none of it;
`deploy/ci/plan-summary.py` checks it in the AWS plan (AC-5, AC-6, AC-7).

## Retiring a queue

Queues and DLQs have `prevent_destroy`: a plan that would delete one fails, because a deleted queue loses every
message in it. To retire a queue on purpose:

1. Stop its listener and wait until the queue and its DLQ are empty (`ApproximateNumberOfMessages` 0).
2. Remove it from `events.yaml`, list it in `x-retired-queues` with `retiredOn`, run the generator.
3. Take the two queues out of the state (`terraform state rm 'module.messaging.aws_sqs_queue.queue["<name>"]'` and
   the same for `aws_sqs_queue.dlq`), apply (it removes the subscription and the redrive-allow policy), then delete
   the two queues with the AWS CLI.
