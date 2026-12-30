package com.taskScheduller.bootstrap;

import com.taskScheduller.config.SchedulerProperties;
import com.taskScheduller.engine.WorkflowScheduller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/**
 * Starts polling for due scheduled runs once the application is up. Nothing has to be loaded
 * into memory first: the schedule lives in the {@code workflows} table.
 */
@Component
public class WorkflowStartupRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(WorkflowStartupRunner.class);

    private final WorkflowScheduller scheduler;
    private final SchedulerProperties properties;

    public WorkflowStartupRunner(WorkflowScheduller scheduler, SchedulerProperties properties) {
        this.scheduler = scheduler;
        this.properties = properties;
    }

    @Override
    public void run(String... args) {
        if (!properties.enabled()) {
            log.info("Scheduler disabled (aris.scheduler.enabled=false); this instance only serves the API");
            return;
        }

        scheduler.start();

        log.info("Scheduler {} started: polling every {}, lease {}, up to {} concurrent runs",
                properties.instanceId(), properties.pollInterval(), properties.lease(),
                properties.maxConcurrentRuns());
    }
}
