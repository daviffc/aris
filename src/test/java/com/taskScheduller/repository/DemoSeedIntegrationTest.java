package com.taskScheduller.repository;

import com.taskScheduller.domain.Step;
import com.taskScheduller.domain.Workflow;
import com.taskScheduller.domain.enums.ActionType;
import com.taskScheduller.domain.enums.TriggerType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class DemoSeedIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("aris_demo")
                    .withUsername("aris_demo")
                    .withPassword("test_password");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/demo");
    }

    @Autowired
    private WorkflowRepository workflowRepository;

    @Test
    void shouldLoadSeededDemoWorkflow() {
        Workflow workflow = workflowRepository.findById("00000000-0000-4000-8000-000000000001").orElseThrow();

        assertEquals("demo-hello", workflow.getName());
        assertEquals(TriggerType.MANUAL, workflow.getTrigger().getType());

        List<Step> steps = workflow.getSteps();
        assertEquals(2, steps.size());
        assertEquals("greet", steps.get(0).getName());
        assertEquals(ActionType.LOG_MESSAGE, steps.get(1).getActionType());
        assertEquals("Demo workflow finished", steps.get(1).getConfig().get("message"));
    }
}
