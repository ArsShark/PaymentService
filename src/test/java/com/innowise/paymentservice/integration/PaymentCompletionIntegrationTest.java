package com.innowise.paymentservice.integration;

import static com.innowise.paymentservice.integration.PaymentTestData.NOON;
import static com.innowise.paymentservice.integration.PaymentTestData.payment;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.innowise.paymentservice.entity.Payment;
import com.innowise.paymentservice.entity.PaymentStatus;
import com.innowise.paymentservice.exception.ViolatedIndex;
import com.innowise.paymentservice.repository.PaymentRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * The life of a pending payment on a real MongoDB: the conditional completion, the order of the
 * pending payments, and the outbox (the payments whose event waits to be sent).
 */
class PaymentCompletionIntegrationTest extends AbstractIntegrationTest {

  private static final Instant LATER = NOON.plusSeconds(60);

  @Autowired
  private PaymentRepository repository;

  @Autowired
  private MongoTemplate mongo;

  private Payment pending(long orderId, Instant timestamp) {
    return repository.insert(Payment.pending(orderId, 7L, timestamp, new BigDecimal("24")));
  }

  @Test
  void aPendingPaymentIsSavedWithTheOutboxFlagDown() {
    Payment saved = pending(5L, NOON);

    Document stored = mongo.getCollection("payments").find().first();

    assertAll(
      () -> assertEquals(PaymentStatus.PENDING, saved.getStatus()),
      () -> assertEquals("PENDING", stored.getString("status")),
      () -> assertEquals(Boolean.FALSE, stored.getBoolean("event_published")),
      () -> assertFalse(stored.containsKey("completed_at")),
      () -> assertEquals(new BigDecimal("24.00"), saved.getPaymentAmount()));
  }

  @Test
  void completingGivesTheFinalStatusTheTimeAndTheFlagInOneUpdate() {
    Payment saved = pending(5L, NOON);

    Payment done = repository.complete(saved.getId(), PaymentStatus.SUCCESS, LATER).orElseThrow();
    Document stored = mongo.getCollection("payments").find().first();

    assertAll(
      () -> assertEquals(PaymentStatus.SUCCESS, done.getStatus()),
      () -> assertEquals(LATER, done.getCompletedAt()),
      () -> assertEquals(Boolean.FALSE, done.getEventPublished()),
      // What the payment was when it was accepted does not change.
      () -> assertEquals(NOON, done.getTimestamp()),
      () -> assertEquals(7L, done.getUserId()),
      () -> assertEquals(new BigDecimal("24.00"), done.getPaymentAmount()),
      () -> assertEquals("SUCCESS", stored.getString("status")),
      () -> assertEquals(Boolean.FALSE, stored.getBoolean("event_published")),
      () -> assertEquals(1, mongo.getCollection("payments").countDocuments()));
  }

  /** The update is conditional: a payment is completed once, by one caller. */
  @Test
  void aPaymentThatIsNotPendingAnyMoreIsNotCompletedAgain() {
    Payment saved = pending(5L, NOON);
    repository.complete(saved.getId(), PaymentStatus.FAILED, LATER);

    Optional<Payment> second =
      repository.complete(saved.getId(), PaymentStatus.SUCCESS, LATER.plusSeconds(1));
    Payment stored = repository.findById(saved.getId()).orElseThrow();

    assertAll(
      () -> assertTrue(second.isEmpty()),
      () -> assertEquals(PaymentStatus.FAILED, stored.getStatus()),
      () -> assertEquals(LATER, stored.getCompletedAt()));
  }

  @Test
  void anUnknownIdAndAnIdThatIsNotAnIdCompleteNothing() {
    assertAll(
      () -> assertTrue(repository.complete("0123456789abcdef01234567",
        PaymentStatus.SUCCESS, LATER).isEmpty()),
      () -> assertTrue(repository.complete("not-an-id", PaymentStatus.SUCCESS, LATER).isEmpty()));
  }

  @Test
  void pendingIsNotAFinalStatus() {
    Payment saved = pending(5L, NOON);

    assertThrows(IllegalArgumentException.class,
      () -> repository.complete(saved.getId(), PaymentStatus.PENDING, LATER));
  }

