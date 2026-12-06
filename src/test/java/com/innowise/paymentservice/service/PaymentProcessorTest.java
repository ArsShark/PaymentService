package com.innowise.paymentservice.service;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.innowise.paymentservice.TestPayments;
import com.innowise.paymentservice.client.RandomNumberClient;
import com.innowise.paymentservice.entity.Payment;
import com.innowise.paymentservice.entity.PaymentStatus;
import com.innowise.paymentservice.exception.RandomNumberTimeoutException;
import com.innowise.paymentservice.exception.RandomNumberUnavailableException;
import com.innowise.paymentservice.exception.ViolatedIndex;
import com.innowise.paymentservice.messaging.PaymentEventPublisher;
import com.innowise.paymentservice.repository.PaymentRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

/**
 * Unit tests of {@link PaymentProcessor} with mocked collaborators and a fixed clock. The order
 * id (5), the payer (7) and the payment ids differ on purpose, so mixing them up fails a test.
 */
@ExtendWith(MockitoExtension.class)
class PaymentProcessorTest {

  private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
  private static final Instant CREATED = Instant.parse("2026-12-05T09:59:00Z");

  @Mock
  private PaymentRepository paymentRepository;

  @Mock
  private RandomNumberClient randomNumberClient;

  @Mock
  private PaymentEventPublisher eventPublisher;

  private PaymentProcessor processor;

