package com.innowise.paymentservice.integration;

import static com.innowise.paymentservice.integration.PaymentApiSupport.anna;
import static com.innowise.paymentservice.integration.PaymentApiSupport.boris;
import static com.innowise.paymentservice.integration.PaymentApiSupport.pay;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.innowise.paymentservice.repository.PaymentRepository;
import com.jayway.jsonpath.JsonPath;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.bson.Document;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * An order paid by several requests at the same moment, and the background steps that run at
 * the same moment (two instances of the service, or a retry that overlaps): the unique index of
 * the successful payments and the conditional updates decide, and the answers, the database and
 * the topic agree about the result.
 *
 * <p>Every call is a task on its own thread, and all threads are released by a barrier at the
 * same moment. A race is a matter of luck, so each test is repeated; a correct service passes
 * every repetition, because only what holds whichever way the calls interleave is checked. Eight
 * calls are in flight at most. Every repetition pays an order of its own, because the topic of
 * the events is shared and never emptied.
 */
class PaymentConcurrencyIntegrationTest extends AbstractIntegrationTest {

  private static final int REQUESTS = 8;
  private static final int ACCEPTED = 202;

  @Autowired
  private PaymentRepository paymentRepository;

  /**
   * Eight requests pay one order together. The check "is the order already paid" cannot refuse
   * any of them, because nothing is paid until a payment is completed: all eight are accepted.
   * Every number is even, so every payment would succeed; the unique index lets only the first
   * {@code SUCCESS} in, and the other seven payments are completed as {@code FAILED}. Exactly one
   * wins whichever way the requests interleave.
   */
  @RepeatedTest(5)
  void eightRequestsToPayOneOrderAreAllAcceptedAndOnlyOneSucceeds(RepetitionInfo info)
    throws Exception {
    long orderId = 707_000 + info.getCurrentRepetition();
    RandomApiStub.answersWith(2);

    List<MockHttpServletResponse> answers = runTogether(payersOf(orderId));
    int completed = completePending();
    int sent = sendEvents();

    List<Integer> statuses = answers.stream().map(MockHttpServletResponse::getStatus).toList();
    List<ConsumerRecord<String, String>> events = publishedEventsOf(orderId);
    long successEvents = events.stream()
      .filter(event -> "SUCCESS".equals(JsonPath.read(event.value(), "$.status"))).count();
    assertAll(
      () -> assertTrue(statuses.stream().allMatch(status -> status == ACCEPTED),
        String.format("statuses: %s", statuses)),
      () -> assertEquals(REQUESTS, documentsOf(orderId, null), "every request left a payment"),
      () -> assertEquals(REQUESTS, completed),
      () -> assertEquals(1, documentsOf(orderId, "SUCCESS"), "one winner"),
      () -> assertEquals(REQUESTS - 1, documentsOf(orderId, "FAILED")),
      () -> assertEquals(0, documentsOf(orderId, "PENDING")),
      () -> assertEquals(REQUESTS, sent),
      () -> assertEquals(REQUESTS, events.size(), "an event for every completed payment"),
      () -> assertEquals(1, successEvents, "and one of them is the success"));
  }

  /**
   * Eight workers complete the same pending payments at the same moment (two instances of the
   * service, or a slow round that overlaps the next one). The completion is a conditional update,
   * so every payment is completed by ONE worker: the counts that the workers report add up to
   * the number of payments, and still only one payment succeeds. Then eight workers send the
   * events at the same moment: an event may be sent twice (at-least-once, the Order Service
   * ignores a repeat), but every event is marked as sent by one worker only, and none is lost.
   */
  @RepeatedTest(5)
  void parallelWorkersCompleteEveryPaymentOnceAndLoseNoEvent(RepetitionInfo info)
    throws Exception {
    long orderId = 707_200 + info.getCurrentRepetition();
    RandomApiStub.answersWith(2);
    for (int i = 0; i < REQUESTS; i++) {
      mockMvc.perform(pay(anna(), orderId, "24.00")).andExpect(status().isAccepted());
    }

    int completed = runTogether(workers(this::completePending)).stream()
      .mapToInt(Integer::intValue).sum();
    int marked = runTogether(workers(this::sendEvents)).stream()
      .mapToInt(Integer::intValue).sum();

    Set<String> paymentsWithAnEvent = new HashSet<>();
    List<ConsumerRecord<String, String>> events = publishedEventsOf(orderId);
    events.forEach(event -> paymentsWithAnEvent.add(JsonPath.read(event.value(), "$.paymentId")));
    assertAll(
      () -> assertEquals(REQUESTS, completed, "every payment is completed by one worker"),
      () -> assertEquals(1, documentsOf(orderId, "SUCCESS")),
      () -> assertEquals(REQUESTS - 1, documentsOf(orderId, "FAILED")),
      () -> assertEquals(REQUESTS, marked, "every event is marked as sent by one worker"),
      () -> assertTrue(paymentRepository.findUnpublished(100).isEmpty()),
      () -> assertEquals(REQUESTS, paymentsWithAnEvent.size(), "no event is lost"),
      () -> assertTrue(events.size() >= REQUESTS, "at-least-once: a repeat is allowed"));
  }

