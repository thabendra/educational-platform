package com.sparta.platform.outbox;

/**
 * Where an outbox row goes, as stored in outbox.destination (PLT-04 §4 destination_resolution):
 * {@code topic:<name>} (an SNS topic: the Envelope, for many listening services), {@code queue:<name>}
 * (an SQS queue: the job itself, for one worker) or {@code email:<template>} (SES, sub-problem 5).
 * The ARN or URL is built from the region and the AWS account id; the relay never creates topics or queues.
 */
record Destination(Kind kind, String name) {

    enum Kind { TOPIC, QUEUE, EMAIL }

    /** Reads a stored destination; it already passed the writer's check and the table's CHECK. */
    static Destination parse(String stored) {
        int colon = stored == null ? -1 : stored.indexOf(':');
        if (colon < 1 || colon == stored.length() - 1) {
            throw new IllegalArgumentException("not an outbox destination: " + stored);
        }
        String name = stored.substring(colon + 1);
        return switch (stored.substring(0, colon)) {
            case "topic" -> new Destination(Kind.TOPIC, name);
            case "queue" -> new Destination(Kind.QUEUE, name);
            case "email" -> new Destination(Kind.EMAIL, name);
            default -> throw new IllegalArgumentException("not an outbox destination: " + stored);
        };
    }

    /** {@code arn:aws:sns:eu-west-1:000000000000:sparta-video-events} */
    String topicArn(String region, String accountId) {
        require(Kind.TOPIC);
        return "arn:aws:sns:" + region + ":" + accountId + ":" + name;
    }

    /** {@code https://sqs.eu-west-1.amazonaws.com/000000000000/sparta-jobs} (LocalStack reads the same form). */
    String queueUrl(String region, String accountId) {
        require(Kind.QUEUE);
        return "https://sqs." + region + ".amazonaws.com/" + accountId + "/" + name;
    }

    private void require(Kind expected) {
        if (kind != expected) {
            throw new IllegalStateException(kind + " destination " + name + " is not a " + expected);
        }
    }
}
