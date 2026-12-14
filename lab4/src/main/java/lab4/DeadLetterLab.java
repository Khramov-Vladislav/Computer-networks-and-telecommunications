package lab4;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.BuiltinExchangeType;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.Return;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

public final class DeadLetterLab {
  private static final int MAIN_TTL_MS = 120_000;
  private static final int SHORT_TTL_MS = 1_000;
  private static final int MAX_RETRIES = 1;
  private static final int CONFIRM_TIMEOUT_MS = 5_000;
  private static final Duration STATE_TIMEOUT = Duration.ofSeconds(15);
  private static final String DEAD_ROUTING_KEY = "dead";
  private static final String RETRY_COUNT = "retry_count";
  private static final String DEAD_REASON = "dead_reason";

  private record Queues(String main, String dead, String archive, String dlx) {
    Queues(String prefix) {
      this(prefix + ".main", prefix + ".dead", prefix + ".archive", prefix + ".dlx");
    }
  }

  private record Sample(String id, String scenario, Integer ttlMs) {
    Sample(String id, String scenario) {
      this(id, scenario, null);
    }

    int effectiveTtlMs() {
      return ttlMs == null ? MAIN_TTL_MS : Math.min(MAIN_TTL_MS, ttlMs);
    }
  }

  private record State(int main, int dead, int archive) {
    @Override
    public String toString() {
      return "main=%d dead=%d archive=%d".formatted(main, dead, archive);
    }
  }

