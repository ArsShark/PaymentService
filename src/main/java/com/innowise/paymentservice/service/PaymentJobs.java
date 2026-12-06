package com.innowise.paymentservice.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The timers of the background steps of a payment. Each step runs again a fixed time after the
 * previous run has ended ({@code fixedDelay}), so a slow step never overlaps with itself, and the
 * two steps have a thread each ({@code spring.task.scheduling.pool.size}), so a random number
 * service that is slow does not hold back the events.
 *
 * <p>A failure of a step is logged with its class only and the timer goes on: the next round
 * tries again, and the payments keep their state in MongoDB.
 */
@Component
@ConditionalOnProperty(name = "app.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class PaymentJobs {

  /** How many payments one round handles. */
  static final int BATCH_SIZE = 20;

  private static final Logger LOGGER = LoggerFactory.getLogger(PaymentJobs.class);

  private final PaymentProcessor processor;

  public PaymentJobs(PaymentProcessor processor) {
    this.processor = processor;
  }

  /** Completes the pending payments. */
  @Scheduled(fixedDelayString = "${app.jobs.interval-millis:1000}")
  public void processPending() {
    try {
      processor.processPending(BATCH_SIZE);
    } catch (RuntimeException e) {
      LOGGER.error("Completing the pending payments failed: {}", e.getClass().getSimpleName());
    }
  }

  /** Sends the events of the completed payments. */
  @Scheduled(fixedDelayString = "${app.jobs.interval-millis:1000}")
  public void publishCompleted() {
    try {
      processor.publishCompleted(BATCH_SIZE);
    } catch (RuntimeException e) {
      LOGGER.error("Sending the events of the payments failed: {}", e.getClass().getSimpleName());
    }
  }
}
