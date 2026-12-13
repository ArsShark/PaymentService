package com.innowise.paymentservice.messaging;

import com.innowise.paymentservice.dto.event.PaymentEvent;
import com.innowise.paymentservice.entity.Payment;
import com.innowise.paymentservice.mapper.PaymentEventMapper;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

/**
 * Sends the event {@code PAYMENT_COMPLETED} of a completed payment to Kafka.
 *
 * <p>Saving a payment and sending its event are two steps in two systems, and nothing makes them
 * one. The service does not try: the payment document carries the flag of the outbox
 * ({@code event_published}), and the relay ({@code PaymentProcessor#publishCompleted}) sends
 * every event again until this class says that the broker confirmed it. So {@link #deliver}
 * waits for the confirmation and tells the caller whether it came; it never throws.
 */
@Component
public class PaymentEventPublisher {

  private static final Logger LOGGER = LoggerFactory.getLogger(PaymentEventPublisher.class);

  /** How long {@link #deliver} waits for the confirmation of the broker. */
  static final long CONFIRMATION_WAIT_SECONDS = 10;

  /** Said when the confirmation did not come: the event is sent again by the relay. */
  private static final String NOT_DELIVERED =
    "Event of payment {} of order {} not confirmed ({}), it will be sent again";

  private final KafkaTemplate<String, PaymentEvent> kafkaTemplate;
  private final PaymentEventMapper eventMapper;

  public PaymentEventPublisher(KafkaTemplate<String, PaymentEvent> kafkaTemplate,
    PaymentEventMapper eventMapper) {
    this.kafkaTemplate = kafkaTemplate;
    this.eventMapper = eventMapper;
  }

  /**
   * Sends the event of a completed payment and waits for the broker to confirm it. This is the
   * send of the outbox relay: the caller marks the event as sent only when this returns
   * {@code true}, so an event that is not confirmed is sent again on the next round (the Order
   * Service reads an event twice without harm). It never throws.
   *
   * <p>The wait is bounded ({@value #CONFIRMATION_WAIT_SECONDS} seconds). A confirmation that
   * comes after the wait is not seen, so such an event may be sent twice. Only the class of the
   * root cause is logged, never its message: it can hold the address of the broker.
   *
   * @param payment a completed payment (it has an id and a final status)
   * @return {@code true} if the broker confirmed the record
   */
  public boolean deliver(Payment payment) {
    try {
      PaymentEvent event = eventMapper.toEvent(payment);
      SendResult<String, PaymentEvent> result = kafkaTemplate
        .send(KafkaTopics.PAYMENT_EVENTS, String.valueOf(payment.getOrderId()), event)
        .get(CONFIRMATION_WAIT_SECONDS, TimeUnit.SECONDS);
      LOGGER.info("Delivered {} of payment {} to partition {} at offset {}",
        PaymentEvent.PAYMENT_COMPLETED, payment.getId(),
        result.getRecordMetadata().partition(), result.getRecordMetadata().offset());
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      logNotDelivered(payment, e);
      return false;
    } catch (ExecutionException | TimeoutException | RuntimeException e) {
      logNotDelivered(payment, e);
      return false;
    }
  }

  private static void logNotDelivered(Payment payment, Throwable error) {
    LOGGER.warn(NOT_DELIVERED, payment.getId(), payment.getOrderId(),
      NestedExceptionUtils.getMostSpecificCause(error).getClass().getSimpleName());
  }
}
