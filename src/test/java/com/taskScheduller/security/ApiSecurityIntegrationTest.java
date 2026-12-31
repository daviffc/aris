package com.taskScheduller.security;

import com.taskScheduller.repository.WorkflowRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Runs the real security filter chain, controllers and PostgreSQL. Each role is checked on the
 * routes it may call and, more importantly, on the ones it may not.
 *
 * <p>{@code @AutoConfigureObservability} turns on the Prometheus registry and tracing, which Spring
 * Boot switches off in tests by default, so the actuator routes behave as in production.
 */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
class ApiSecurityIntegrationTest {

    private static final String READER_KEY = "reader-key-for-integration-tests";
    private static final String OPERATOR_KEY = "operator-key-for-integration-tests";
    private static final String ADMIN_KEY = "admin-key-for-integration-tests";

    private static final String DEMO_WORKFLOW = "/workflows/00000000-0000-4000-8000-000000000001";

    private static final String NEW_WORKFLOW = """
            {
              "name": "security-test",
              "triggerType": "MANUAL",
              "steps": [
                {
                  "name": "log",
                  "actionType": "LOG_MESSAGE",
                  "config": { "message": "hello" },
                  "maxRetries": 0,
                  "retryBackoffMillis": 0
                }
              ]
            }
            """;

    @Container
    static final PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("aris_security")
                    .withUsername("aris_security")
                    .withPassword("test_password");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/demo");
        registry.add("aris.scheduler.enabled", () -> "false");
        registry.add("aris.security.api-keys", () ->
                "dashboard:READER:" + ApiKeyRegistryTest.sha256Hex(READER_KEY)
                        + ",runner:OPERATOR:" + ApiKeyRegistryTest.sha256Hex(OPERATOR_KEY)
                        + ",admin:ADMIN:" + ApiKeyRegistryTest.sha256Hex(ADMIN_KEY));
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private WorkflowRepository workflowRepository;

    @Test
    void buildInfoIsPublic() throws Exception {
        mvc.perform(get("/build-info"))
                .andExpect(status().isOk());
    }

    @Test
    void requestWithoutKeyIsUnauthorized() throws Exception {
        expectUnauthorized(mvc.perform(get("/workflows")));
        expectUnauthorized(mvc.perform(post(DEMO_WORKFLOW + "/executions")));
        expectUnauthorized(mvc.perform(createWorkflow()));
    }

    @Test
    void unknownKeyIsUnauthorized() throws Exception {
        expectUnauthorized(mvc.perform(get("/workflows").header(ApiKeyAuthenticationFilter.HEADER, "guessed-key")));
    }

    @Test
    void readerReadsButCannotTriggerOrCreate() throws Exception {
        int workflowsBefore = workflowRepository.findAll().size();

        mvc.perform(get("/workflows").header(ApiKeyAuthenticationFilter.HEADER, READER_KEY))
                .andExpect(status().isOk());
        mvc.perform(get(DEMO_WORKFLOW).header(ApiKeyAuthenticationFilter.HEADER, READER_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("demo-hello"));

        expectForbidden(mvc.perform(post(DEMO_WORKFLOW + "/executions")
                .header(ApiKeyAuthenticationFilter.HEADER, READER_KEY)));
        expectForbidden(mvc.perform(createWorkflow().header(ApiKeyAuthenticationFilter.HEADER, READER_KEY)));

        assertThat(workflowRepository.findAll()).hasSize(workflowsBefore);
    }

    @Test
    void operatorTriggersButCannotCreate() throws Exception {
        int workflowsBefore = workflowRepository.findAll().size();

        mvc.perform(post(DEMO_WORKFLOW + "/executions").header(ApiKeyAuthenticationFilter.HEADER, OPERATOR_KEY))
                .andExpect(status().isAccepted());

        expectForbidden(mvc.perform(createWorkflow().header(ApiKeyAuthenticationFilter.HEADER, OPERATOR_KEY)));

        assertThat(workflowRepository.findAll()).hasSize(workflowsBefore);
    }

    @Test
    void adminCreatesWorkflowsAndKeepsLowerRoles() throws Exception {
        mvc.perform(createWorkflow().header(ApiKeyAuthenticationFilter.HEADER, ADMIN_KEY))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("security-test"));
        mvc.perform(get("/workflows").header(ApiKeyAuthenticationFilter.HEADER, ADMIN_KEY))
                .andExpect(status().isOk());
    }

    @Test
    void routesThatAreNotListedAreDeniedEvenForAdmin() throws Exception {
        expectForbidden(mvc.perform(delete(DEMO_WORKFLOW).header(ApiKeyAuthenticationFilter.HEADER, ADMIN_KEY)));
        expectUnauthorized(mvc.perform(delete(DEMO_WORKFLOW)));
    }

    @Test
    void healthAndProbesArePublic_andShowNoDetails() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components.db.status").value("UP"))
                .andExpect(jsonPath("$.components.db.details").doesNotExist());
        mvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk());
    }

    @Test
    void metricsNeedAKey_andExposeExecutionTimers() throws Exception {
        expectUnauthorized(mvc.perform(get("/actuator/prometheus")));

        mvc.perform(post(DEMO_WORKFLOW + "/executions").header(ApiKeyAuthenticationFilter.HEADER, OPERATOR_KEY))
                .andExpect(status().isAccepted());

        // The run is asynchronous: scrape until its timer shows up, as Prometheus would.
        String scrape = "";
        for (int i = 0; i < 50 && !scrape.contains("aris_execution_seconds_count"); i++) {
            Thread.sleep(200);
            scrape = mvc.perform(get("/actuator/prometheus").header(ApiKeyAuthenticationFilter.HEADER, READER_KEY))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
        }

        assertThat(scrape).contains("aris_execution_seconds_count");
        assertThat(scrape).contains("aris_step_seconds_count");
        assertThat(scrape).doesNotContain("aris_execution_id");
    }

    @Test
    void otherActuatorEndpointsAreDenied() throws Exception {
        expectForbidden(mvc.perform(get("/actuator/env").header(ApiKeyAuthenticationFilter.HEADER, ADMIN_KEY)));
        expectUnauthorized(mvc.perform(get("/actuator/env")));
    }

    private static MockHttpServletRequestBuilder createWorkflow() {
        return post("/workflows").contentType(MediaType.APPLICATION_JSON).content(NEW_WORKFLOW);
    }

    private static void expectUnauthorized(ResultActions result) throws Exception {
        result.andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value(JsonSecurityErrorHandler.UNAUTHENTICATED));
    }

    private static void expectForbidden(ResultActions result) throws Exception {
        result.andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(JsonSecurityErrorHandler.FORBIDDEN));
    }
}
