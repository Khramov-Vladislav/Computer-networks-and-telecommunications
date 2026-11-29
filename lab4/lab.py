import argparse
import os
import time

import pika


MAIN_TTL_MS = 120_000
SHORT_TTL_MS = 1_000
MAX_RETRIES = 1
SAMPLES = {
    "expired": [(1, "expires"), (2, "expires"), (3, "expires"), (4, "expires")],
    "live": [(5, "temporary"), (6, "temporary"), (7, "temporary"),
             (8, "permanent"), (9, "valid")],
}


def declare_topology(channel, queues, dlx):
    channel.exchange_declare(exchange=dlx, exchange_type="direct", durable=True)
    channel.queue_declare(queue=queues["dead"], durable=True)
    channel.queue_bind(queue=queues["dead"], exchange=dlx, routing_key="dead")
    channel.queue_declare(queue=queues["archive"], durable=True)
    channel.queue_declare(
        queue=queues["main"],
        durable=True,
        arguments={
            "x-queue-type": "classic",
            "x-message-ttl": MAIN_TTL_MS,
            "x-dead-letter-exchange": dlx,
            "x-dead-letter-routing-key": "dead",
        },
    )


def publish(channel, queue, body, message_id, timestamp, headers, ttl_ms=None):
    # Pass only application headers. RabbitMQ sets x-death during dead-lettering.
    channel.basic_publish(
        exchange="",
        routing_key=queue,
        body=body,
        properties=pika.BasicProperties(
            content_type="text/plain",
            delivery_mode=2,
            message_id=message_id,
            timestamp=timestamp,
            headers=headers,
            expiration=str(ttl_ms) if ttl_ms is not None else None,
        ),
        mandatory=True,
    )


def send_samples(channel, queue, batch):
    channel.confirm_delivery()
    ttl_ms = SHORT_TTL_MS if batch == "expired" else None
    for number, scenario in SAMPLES[batch]:
        message_id = f"{number:02d}"
        publish(channel, queue, scenario.encode(), message_id, int(time.time()),
                {"retry_count": 0}, ttl_ms)
        print(f"PUBLISH id={message_id} case={scenario} "
              f"ttl_ms={ttl_ms or MAIN_TTL_MS} confirm=ok")


def deliveries(channel, queue):
    while True:
        delivery, properties, body = channel.basic_get(queue, auto_ack=False)
        if delivery is None:
            return
        yield delivery.delivery_tag, properties, body


def consume(channel, queue):
    for tag, properties, body in deliveries(channel, queue):
        retries = properties.headers["retry_count"]
        scenario = body.decode()
        if scenario == "permanent" or (scenario == "temporary" and retries == 0):
            channel.basic_nack(tag, requeue=False)
            action = "NACK requeue=false"
        else:
            channel.basic_ack(tag)
            action = "ACK"
        print(f"CONSUME id={properties.message_id} attempt={retries + 1} {action}")


def analyze(channel, queues):
    channel.confirm_delivery()
    for tag, properties, body in deliveries(channel, queues["dead"]):
        message_id = properties.message_id
        retries = properties.headers["retry_count"]
        death = properties.headers["x-death"][0]
        reason = death["reason"]
        if int(message_id) % 2 == 0 and retries < MAX_RETRIES:
            destination = queues["main"]
            headers = {"retry_count": retries + 1}
            action = "RETRY"
        else:
            destination = queues["archive"]
            headers = {"retry_count": retries, "dead_reason": reason}
            action = "ARCHIVE"

        publish(channel, destination, body, message_id, properties.timestamp, headers)
        channel.basic_ack(tag)
        print(f"ANALYZE id={message_id} attempt={retries + 1} "
              f"reason={reason} action={action} confirm=ok")


def wait_for_state(channel, queues, expected):
    deadline = time.monotonic() + 15
    while True:
        counts = {
            role: channel.queue_declare(queue=queue, passive=True).method.message_count
            for role, queue in queues.items()
        }
        state = " ".join(f"{role}={count}" for role, count in counts.items())
        if list(counts.values()) == expected:
            print(f"STATE {state}")
            return
        if time.monotonic() >= deadline:
            raise SystemExit(f"Unexpected queue state: {state}; expected {expected}")
        time.sleep(0.1)


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("declare")
    sender = commands.add_parser("publish")
    sender.add_argument("batch", choices=SAMPLES)
    commands.add_parser("consume")
    commands.add_parser("analyze")
    state = commands.add_parser("wait")
    state.add_argument("counts", nargs=3, type=int, metavar="COUNT",
                       help="Ready message counts in main, dead, archive order")
    args = parser.parse_args()

    run = os.environ["LAB_RUN"]
    queues = {role: f"{run}.{role}" for role in ("main", "dead", "archive")}
    dlx = f"{run}.dlx"
    with pika.BlockingConnection(pika.ConnectionParameters(host="127.0.0.1")) as connection:
        channel = connection.channel()
        if args.command == "declare":
            declare_topology(channel, queues, dlx)
            print(f"TOPOLOGY run={run} main_ttl_ms={MAIN_TTL_MS} dlx={dlx}")
        elif args.command == "publish":
            send_samples(channel, queues["main"], args.batch)
        elif args.command == "consume":
            consume(channel, queues["main"])
        elif args.command == "analyze":
            analyze(channel, queues)
        else:
            wait_for_state(channel, queues, args.counts)


if __name__ == "__main__":
    main()
