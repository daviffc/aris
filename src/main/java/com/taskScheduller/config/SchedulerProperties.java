package com.taskScheduller.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.InetAddress;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * Settings of the scheduler that claims due runs from PostgreSQL ({@code aris.scheduler.*}).
 *
 * @param enabled           whether this instance claims scheduled runs at all
 * @param pollInterval      pause between two polls for due runs
 * @param lease             how long a claimed run belongs to this instance without a heartbeat
 * @param heartbeatInterval how often this instance renews the leases of its runs; shorter than the lease
 * @param maxConcurrentRuns scheduled runs this instance executes at the same time
 * @param maxRunAttempts    how many times a scheduled run may be claimed in total; when its owner stops
 *                          renewing the lease, another instance runs it again until this many attempts
 *                          were made, and then marks it {@code FAILED}
 * @param instanceId        owner written on claimed runs; defaults to the host name plus a random suffix,
 *                          so a restarted process never renews the leases of its previous life
 */
@ConfigurationProperties(prefix = "aris.scheduler")
public record SchedulerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("1s") Duration pollInterval,
        @DefaultValue("30s") Duration lease,
        @DefaultValue("10s") Duration heartbeatInterval,
        @DefaultValue("4") int maxConcurrentRuns,
        @DefaultValue("3") int maxRunAttempts,
        String instanceId
) {

    private static final int MAX_INSTANCE_ID_LENGTH = 100;

    public SchedulerProperties {
        requirePositive(pollInterval, "aris.scheduler.poll-interval");
        requirePositive(lease, "aris.scheduler.lease");
        requirePositive(heartbeatInterval, "aris.scheduler.heartbeat-interval");

        if (heartbeatInterval.compareTo(lease) >= 0) {
            throw new IllegalArgumentException(
                    "aris.scheduler.heartbeat-interval must be shorter than aris.scheduler.lease");
        }

        if (maxConcurrentRuns <= 0) {
            throw new IllegalArgumentException("aris.scheduler.max-concurrent-runs must be positive");
        }

        if (maxRunAttempts <= 0) {
            throw new IllegalArgumentException("aris.scheduler.max-run-attempts must be positive");
        }

        if (instanceId == null || instanceId.isBlank()) {
            instanceId = defaultInstanceId();
        }

        if (instanceId.length() > MAX_INSTANCE_ID_LENGTH) {
            throw new IllegalArgumentException(
                    "aris.scheduler.instance-id must have at most " + MAX_INSTANCE_ID_LENGTH + " characters");
        }
    }

    private static void requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name + " must not be null");

        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }

    private static String defaultInstanceId() {
        String host;

        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "aris";
        }

        if (host.length() > 60) {
            host = host.substring(0, 60);
        }

        return host + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
