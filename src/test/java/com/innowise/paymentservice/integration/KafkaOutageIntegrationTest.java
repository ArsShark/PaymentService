package com.innowise.paymentservice.integration;

import static com.innowise.paymentservice.integration.PaymentApiSupport.anna;
import static com.innowise.paymentservice.integration.PaymentApiSupport.idOf;
import static com.innowise.paymentservice.integration.PaymentApiSupport.pay;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.innowise.paymentservice.LogCapture;
import com.innowise.paymentservice.repository.PaymentRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.kafka.KafkaContainer;

/**
 * The broker does not answer: the payments are still accepted at once, and no event is lost. The
 * event waits in the outbox (the flag in the payment document) and is sent again until the
 * broker confirms it.
 *
 * <p>The broker container is paused, not stopped: a paused container keeps its port and its
 * connections and answers nothing, which is how a hung broker looks to a client (a stopped one
 * would come back on another port). The relay waits ten seconds for a confirmation, so the
 * round that meets the paused broker takes that long; it is the price of the real settings.
 *
 * <p>What is proved: a request is answered while Kafka is down (it does not use Kafka at all);
 * the round of the relay says once that the event was not confirmed, with the ids and the class
 * of the cause and no address; the event stays in the outbox; after the resume the event reaches
 * the topic and is marked as sent. What is NOT asserted is "exactly one record": the record of
 * the round that timed out may still reach the broker after the resume, so the event may be on
 * the topic twice (at-least-once, the Order Service ignores a repeat).
 *
 * <p>The container is resumed in {@code finally} and in {@code @AfterEach}, so a failed test
 * never leaves the shared broker paused for the tests of other classes.
 */
class KafkaOutageIntegrationTest extends AbstractIntegrationTest {

  private static final Duration RECOVERY_DEADLINE = Duration.ofSeconds(90);
  private static final Duration HTTP_THREAD_LIMIT = Duration.ofSeconds(10);

  /** The ids and the class of the cause: the confirmation did not come in time. */
  private static final String NOT_CONFIRMED_SHAPE = String.join(" ",
    "Event of payment %s of order 709002 not confirmed \\(TimeoutException\\),",
    "it will be sent again");

  @Autowired
  private KafkaContainer kafkaContainer;

  @Autowired
  private PaymentRepository paymentRepository;

  /** Makes sure that a failed test never leaves the shared broker paused. */
  @AfterEach
  void resumeKafka() {
    if (isPaused()) {
      unpauseKafka();
    }
  }

  @Test
  void anEventThatTheBrokerDoesNotConfirmStaysInTheOutboxAndIsSentAfterTheResume()
    throws Exception {
    RandomApiStub.answersWith(2);
    // A payment before the outage: the producer knows the broker and the topic, so the send
    // during the outage is a send that is buffered and times out, as in production.
    mockMvc.perform(pay(anna(), 709_001, "24.00")).andExpect(status().isAccepted());
    completePending();
    assertEquals(1, sendEvents());
    assertEquals(1, publishedEventsOf(709_001).size());
    MvcResult result = mockMvc.perform(pay(anna(), 709_002, "24.00"))
      .andExpect(status().isAccepted()).andReturn();
    String paymentId = idOf(result);
    completePending();

    try (LogCapture capture = LogCapture.attach()) {
      pauseKafka();
      try {
        // A request does not use Kafka: it is answered at once.
        Instant requestedAt = Instant.now();
        mockMvc.perform(pay(anna(), 709_004, "24.00")).andExpect(status().isAccepted());
        Duration answeredIn = Duration.between(requestedAt, Instant.now());

        int sent = sendEvents();

        List<String> lines = capture.lines().stream()
          .filter(candidate -> candidate.contains("not confirmed")).toList();
        String shape = String.format(NOT_CONFIRMED_SHAPE, paymentId);
        assertAll(
          () -> assertTrue(answeredIn.compareTo(HTTP_THREAD_LIMIT) < 0,
            String.format("the HTTP thread was held for %s", answeredIn)),
          () -> assertEquals(0, sent, "nothing was confirmed"),
          () -> assertEquals(1, mongoTemplate.getCollection(PAYMENTS)
            .countDocuments(new Document("order_id", 709_002L).append("status", "SUCCESS"))),
          () -> assertTrue(paymentRepository.findUnpublished(10).stream()
            .anyMatch(payment -> paymentId.equals(payment.getId())),
            "the event is still in the outbox"),
          () -> assertEquals(1, lines.size(), "one line for the one event of the round"),
          () -> assertTrue(lines.get(0).strip().matches(String.format(".*%s", shape)),
            lines.get(0)),
          () -> assertFalse(lines.get(0).contains(kafkaBootstrapServers),
            "the address of the broker must not be in the line"));
      } finally {
        unpauseKafka();
      }
    }

    awaitEverythingSent();

    // The broker works again: the event of the payment is on the topic, and so is a new one.
    assertTrue(publishedEventsOf(709_002).size() >= 1);
    completePending();
    mockMvc.perform(pay(anna(), 709_003, "24.00")).andExpect(status().isAccepted());
    completePending();
    awaitEverythingSent();
    assertTrue(publishedEventsOf(709_003).size() >= 1);
  }

  /**
   * Sends again until the outbox is empty. The producer needs a moment to reconnect after the
   * resume, so the first rounds may still fail.
   */
  private void awaitEverythingSent() throws InterruptedException {
    Instant giveUpAt = Instant.now().plus(RECOVERY_DEADLINE);
    while (Instant.now().isBefore(giveUpAt)) {
      sendEvents();
      if (paymentRepository.findUnpublished(10).isEmpty()) {
        return;
      }
      Thread.sleep(500);
    }
    fail(String.format("the outbox is not empty after %s", RECOVERY_DEADLINE));
  }

  private void pauseKafka() {
    kafkaContainer.getDockerClient().pauseContainerCmd(kafkaContainer.getContainerId()).exec();
  }

  private void unpauseKafka() {
    if (isPaused()) {
      kafkaContainer.getDockerClient().unpauseContainerCmd(kafkaContainer.getContainerId())
        .exec();
    }
  }

  private boolean isPaused() {
    return Boolean.TRUE.equals(kafkaContainer.getDockerClient()
      .inspectContainerCmd(kafkaContainer.getContainerId())
      .exec()
      .getState()
      .getPaused());
  }
}
