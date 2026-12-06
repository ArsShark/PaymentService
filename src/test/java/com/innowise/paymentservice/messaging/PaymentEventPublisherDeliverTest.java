package com.innowise.paymentservice.messaging;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.innowise.paymentservice.TestPayments;
import com.innowise.paymentservice.dto.event.PaymentEvent;
import com.innowise.paymentservice.entity.Payment;
import com.innowise.paymentservice.entity.PaymentStatus;
import com.innowise.paymentservice.mapper.PaymentEventMapperImpl;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.KafkaException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

/**
 * Unit tests of {@link PaymentEventPublisher#deliver}: the send of the outbox relay that waits for
 * the confirmation of the broker. Only a confirmed record is {@code true}; nothing that goes
 * wrong reaches the caller as an exception, so one broken event cannot stop the timer.
 */
@ExtendWith(MockitoExtension.class)
class PaymentEventPublisherDeliverTest {

  private static final Payment PAYMENT = TestPayments.saved("65f0c0ffee0123456789abcd", 5L, 7L,
    PaymentStatus.SUCCESS, Instant.parse("2026-11-16T10:00:00.123Z"), "24.00");

  @Mock
  private KafkaTemplate<String, PaymentEvent> kafkaTemplate;

  private PaymentEventPublisher publisher;

  @BeforeEach
  void createPublisher() {
    publisher = new PaymentEventPublisher(kafkaTemplate, new PaymentEventMapperImpl());
  }

  @SuppressWarnings("unchecked")
  private static SendResult<String, PaymentEvent> acknowledged() {
    SendResult<String, PaymentEvent> result = mock(SendResult.class);
    when(result.getRecordMetadata()).thenReturn(mock(RecordMetadata.class));
    return result;
  }

  @Test
  void aConfirmedRecordIsDelivered() {
    // Built before the outer stubbing: Mockito does not allow stubbing a mock inside the
    // arguments of another "when".
    SendResult<String, PaymentEvent> answer = acknowledged();
    when(kafkaTemplate.send(anyString(), anyString(), any(PaymentEvent.class)))
      .thenReturn(CompletableFuture.completedFuture(answer));

    assertTrue(publisher.deliver(PAYMENT));
  }

  @Test
  void aRefusalOfTheBrokerIsNotDeliveredAndIsNotThrown() {
    when(kafkaTemplate.send(anyString(), anyString(), any(PaymentEvent.class)))
      .thenReturn(CompletableFuture.failedFuture(new KafkaException("broker 10.0.0.5 is down")));

    assertFalse(publisher.deliver(PAYMENT));
  }

  @Test
  void aConfirmationThatDoesNotComeInTimeIsNotDelivered() {
    CompletableFuture<SendResult<String, PaymentEvent>> slow = new CompletableFuture<>() {
      @Override
      public SendResult<String, PaymentEvent> get(long timeout, TimeUnit unit)
        throws TimeoutException {
        throw new TimeoutException();
      }
    };
    when(kafkaTemplate.send(anyString(), anyString(), any(PaymentEvent.class))).thenReturn(slow);

    assertFalse(publisher.deliver(PAYMENT));
  }

  @Test
  void anInterruptedWaitIsNotDeliveredAndKeepsTheInterruptFlag() {
    CompletableFuture<SendResult<String, PaymentEvent>> interrupted = new CompletableFuture<>() {
      @Override
      public SendResult<String, PaymentEvent> get(long timeout, TimeUnit unit)
        throws InterruptedException, ExecutionException, TimeoutException {
        throw new InterruptedException();
      }
    };
    when(kafkaTemplate.send(anyString(), anyString(), any(PaymentEvent.class)))
      .thenReturn(interrupted);

    boolean delivered = publisher.deliver(PAYMENT);
    // Read and clear the flag, so that it does not leak into the next test of this thread.
    boolean flag = Thread.interrupted();

    assertAll(
      () -> assertFalse(delivered),
      () -> assertTrue(flag));
  }

  @Test
  void aSendThatThrowsIsNotDelivered() {
    when(kafkaTemplate.send(anyString(), anyString(), any(PaymentEvent.class)))
      .thenThrow(new IllegalStateException("producer is closed"));

    assertFalse(publisher.deliver(PAYMENT));
  }
}