  public static void main(String[] args)
      throws IOException, TimeoutException, InterruptedException {
    if (args.length == 0) {
      throw usage();
    }
    boolean validArgumentCount =
        switch (args[0]) {
          case "declare", "consume", "analyze", "archive", "clear" -> args.length == 1;
          case "publish" -> args.length >= 2;
          case "wait" -> args.length == 4;
          default -> throw usage();
        };
    if (!validArgumentCount) {
      throw usage();
    }
    List<Sample> samples = args[0].equals("publish") ? publicationSamples(args) : List.of();

    String run = System.getenv("LAB_RUN");
    if (run == null || run.isBlank()) {
      throw new IllegalArgumentException("Set LAB_RUN to the queue name prefix.");
    }

    Queues queues = new Queues(run);
    ConnectionFactory factory = new ConnectionFactory();
    factory.setHost("127.0.0.1");
    factory.setAutomaticRecoveryEnabled(false);
    try (Connection connection = factory.newConnection();
        Channel channel = connection.createChannel()) {
      switch (args[0]) {
        case "declare" -> {
          declareTopology(channel, queues);
          System.out.printf("Java %s%n", Runtime.version());
          System.out.printf(
              "TOPOLOGY run=%s main_ttl_ms=%d dlx=%s%n", run, MAIN_TTL_MS, queues.dlx());
        }
        case "publish" -> sendSamples(channel, queues.main(), samples);
        case "consume" -> consume(channel, queues.main());
        case "analyze" -> analyze(channel, queues);
        case "archive" -> showArchive(channel, queues.archive());
        case "clear" -> clearQueues(channel, queues);
        case "wait" -> {
          State expected =
              new State(
                  Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
          waitForState(channel, queues, expected);
        }
        default -> throw usage();
      }
    }
  }

  private static IllegalArgumentException usage() {
    return new IllegalArgumentException(
        """
        Usage:
          declare
          publish <expired|live>
          publish one <id> <valid|temporary|permanent> [ttl-ms]
          consume
          analyze
          archive
          clear
          wait <main> <dead> <archive>
        """);
  }

  private static void declareTopology(Channel channel, Queues queues) throws IOException {
    channel.exchangeDeclare(queues.dlx(), BuiltinExchangeType.DIRECT, true);
    channel.queueDeclare(queues.dead(), true, false, false, null);
    channel.queueBind(queues.dead(), queues.dlx(), DEAD_ROUTING_KEY);
    channel.queueDeclare(queues.archive(), true, false, false, null);
    channel.queueDeclare(
        queues.main(),
        true,
        false,
        false,
        Map.of(
            "x-queue-type",
            "classic",
            "x-message-ttl",
            MAIN_TTL_MS,
            "x-dead-letter-exchange",
            queues.dlx(),
            "x-dead-letter-routing-key",
            DEAD_ROUTING_KEY));
  }

  private static List<Sample> publicationSamples(String[] args) {
    if (args[1].equals("one")) {
      return List.of(singleSample(args));
    }
    if (args.length != 2) {
      throw usage();
    }
    return switch (args[1]) {
      case "expired" ->
          List.of(
              new Sample("01", "expires", SHORT_TTL_MS),
              new Sample("02", "expires", SHORT_TTL_MS),
              new Sample("03", "expires", SHORT_TTL_MS),
              new Sample("04", "expires", SHORT_TTL_MS));
      case "live" ->
          List.of(
              new Sample("05", "temporary"),
              new Sample("06", "temporary"),
              new Sample("07", "temporary"),
              new Sample("08", "permanent"),
              new Sample("09", "valid"));
      default -> throw usage();
    };
  }

  private static Sample singleSample(String[] args) {
    if (args.length != 4 && args.length != 5) {
      throw usage();
    }
    String id = args[2];
    if (Integer.parseInt(id) < 0) {
      throw new IllegalArgumentException("Message ID must be a non-negative integer.");
    }
    String scenario = args[3];
    if (!List.of("valid", "temporary", "permanent").contains(scenario)) {
      throw new IllegalArgumentException("Scenario must be valid, temporary, or permanent.");
    }
    Integer ttlMs = args.length == 5 ? Integer.valueOf(args[4]) : null;
    if (ttlMs != null && ttlMs < 0) {
      throw new IllegalArgumentException("TTL must be a non-negative integer in milliseconds.");
    }
    return new Sample(id, scenario, ttlMs);
  }

  private static void sendSamples(Channel channel, String queue, List<Sample> samples)
      throws IOException, TimeoutException, InterruptedException {
    ConfirmedPublisher publisher = new ConfirmedPublisher(channel);
    for (Sample sample : samples) {
      String expiration = sample.ttlMs() == null ? null : sample.ttlMs().toString();
      AMQP.BasicProperties properties =
          new AMQP.BasicProperties.Builder()
              .contentType("text/plain")
              .deliveryMode(2)
              .messageId(sample.id())
              .timestamp(new Date())
              .headers(Map.of(RETRY_COUNT, 0))
              .expiration(expiration)
              .build();
      publisher.publish(queue, properties, sample.scenario().getBytes(StandardCharsets.UTF_8));
      System.out.printf(
          "PUBLISH id=%s case=%s ttl_ms=%d confirm=ok%n",
          sample.id(), sample.scenario(), sample.effectiveTtlMs());
    }
  }

  private static void consume(Channel channel, String queue) throws IOException {
    GetResponse delivery;
    while ((delivery = channel.basicGet(queue, false)) != null) {
      long tag = delivery.getEnvelope().getDeliveryTag();
      AMQP.BasicProperties properties = delivery.getProps();
      int retries = retryCount(properties);
      String scenario = new String(delivery.getBody(), StandardCharsets.UTF_8);
      String action;
      if (scenario.equals("permanent") || (scenario.equals("temporary") && retries == 0)) {
        channel.basicNack(tag, false, false);
        action = "NACK requeue=false";
      } else {
        channel.basicAck(tag, false);
        action = "ACK";
      }
      System.out.printf(
          "CONSUME id=%s attempt=%d %s%n", properties.getMessageId(), retries + 1, action);
    }
  }

  private static void analyze(Channel channel, Queues queues)
      throws IOException, TimeoutException, InterruptedException {
    ConfirmedPublisher publisher = new ConfirmedPublisher(channel);
    GetResponse delivery;
    while ((delivery = channel.basicGet(queues.dead(), false)) != null) {
      AMQP.BasicProperties original = delivery.getProps();
      String id = original.getMessageId();
      int retries = retryCount(original);
      Map<?, ?> death = latestDeath(original);
      String reason = death.get("reason").toString();
      if (reason.equals("expired") && retries >= MAX_RETRIES) {
        // Closing the channel requeues this delivery after the rest of the batch is processed.
        System.out.printf(
            "ANALYZE id=%s attempt=%d reason=%s action=KEEP_DEAD%n", id, retries + 1, reason);
        continue;
      }
      boolean retry = Integer.parseInt(id) % 2 == 0 && retries < MAX_RETRIES;
      String expiration = retry ? Objects.toString(death.get("original-expiration"), null) : null;
      Map<String, Object> headers =
          retry
              ? Map.of(RETRY_COUNT, retries + 1)
              : Map.of(RETRY_COUNT, retries, DEAD_REASON, reason);

      // The broker creates x-death again if the new delivery is rejected or expires.
      AMQP.BasicProperties replacement =
          new AMQP.BasicProperties.Builder()
              .contentType(original.getContentType())
              .deliveryMode(2)
              .messageId(id)
              .timestamp(original.getTimestamp())
              .headers(headers)
              .expiration(expiration)
              .build();
      publisher.publish(retry ? queues.main() : queues.archive(), replacement, delivery.getBody());
      channel.basicAck(delivery.getEnvelope().getDeliveryTag(), false);
      System.out.printf(
          "ANALYZE id=%s attempt=%d reason=%s action=%s%s confirm=ok%n",
          id,
          retries + 1,
          reason,
          retry ? "RETRY" : "ARCHIVE",
          expiration == null ? "" : " message_ttl_ms=" + expiration);
    }
  }

  private static void showArchive(Channel channel, String queue) throws IOException {
    int ready = channel.queueDeclarePassive(queue).getMessageCount();
    int displayed = 0;
    // Keep these deliveries unacknowledged so RabbitMQ requeues them when the channel closes.
    while (displayed < ready) {
      GetResponse delivery = channel.basicGet(queue, false);
      if (delivery == null) {
        break;
      }
      AMQP.BasicProperties properties = delivery.getProps();
      System.out.printf(
          "ARCHIVE id=%s body=%s reason=%s retries=%d%n",
          properties.getMessageId(),
          new String(delivery.getBody(), StandardCharsets.UTF_8),
          properties.getHeaders().get(DEAD_REASON),
          retryCount(properties));
      displayed++;
    }
    if (displayed == 0) {
      System.out.println("ARCHIVE empty");
    }
  }

  private static int retryCount(AMQP.BasicProperties properties) {
    return ((Number) properties.getHeaders().get(RETRY_COUNT)).intValue();
  }

  private static Map<?, ?> latestDeath(AMQP.BasicProperties properties) {
    List<?> deaths = (List<?>) properties.getHeaders().get("x-death");
    return (Map<?, ?>) deaths.getFirst();
  }

  private static void clearQueues(Channel channel, Queues queues)
      throws IOException, InterruptedException {
    // Verify that all three queues exist before purging any of them.
    readState(channel, queues);
    State removed =
        new State(
            channel.queuePurge(queues.main()).getMessageCount(),
            channel.queuePurge(queues.dead()).getMessageCount(),
            channel.queuePurge(queues.archive()).getMessageCount());
    System.out.println("CLEAR removed " + removed);
    waitForState(channel, queues, new State(0, 0, 0));
  }

  private static State readState(Channel channel, Queues queues) throws IOException {
    return new State(
        channel.queueDeclarePassive(queues.main()).getMessageCount(),
        channel.queueDeclarePassive(queues.dead()).getMessageCount(),
        channel.queueDeclarePassive(queues.archive()).getMessageCount());
  }

  private static void waitForState(Channel channel, Queues queues, State expected)
      throws IOException, InterruptedException {
    long deadline = System.nanoTime() + STATE_TIMEOUT.toNanos();
    State actual;
    do {
      actual = readState(channel, queues);
      if (actual.equals(expected)) {
        System.out.println("STATE " + actual);
        return;
      }
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    throw new IllegalStateException("Unexpected queue state: " + actual + "; expected " + expected);
  }

  private static final class ConfirmedPublisher {
    private final Channel channel;
    private final AtomicReference<Return> returned = new AtomicReference<>();

    ConfirmedPublisher(Channel channel) throws IOException {
      this.channel = channel;
      channel.confirmSelect();
      channel.addReturnListener(returned::set);
    }

    void publish(String queue, AMQP.BasicProperties properties, byte[] body)
        throws IOException, TimeoutException, InterruptedException {
      channel.basicPublish("", queue, true, properties, body);
      channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MS);
      // With one publication in flight, a return received before the confirm applies to this
      // message.
      Return unrouted = returned.get();
      if (unrouted != null) {
        throw new IOException(
            "Message %s returned for %s: %s"
                .formatted(properties.getMessageId(), queue, unrouted.getReplyText()));
      }
    }
  }
}
