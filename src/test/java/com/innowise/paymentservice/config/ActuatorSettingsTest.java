package com.innowise.paymentservice.config;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.ClassPathResource;

/**
 * Checks the Actuator settings of {@code application.yml} without starting Spring. A wrong name
 * of a property is not an error for Spring Boot: it is ignored, and the probes would silently
 * show more, or less, than they should. The behavior of the probes is tested in
 * {@code ActuatorProbesIntegrationTest}.
 */
class ActuatorSettingsTest {

  private static final String FILE = "application.yml";

  @Test
  void onlyTheHealthEndpointIsExposedWithoutDetails() {
    PropertySourcesPropertyResolver resolver = resolver();

    assertAll(
      () -> assertEquals("health",
        resolver.getProperty("management.endpoints.web.exposure.include")),
      () -> assertEquals("never",
        resolver.getProperty("management.endpoint.health.show-details")),
      () -> assertEquals("true",
        resolver.getProperty("management.endpoint.health.probes.enabled")));
  }

  @Test
  void livenessNeverDependsOnAStoreAndReadinessOnlyOnTheOwnStore() {
    PropertySourcesPropertyResolver resolver = resolver();
    String readiness = resolver.getProperty("management.endpoint.health.group.readiness.include");

    assertAll(
      () -> assertEquals("livenessState",
        resolver.getProperty("management.endpoint.health.group.liveness.include")),
      () -> assertEquals("readinessState,mongo", readiness),
      () -> assertFalse(readiness.contains("redis") || readiness.contains("kafka")));
  }

  @Test
  void theProbesUseTheApplicationPort() {
    Set<String> keys = keys();

    assertFalse(keys.stream().anyMatch(key -> key.startsWith("management.server")),
      keys::toString);
  }

  private static PropertySourcesPropertyResolver resolver() {
    MutablePropertySources sources = new MutablePropertySources();
    for (PropertySource<?> source : load()) {
      sources.addLast(source);
    }
    return new PropertySourcesPropertyResolver(sources);
  }

  private static Set<String> keys() {
    Set<String> keys = new TreeSet<>();
    for (PropertySource<?> source : load()) {
      keys.addAll(List.of(((EnumerablePropertySource<?>) source).getPropertyNames()));
    }
    return keys;
  }

  private static List<PropertySource<?>> load() {
    try {
      return new YamlPropertySourceLoader().load(FILE, new ClassPathResource(FILE));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