  /**
   * The numbers are random, so the mix of even and odd is not defined. (A WireMock scenario
   * cannot hand out numbers to simultaneous requests: some of them would get no answer at all.)
   * So only what holds whichever way it falls is checked: every request is accepted, at most one
   * payment succeeds, every payment is completed and has an event.
   */
  @RepeatedTest(5)
  void parallelPaymentsWithMixedNumbersNeverMakeMoreThanOneSuccess(RepetitionInfo info)
    throws Exception {
    long orderId = 707_100 + info.getCurrentRepetition();
    RandomApiStub.answersWithRandomNumbers(200);

    List<MockHttpServletResponse> answers = runTogether(payersOf(orderId));
    int completed = completePending();
    sendEvents();

    List<Integer> statuses = answers.stream().map(MockHttpServletResponse::getStatus).toList();
    long successes = documentsOf(orderId, "SUCCESS");
    assertAll(
      () -> assertTrue(statuses.stream().allMatch(status -> status == ACCEPTED),
        String.format("only 202 is allowed: %s", statuses)),
      () -> assertEquals(REQUESTS, documentsOf(orderId, null)),
      () -> assertEquals(REQUESTS, completed),
      () -> assertTrue(successes <= 1, "an order is paid at most once"),
      () -> assertEquals(0, documentsOf(orderId, "PENDING")),
      () -> assertEquals(REQUESTS, publishedEventsOf(orderId).size(),
        "an event for every completed payment"));
  }

  /** Eight payers: Anna and Boris take turns, so different users race for the same order. */
  private List<Callable<MockHttpServletResponse>> payersOf(long orderId) {
    List<Callable<MockHttpServletResponse>> tasks = new ArrayList<>();
    for (int i = 0; i < REQUESTS; i++) {
      String token = i % 2 == 0 ? anna() : boris();
      tasks.add(answerTo(pay(token, orderId, "24.00")));
    }
    return tasks;
  }

  private Callable<MockHttpServletResponse> answerTo(MockHttpServletRequestBuilder request) {
    return () -> mockMvc.perform(request).andReturn().getResponse();
  }

  private static List<Callable<Integer>> workers(Callable<Integer> work) {
    List<Callable<Integer>> tasks = new ArrayList<>();
    for (int i = 0; i < REQUESTS; i++) {
      tasks.add(work);
    }
    return tasks;
  }

  /** Runs the tasks on separate threads, starts them at the same moment and collects answers. */
  private static <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
    CyclicBarrier barrier = new CyclicBarrier(tasks.size());
    try {
      List<Future<T>> futures = new ArrayList<>();
      for (Callable<T> task : tasks) {
        futures.add(executor.submit(() -> {
          barrier.await(30, TimeUnit.SECONDS);
          return task.call();
        }));
      }
      List<T> answers = new ArrayList<>();
      for (Future<T> future : futures) {
        answers.add(future.get(60, TimeUnit.SECONDS));
      }
      return answers;
    } finally {
      executor.shutdownNow();
    }
  }

  /** How many payments of the order are stored; with a status only those, otherwise all. */
  private long documentsOf(long orderId, String status) {
    Document filter = new Document("order_id", orderId);
    if (status != null) {
      filter.append("status", status);
    }
    return mongoTemplate.getCollection(PAYMENTS).countDocuments(filter);
  }
}
