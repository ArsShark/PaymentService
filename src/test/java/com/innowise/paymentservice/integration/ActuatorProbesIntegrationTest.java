package com.innowise.paymentservice.integration;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * Tests the probes of Kubernetes on the whole application: the two paths answer without a token
 * and without details, they tell a failing application from a healthy one, and nothing else of
 * Actuator is reachable.
 *
 * <p>The application state is shared by all tests of the context, so every test puts it back in
 * {@link #acceptTrafficAgain()}. The state is changed with the same event that the application
 * itself publishes, which is what the probes read.
 *
 * <p>A store that stops answering is not tested here: the health check of a store has no
 * timeout of its own, so a paused container would block the request of the test for as long as
 * the connection hangs. In the cluster the timeout of the probe ends such a call (see the
 * README).
 */
class ActuatorProbesIntegrationTest extends AbstractIntegrationTest {

  private static final String LIVENESS = "/actuator/health/liveness";
  private static final String READINESS = "/actuator/health/readiness";

  @Autowired
  private ApplicationContext context;

  @Autowired
  private WebApplicationContext webContext;

  private MockMvc anonymous;

  @BeforeEach
  void buildAnonymousMockMvc() {
    anonymous = MockMvcBuilders.webAppContextSetup(webContext).apply(springSecurity()).build();
  }

  /** The state belongs to the shared context: a test must never leave it broken. */
  @AfterEach
  void acceptTrafficAgain() {
    AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC);
    AvailabilityChangeEvent.publish(context, LivenessState.CORRECT);
  }

  @ParameterizedTest
  @ValueSource(strings = {LIVENESS, READINESS})
  void aProbeAnswersUpWithoutATokenAndWithoutDetails(String path) throws Exception {
    anonymous.perform(get(path))
      .andExpectAll(
        status().isOk(),
        jsonPath("$.status").value("UP"),
        jsonPath("$.*", hasSize(1)));
  }

  @Test
  void readinessRefusesTrafficWhileLivenessStaysUp() throws Exception {
    AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);

    anonymous.perform(get(READINESS))
      .andExpectAll(
        status().isServiceUnavailable(),
        jsonPath("$.status").value("OUT_OF_SERVICE"));
    anonymous.perform(get(LIVENESS))
      .andExpectAll(status().isOk(), jsonPath("$.status").value("UP"));
  }

  @Test
  void aBrokenApplicationFailsLivenessWhileReadinessIsNotAffected() throws Exception {
    AvailabilityChangeEvent.publish(context, LivenessState.BROKEN);

    anonymous.perform(get(LIVENESS))
      .andExpectAll(status().isServiceUnavailable(), jsonPath("$.status").value("DOWN"));
    anonymous.perform(get(READINESS))
      .andExpectAll(status().isOk(), jsonPath("$.status").value("UP"));
  }

  /**
   * Anonymous callers get the 401 of the closed chain, authenticated ones the 403: the same as
   * for any unknown path.
   */
  @ParameterizedTest
  @ValueSource(strings = {"/actuator", "/actuator/health", "/actuator/health/db",
    "/actuator/info", "/actuator/env", "/actuator/metrics", "/actuator/loggers",
    "/actuator/heapdump"})
  void everyOtherPathOfActuatorIsClosed(String path) throws Exception {
    anonymous.perform(get(path))
      .andExpectAll(
        status().isUnauthorized(),
        jsonPath("$.detail").value("Authentication is required"));
    anonymous.perform(get(path).with(user("someone")))
      .andExpectAll(
        status().isForbidden(),
        jsonPath("$.detail").value("Access is denied"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
  void onlyGetIsOpenOnTheProbePaths(String method) throws Exception {
    for (String path : List.of(LIVENESS, READINESS)) {
      anonymous.perform(request(HttpMethod.valueOf(method), path))
        .andExpectAll(
          status().isUnauthorized(),
          jsonPath("$.detail").value("Authentication is required"));
    }
  }
}
