#!/bin/sh
set -eu

cd "$(dirname "$0")"
run="lab4-$(date -u +%Y%m%dT%H%M%SZ)-$$"

client() {
    docker compose run --rm --no-deps -T -e "LAB_RUN=$run" client "$@"
}

docker compose up -d --wait rabbitmq
docker compose build client
printf 'RabbitMQ %s\n' "$(docker compose exec -T rabbitmq rabbitmq-diagnostics -q server_version)"

client declare
client publish expired
client wait 0 4 0

client publish live
client wait 5 4 0
client consume
client wait 0 8 0

client analyze
client wait 2 2 4
client consume
client wait 0 3 4

client analyze
client wait 0 2 5
