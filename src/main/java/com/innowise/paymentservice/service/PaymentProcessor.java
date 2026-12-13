package com.innowise.paymentservice.service;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * The two background steps of a payment, after the request that accepted it has been answered.
 *
 * <ol>
 *   <li>{@link #processPending}: a pending payment gets its final status from the random number
 *       service (an even number is {@code SUCCESS}, an odd one {@code FAILED});
 *   <li>{@link #publishCompleted}: the event of a completed payment is sent to the Order Service
 *       and marked as sent (the outbox relay).
 * </ol>
 *
 * <p>Both steps keep their state in the payment document itself, so a crash at any point loses
 * nothing: a payment that is still {@code PENDING} is taken again, and an event that is not marked
 * as sent is sent again (at-least-once; the Order Service ignores a repeated event). The status
 * and the flag of the event change in one update of one document, so there is no moment in which
 * a payment is completed and its event is forgotten.
 *
 * <p>A trouble of the random number service is not a declined payment: the payment stays
 * {@code PENDING} and is tried again, so the order is not moved to {@code PAYMENT_FAILED} by an
 * outage of a service that has nothing to do with the order. There is no {@code @Transactional}
 * on purpose (see {@link PaymentService}).
 */
@Service
public class PaymentProcessor {

  private static final Logger LOGGER = LoggerFactory.getLogger(PaymentProcessor.class);

  private final PaymentRepository paymentRepository;
  private final RandomNumberClient randomNumberClient;
  private final PaymentEventPublisher eventPublisher;
  private final Clock clock;

  public PaymentProcessor(PaymentRepository paymentRepository,
    RandomNumberClient randomNumberClient, PaymentEventPublisher eventPublisher, Clock clock) {
    this.paymentRepository = paymentRepository;
    this.randomNumberClient = randomNumberClient;
    this.eventPublisher = eventPublisher;
    this.clock = clock;
  }

  /**
   * Completes the oldest pending payments. The first trouble of the random number service ends
   * the round: the service is probably down, and asking for every payment would only wait for
   * a timeout each time.
   *
   * @param limit how many payments at most
   * @return how many payments were completed by this call
   */
  public int processPending(int limit) {
    int completed = 0;
    for (Payment payment : paymentRepository.findPending(limit)) {
      PaymentStatus status;
      try {
        status = randomNumberClient.nextNumber() % 2 == 0
          ? PaymentStatus.SUCCESS : PaymentStatus.FAILED;
      } catch (RandomNumberTimeoutException | RandomNumberUnavailableException e) {
        LOGGER.warn("The random number service did not help ({}): payment {} stays pending",
          e.getClass().getSimpleName(), payment.getId());
        break;
      }
      if (complete(payment, status)) {
        completed++;
      }
    }
    return completed;
  }

  /**
   * Sends the events of the oldest completed payments. The first event that is not confirmed
   * ends the round (the broker is probably down), so the order of the events of one order is
   * kept.
   *
   * @param limit how many payments at most
   * @return how many events were sent and marked by this call
   */
  public int publishCompleted(int limit) {
    int published = 0;
    for (Payment payment : paymentRepository.findUnpublished(limit)) {
      if (!eventPublisher.deliver(payment)) {
        break;
      }
      if (paymentRepository.markPublished(payment.getId())) {
        published++;
      }
    }
    return published;
  }

  /**
   * Gives one payment its status. A {@code SUCCESS} for an order that another payment has paid
   * in the meantime is refused by the unique index; this payment is then {@code FAILED} (the
   * order is paid, this one moved no money that counts).
   */
  private boolean complete(Payment payment, PaymentStatus status) {
    Instant now = Instant.now(clock);
    try {
      return paymentRepository.complete(payment.getId(), status, now).map(done -> {
        LOGGER.info("Payment {} of order {} is {}", done.getId(), done.getOrderId(),
          done.getStatus());
        return true;
      }).orElse(false);
    } catch (DuplicateKeyException e) {
      if (!ViolatedIndex.UNIQUE_ORDER_SUCCESS.equals(ViolatedIndex.nameOf(e))) {
        throw e;
      }
      LOGGER.info("Order {} was paid by another payment: payment {} is FAILED",
        payment.getOrderId(), payment.getId());
      return paymentRepository.complete(payment.getId(), PaymentStatus.FAILED, now).isPresent();
    }
  }
}
