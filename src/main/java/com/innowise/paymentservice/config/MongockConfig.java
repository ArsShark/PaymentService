package com.innowise.paymentservice.config;

import io.mongock.runner.springboot.EnableMongock;
import org.springframework.context.annotation.Configuration;

/**
 * Switches Mongock on: it applies the change units of the package {@code migration} to the
 * database of the application when the application starts (see {@code mongock} in
 * {@code application.yml}).
 *
 * <p>This is a class of its own and not an annotation on the application class on purpose: every
 * {@code @WebMvcTest} slice uses the application class as its configuration, so
 * {@code @EnableMongock} there would pull the Mongock runner (which needs a MongoDB) into slices
 * that have none. Slices do not scan a plain {@code @Configuration} class.
 *
 * <p>Mongock keeps its history in the collections {@code mongockChangeLog} and
 * {@code mongockLock} of the same database. The runner is an {@code ApplicationRunner}: it runs
 * after the context is built and a failure stops the start, and the readiness probe of
 * Kubernetes (JACAG-29) stays "refusing traffic" until the migration is done.
 */
@Configuration
@EnableMongock
public class MongockConfig {
}