  /** The unique index of the successful payments decides when two payments of an order race. */
  @Test
  void aSecondSuccessOfTheSameOrderIsRefusedByTheIndexAndTheSecondPaymentStaysPending() {
    Payment first = pending(5L, NOON);
    Payment second = pending(5L, NOON.plusSeconds(1));
    repository.complete(first.getId(), PaymentStatus.SUCCESS, LATER);

    DuplicateKeyException refused = assertThrows(DuplicateKeyException.class,
      () -> repository.complete(second.getId(), PaymentStatus.SUCCESS, LATER));
    Payment afterRefusal = repository.findById(second.getId()).orElseThrow();
    Optional<Payment> failed = repository.complete(second.getId(), PaymentStatus.FAILED, LATER);

    assertAll(
      () -> assertEquals(ViolatedIndex.UNIQUE_ORDER_SUCCESS, ViolatedIndex.nameOf(refused)),
      () -> assertEquals(PaymentStatus.PENDING, afterRefusal.getStatus()),
      () -> assertTrue(failed.isPresent()),
      () -> assertEquals(PaymentStatus.FAILED, failed.get().getStatus()));
  }

  @Test
  void pendingPaymentsComeOldestFirstAndOnlyThePendingOnes() {
    Payment newest = pending(3L, NOON.plusSeconds(20));
    Payment oldest = pending(1L, NOON);
    Payment middle = pending(2L, NOON.plusSeconds(10));
    repository.insert(payment(4L, 7L, PaymentStatus.SUCCESS));
    Payment completed = pending(6L, NOON.minusSeconds(5));
    repository.complete(completed.getId(), PaymentStatus.FAILED, LATER);

    List<String> ids = repository.findPending(10).stream().map(Payment::getId).toList();

    assertAll(
      () -> assertEquals(List.of(oldest.getId(), middle.getId(), newest.getId()), ids),
      () -> assertEquals(List.of(oldest.getId()),
        repository.findPending(1).stream().map(Payment::getId).toList()));
  }

  @Test
  void theOutboxHoldsOnlyCompletedPaymentsWhoseEventIsNotSent() {
    Payment stillPending = pending(1L, NOON);
    Payment completed = pending(2L, NOON.plusSeconds(1));
    repository.complete(completed.getId(), PaymentStatus.SUCCESS, LATER);
    Payment older = pending(3L, NOON.minusSeconds(30));
    repository.complete(older.getId(), PaymentStatus.FAILED, LATER);
    // A payment of the time before the outbox: it has no flag and is never sent again.
    Payment legacy = repository.insert(payment(4L, 7L, PaymentStatus.SUCCESS));

    List<String> ids = repository.findUnpublished(10).stream().map(Payment::getId).toList();

    assertAll(
      () -> assertEquals(List.of(older.getId(), completed.getId()), ids),
      () -> assertFalse(ids.contains(stillPending.getId())),
      () -> assertFalse(ids.contains(legacy.getId())),
      () -> assertNull(repository.findById(legacy.getId()).orElseThrow().getEventPublished()));
  }

  @Test
  void markingAnEventAsSentWorksOnceAndTheEventLeavesTheOutbox() {
    Payment saved = pending(1L, NOON);
    repository.complete(saved.getId(), PaymentStatus.SUCCESS, LATER);

    boolean first = repository.markPublished(saved.getId());
    boolean second = repository.markPublished(saved.getId());

    assertAll(
      () -> assertTrue(first),
      () -> assertFalse(second, "a second call changes nothing"),
      () -> assertTrue(repository.findUnpublished(10).isEmpty()),
      () -> assertEquals(Boolean.TRUE,
        repository.findById(saved.getId()).orElseThrow().getEventPublished()));
  }

  @Test
  void theOutboxQueryUsesThePartialIndex() {
    pending(1L, NOON);
    Payment saved = pending(2L, NOON.plusSeconds(1));
    repository.complete(saved.getId(), PaymentStatus.SUCCESS, LATER);
    Document explain = mongo.getDb().runCommand(new Document("explain",
      new Document("find", "payments")
        .append("filter", new Document("event_published", false)
          .append("status", new Document("$ne", "PENDING")))
        .append("sort", new Document("timestamp", 1)))
      .append("verbosity", "queryPlanner"));

    assertTrue(explain.toJson().contains("idx_payments_unpublished"), explain::toJson);
  }
}