  @BeforeEach
  void createProcessor() {
    processor = new PaymentProcessor(paymentRepository, randomNumberClient, eventPublisher,
      Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static Payment pending(String id, long orderId) {
    return TestPayments.saved(id, orderId, 7L, PaymentStatus.PENDING, CREATED, "24.00");
  }

  private static Payment done(String id, long orderId, PaymentStatus status) {
    return TestPayments.saved(id, orderId, 7L, status, CREATED, "24.00");
  }

  private static DuplicateKeyException duplicateKey(String index) {
    return new DuplicateKeyException(String.format(
      "E11000 duplicate key error collection: payment_service_db.payments index: %s dup key: { }",
      index));
  }

  // ---- processPending

  @Test
  void anEvenNumberCompletesThePaymentAsSuccessWithTheTimeOfTheClock() {
    when(paymentRepository.findPending(20)).thenReturn(List.of(pending("p1", 5L)));
    when(randomNumberClient.nextNumber()).thenReturn(42L);
    when(paymentRepository.complete("p1", PaymentStatus.SUCCESS, NOW))
      .thenReturn(Optional.of(done("p1", 5L, PaymentStatus.SUCCESS)));

    assertEquals(1, processor.processPending(20));
  }

  @Test
  void anOddNumberCompletesThePaymentAsFailed() {
    when(paymentRepository.findPending(20)).thenReturn(List.of(pending("p1", 5L)));
    when(randomNumberClient.nextNumber()).thenReturn(7L);
    when(paymentRepository.complete("p1", PaymentStatus.FAILED, NOW))
      .thenReturn(Optional.of(done("p1", 5L, PaymentStatus.FAILED)));

    assertEquals(1, processor.processPending(20));
  }

  /** A negative odd number has the remainder -1, so "odd" must not be tested as "equals 1". */
  @Test
  void aNegativeOddNumberIsFailedAndANegativeEvenNumberIsSuccess() {
    when(paymentRepository.findPending(20))
      .thenReturn(List.of(pending("p1", 5L), pending("p2", 6L)));
    when(randomNumberClient.nextNumber()).thenReturn(-3L, -4L);
    when(paymentRepository.complete(anyString(), any(), any())).thenReturn(Optional.empty());

    processor.processPending(20);

    assertAll(
      () -> verify(paymentRepository).complete("p1", PaymentStatus.FAILED, NOW),
      () -> verify(paymentRepository).complete("p2", PaymentStatus.SUCCESS, NOW));
  }

  @Test
  void aPaymentThatAnotherCallerCompletedFirstIsNotCounted() {
    when(paymentRepository.findPending(20)).thenReturn(List.of(pending("p1", 5L)));
    when(randomNumberClient.nextNumber()).thenReturn(2L);
    when(paymentRepository.complete("p1", PaymentStatus.SUCCESS, NOW))
      .thenReturn(Optional.empty());

    assertEquals(0, processor.processPending(20));
  }

  @Test
  void aTroubleOfTheRandomNumberServiceLeavesTheRestPendingAndEndsTheRound() {
    when(paymentRepository.findPending(20))
      .thenReturn(List.of(pending("p1", 5L), pending("p2", 6L)));
    when(randomNumberClient.nextNumber()).thenThrow(new RandomNumberUnavailableException());

    int completed = processor.processPending(20);

    assertAll(
      () -> assertEquals(0, completed),
      // One call only: the second payment is not tried, the service is probably down.
      () -> verify(randomNumberClient, times(1)).nextNumber(),
      () -> verify(paymentRepository, never()).complete(any(), any(), any()));
  }

  @Test
  void aTimeoutOfTheRandomNumberServiceIsTheSameAsItsAbsence() {
    when(paymentRepository.findPending(20)).thenReturn(List.of(pending("p1", 5L)));
    when(randomNumberClient.nextNumber()).thenThrow(new RandomNumberTimeoutException());

    assertAll(
      () -> assertEquals(0, processor.processPending(20)),
      () -> verify(paymentRepository, never()).complete(any(), any(), any()));
  }

  @Test
  void nothingPendingCostsNoCallToTheRandomNumberService() {
    when(paymentRepository.findPending(20)).thenReturn(List.of());

    assertAll(
      () -> assertEquals(0, processor.processPending(20)),
      () -> verifyNoInteractions(randomNumberClient));
  }

  /** The order was paid by another payment in the meantime: this one is declined. */
  @Test
  void aSuccessThatTheIndexRefusesBecomesFailed() {
    when(paymentRepository.findPending(20)).thenReturn(List.of(pending("p1", 5L)));
    when(randomNumberClient.nextNumber()).thenReturn(2L);
    when(paymentRepository.complete("p1", PaymentStatus.SUCCESS, NOW))
      .thenThrow(duplicateKey(ViolatedIndex.UNIQUE_ORDER_SUCCESS));
    when(paymentRepository.complete("p1", PaymentStatus.FAILED, NOW))
      .thenReturn(Optional.of(done("p1", 5L, PaymentStatus.FAILED)));

    assertEquals(1, processor.processPending(20));
  }

  @Test
  void anotherDuplicateKeyIsABugAndIsNotHidden() {
    DuplicateKeyException other = duplicateKey("some_other_index");
    when(paymentRepository.findPending(20)).thenReturn(List.of(pending("p1", 5L)));
    when(randomNumberClient.nextNumber()).thenReturn(2L);
    when(paymentRepository.complete("p1", PaymentStatus.SUCCESS, NOW)).thenThrow(other);

    DuplicateKeyException thrown = assertThrows(DuplicateKeyException.class,
      () -> processor.processPending(20));

    assertAll(
      () -> assertSame(other, thrown),
      () -> verify(paymentRepository, never()).complete("p1", PaymentStatus.FAILED, NOW));
  }

  // ---- publishCompleted

  @Test
  void aDeliveredEventIsMarkedAsSent() {
    Payment payment = done("p1", 5L, PaymentStatus.SUCCESS);
    when(paymentRepository.findUnpublished(20)).thenReturn(List.of(payment));
    when(eventPublisher.deliver(payment)).thenReturn(true);
    when(paymentRepository.markPublished("p1")).thenReturn(true);

    assertEquals(1, processor.publishCompleted(20));
  }

  @Test
  void anEventThatIsNotConfirmedStaysInTheOutboxAndEndsTheRound() {
    Payment first = done("p1", 5L, PaymentStatus.SUCCESS);
    Payment second = done("p2", 6L, PaymentStatus.FAILED);
    when(paymentRepository.findUnpublished(20)).thenReturn(List.of(first, second));
    when(eventPublisher.deliver(first)).thenReturn(false);

    int published = processor.publishCompleted(20);

    assertAll(
      () -> assertEquals(0, published),
      // The second event is not even tried: the broker is probably down and the order of the
      // events must not change.
      () -> verify(eventPublisher, never()).deliver(second),
      () -> verify(paymentRepository, never()).markPublished(anyString()));
  }

  @Test
  void aFlagThatAnotherInstanceAlreadySetIsNotCounted() {
    Payment payment = done("p1", 5L, PaymentStatus.SUCCESS);
    when(paymentRepository.findUnpublished(20)).thenReturn(List.of(payment));
    when(eventPublisher.deliver(payment)).thenReturn(true);
    when(paymentRepository.markPublished("p1")).thenReturn(false);

    assertEquals(0, processor.publishCompleted(20));
  }

  @Test
  void anEmptyOutboxCostsNothing() {
    when(paymentRepository.findUnpublished(20)).thenReturn(List.of());

    assertAll(
      () -> assertEquals(0, processor.publishCompleted(20)),
      () -> verifyNoInteractions(eventPublisher),
      () -> verifyNoMoreInteractions(paymentRepository));
  }
}
