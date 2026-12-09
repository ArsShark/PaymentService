package com.innowise.paymentservice.integration;

import static com.innowise.paymentservice.integration.PaymentApiSupport.ANNA;
import static com.innowise.paymentservice.integration.PaymentApiSupport.anna;
import static com.innowise.paymentservice.integration.PaymentApiSupport.idOf;
import static com.innowise.paymentservice.integration.PaymentApiSupport.json;
import static com.innowise.paymentservice.integration.PaymentApiSupport.pay;
import static com.innowise.paymentservice.integration.PaymentTestData.payment;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.innowise.paymentservice.entity.PaymentStatus;
import com.innowise.paymentservice.repository.PaymentRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A payment through the whole application and the event on a real broker: what the Order
 * Service finds on the topic, and, as important, when it finds nothing.
 *
 * <p>The event is not sent by the request. A payment is accepted, then completed by the
 * processor, and only then the outbox relay sends its event ({@link #completePending()} and
 * {@link #sendEvents()} stand for the two timers, which are off in the tests).
 *
 * <p>The topic is shared by all tests and never emptied, so every test uses order ids of its
 * own (they are also the keys of the records). The topic is read to its end
 * ({@link #publishedEventsOf(long)}), so "none" and "exactly one" are proved, not just waited
 * for.
 */
class PaymentEventFlowIntegrationTest extends AbstractIntegrationTest {

  private static final String HEADER_OF_THE_JAVA_TYPE = "__TypeId__";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Autowired
  private PaymentRepository paymentRepository;

  /**
   * The id of the event, written out here and not taken from the mapper: the same payment must
   * always give the same id, and the readers may count on how it is made.
   */
  private static UUID eventIdOf(String paymentId) {
    String name = String.format("PAYMENT_COMPLETED:%s", paymentId);
    return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
  }

  @ParameterizedTest(name = "order {0}: the number {1} gives the event {2}")
  @CsvSource({
    "702001, 2, SUCCESS",
    "702002, 3, FAILED"})
  void theCompletedPaymentIsFollowedByItsEventOnTheTopic(long orderId, long number,
    PaymentStatus status) throws Exception {
    Instant accepted = Instant.parse("2026-11-19T12:34:56.789Z");
    clock.set(accepted);
    RandomApiStub.answersWith(number);
    MvcResult result = mockMvc.perform(pay(anna(), orderId, "24.00"))
      .andExpect(status().isAccepted()).andReturn();
    String paymentId = idOf(result);
    int beforeTheCompletion = publishedEventsOf(orderId).size();

    // The payment is completed five seconds later; the event says when the outcome happened.
    clock.set(accepted.plusSeconds(5));
    completePending();
    int beforeTheRelay = publishedEventsOf(orderId).size();
    int sent = sendEvents();

    List<ConsumerRecord<String, String>> events = publishedEventsOf(orderId);
    assertEquals(1, events.size());
    ConsumerRecord<String, String> record = events.get(0);
    JsonNode event = JSON.readTree(record.value());
    assertAll(
      () -> assertEquals(0, beforeTheCompletion, "an accepted payment has no event yet"),
      () -> assertEquals(0, beforeTheRelay, "the event waits for the relay"),
      () -> assertEquals(1, sent),
      () -> assertEquals(String.valueOf(orderId), record.key()),
      () -> assertNull(record.headers().lastHeader(HEADER_OF_THE_JAVA_TYPE),
        "the Java type of the event must not travel with it"),
      () -> assertEquals(8, event.size(), "the fields of the contract and no others"),
      () -> assertEquals(eventIdOf(paymentId).toString(), event.get("eventId").asString()),
      () -> assertEquals("PAYMENT_COMPLETED", event.get("eventType").asString()),
      () -> assertEquals(paymentId, event.get("paymentId").asString()),
      () -> assertEquals(orderId, event.get("orderId").asLong()),
      () -> assertEquals(ANNA, event.get("userId").asLong()),
      () -> assertEquals(status.name(), event.get("status").asString()),
      () -> assertTrue(event.get("amount").isString(), "the amount travels as text"),
      () -> assertEquals("24.00", event.get("amount").asString()),
      () -> assertEquals("2026-11-19T12:35:01.789Z", event.get("occurredAt").asString()));
  }

  /** The relay marks what it sent: a second round sends nothing again. */
  @Test
  void anEventIsSentOnceAndTheRelayDoesNotRepeatIt() throws Exception {
    RandomApiStub.answersWith(2);
    mockMvc.perform(pay(anna(), 702_050, "24.00")).andExpect(status().isAccepted());
    completePending();

    int first = sendEvents();
    int second = sendEvents();

    assertAll(
      () -> assertEquals(1, first),
      () -> assertEquals(0, second),
      () -> assertEquals(1, publishedEventsOf(702_050).size()));
  }

  /** The events of one order are in one partition and in the order of the payments. */
  @Test
  void theEventsOfOneOrderComeInTheOrderOfThePayments() throws Exception {
    RandomApiStub.answersInOrder(0, 3, 4);
    mockMvc.perform(pay(anna(), 702_100, "24.00")).andExpect(status().isAccepted());
    completePending();
    mockMvc.perform(pay(anna(), 702_100, "24.00")).andExpect(status().isAccepted());
    completePending();

    sendEvents();

    List<ConsumerRecord<String, String>> events = publishedEventsOf(702_100);
    assertEquals(2, events.size());
    assertAll(
      () -> assertEquals(events.get(0).partition(), events.get(1).partition()),
      () -> assertTrue(events.get(0).offset() < events.get(1).offset()),
      () -> assertEquals("FAILED", JSON.readTree(events.get(0).value()).get("status").asString()),
      () -> assertEquals("SUCCESS",
        JSON.readTree(events.get(1).value()).get("status").asString()));
  }

  /** A refused payment is not an event: the Order Service must never hear of it. */
  @Test
  void aPaidOrderThatIsRefusedSendsNoEvent() throws Exception {
    paymentRepository.insert(payment(702_200, 8, PaymentStatus.SUCCESS));
    RandomApiStub.answersWith(2);

    mockMvc.perform(pay(anna(), 702_200, "24.00")).andExpect(status().isConflict());
    completePending();

    assertAll(
      () -> assertEquals(0, sendEvents()),
      () -> assertEquals(0, publishedEventsOf(702_200).size()));
  }

  /** A payment that cannot be completed yet has no outcome, so there is nothing to send. */
  @Test
  void aRandomNumberServiceThatFailsSendsNoEvent() throws Exception {
    RandomApiStub.answersWithStatus(503);
    mockMvc.perform(pay(anna(), 702_300, "24.00")).andExpect(status().isAccepted());

    int completed = completePending();

    assertAll(
      () -> assertEquals(0, completed),
      () -> assertEquals(0, sendEvents()),
      () -> assertEquals(0, publishedEventsOf(702_300).size()));
  }

  @Test
  void anInvalidBodySendsNoEvent() throws Exception {
    RandomApiStub.answersWith(2);

    mockMvc.perform(json(post("/api/payments")
        .header(HttpHeaders.AUTHORIZATION, bearer(anna())),
        "{\"orderId\": 702400, \"amount\": 24.001}"))
      .andExpect(status().isBadRequest());
    completePending();

    assertAll(
      () -> assertEquals(0, sendEvents()),
      () -> assertEquals(0, publishedEventsOf(702_400).size()));
  }

  /** The order of a caller who may not pay is not touched, and no event leaves the service. */
  @Test
  void aCallerWithoutAProfileSendsNoEvent() throws Exception {
    RandomApiStub.answersWith(2);

    mockMvc.perform(pay(ADMIN_TOKEN, 702_500, "24.00")).andExpect(status().isForbidden());
    completePending();

    assertAll(
      () -> assertEquals(0, sendEvents()),
      () -> assertEquals(0, publishedEventsOf(702_500).size()),
      () -> assertEquals(0, RandomApiStub.requestCount()));
  }

  /**
   * A payment of the time before the outbox has no flag: the relay never sends it, so an event
   * that was delivered (or given up) long ago is not sent again after an upgrade.
   */
  @Test
  void aPaymentMadeBeforeTheOutboxExistedIsNeverSent() throws Exception {
    paymentRepository.insert(payment(702_600, 8, PaymentStatus.SUCCESS));

    assertAll(
      () -> assertEquals(0, sendEvents()),
      () -> assertEquals(0, publishedEventsOf(702_600).size()));
  }
}
