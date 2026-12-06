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
 * Sends the event {@code PAYMENT_COMPLETED} of a saved payment to Kafka.
 *
 * <p>Saving the payment and sending its event are two steps in two systems and nothing makes them
 * one: MongoDB has no transaction here and Kafka cannot take part in one with it. The rule of
 * this class is that a payment is never undone because its event could not be sent. So
 * {@link #publish(Payment)} never throws, and a lost event is an ERROR in the log with the ids,
 * which is enough to repair the order by hand. The event can be lost if Kafka is unreachable
 * when the first record is sent (the send gives up after {@code max.block.ms}) or stays
 * unreachable for longer than {@code delivery.timeout.ms}, or if the application stops before
 * the producer has sent the record.
 *
 * <p>The send is asynchronous: the HTTP thread waits only for the metadata of the topic (at most
 * {@code max.block.ms}), never for the delivery. The outcome is logged by the callback, on the
 * thread of the producer.
 */
@Component
public class PaymentEventPublisher {

  private static final Logger LOGGER = LoggerFactory.getLogger(PaymentEventPublisher.class);

  /** Said when the payment is saved but its event is not: the order is not told about it. */
  private static final String LOST_EVENT =
    "Event of payment {} of order {} NOT published ({}), the Order Service was not told";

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
   * Sends the event of a payment that has been saved. The key is the order id, so all events of
   * one order go to one partition and are read in the order they were sent.
   *
   * @param payment a saved payment (it has an id)
   */
  public void publish(Payment payment) {
    try {
      PaymentEvent event = eventMapper.toEvent(payment);
      kafkaTemplate.send(KafkaTopics.PAYMENT_EVENTS, String.valueOf(payment.getOrderId()), event)
        .whenComplete((result, error) -> {
          if (error != null) {
            logLost(payment, error);
          } else {
            LOGGER.info("Published {} of payment {} to partition {} at offset {}",
              PaymentEvent.PAYMENT_COMPLETED, payment.getId(),
              result.getRecordMetadata().partition(), result.getRecordMetadata().offset());
          }
        });
    } catch (RuntimeException e) {
      logLost(payment, e);
    }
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

  /**
   * Logs a lost event. Only the class of the root cause is logged, never its message: the
   * message of a Kafka error can hold the address of the broker.
   */
  private static void logLost(Payment payment, Throwable error) {
    LOGGER.error(LOST_EVENT, payment.getId(), payment.getOrderId(),
      NestedExceptionUtils.getMostSpecificCause(error).getClass().getSimpleName());
  }
}
