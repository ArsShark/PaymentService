package com.innowise.paymentservice.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Switches the scheduler on for the background steps of a payment ({@code PaymentJobs}). The
 * property {@code app.jobs.enabled} (default {@code true}) switches them off: the integration
 * tests do that and call the steps themselves, so no test depends on the speed of a timer.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "app.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class JobsConfig {
}
