package com.taskScheduller.domain;

import com.taskScheduller.domain.enums.TriggerType;
import org.springframework.scheduling.support.CronExpression;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;

/**
 * When a workflow runs. A {@link TriggerType#CRON} trigger has exactly one schedule: either a fixed
 * interval in seconds, or a cron expression evaluated in a time zone. The two never mix, so the
 * database row, the API and the scheduler all agree on which one applies.
 *
 * <p>Cron expressions use Spring's six-field format (second, minute, hour, day of month, month, day of
 * week), for example {@code 0 30 9 * * MON-FRI}. Macros such as {@code @daily} are accepted too.
 */
public class Trigger {

    /** Longest cron expression stored; matches the {@code cron_expression} column. */
    public static final int MAX_CRON_EXPRESSION_LENGTH = 120;

    private final TriggerType type;
    private final long intervalSeconds;
    private final String cronExpression;
    private final ZoneId cronZone;
    private volatile Instant nextRunTime;

    private Trigger(
            TriggerType type,
            long intervalSeconds,
            String cronExpression,
            ZoneId cronZone,
            Instant nextRunTime
    ) {
        this.type = Objects.requireNonNull(type, "type must not be null");
        this.intervalSeconds = intervalSeconds;
        this.cronExpression = cronExpression;
        this.cronZone = cronZone;
        this.nextRunTime = nextRunTime;
    }

    /** A schedule that fires every {@code intervalSeconds}, first one interval from now. */
    public static Trigger cron(long intervalSeconds) {
        if (intervalSeconds <= 0) {
            throw new IllegalArgumentException("intervalSeconds must be positive");
        }

        return new Trigger(
                TriggerType.CRON,
                intervalSeconds,
                null,
                null,
                Instant.now().plusSeconds(intervalSeconds)
        );
    }

    /**
     * A schedule that follows a cron expression in the given time zone, first at the next matching
     * time after {@code now}.
     *
     * @throws IllegalArgumentException if the expression or the zone is invalid, or the expression
     *                                  never matches a future time
     */
    public static Trigger cronExpression(String expression, String zone, Instant now) {
        String normalized = normalizeExpression(expression);
        ZoneId zoneId = parseZone(zone);
        Instant first = nextMatch(normalized, zoneId, Objects.requireNonNull(now, "now must not be null"));

        return new Trigger(TriggerType.CRON, 0, normalized, zoneId, first);
    }

    public static Trigger manual() {
        return new Trigger(TriggerType.MANUAL, 0, null, null, null);
    }

    public static Trigger webhook() {
        return new Trigger(TriggerType.WEBHOOK, 0, null, null, null);
    }

    /** Rebuilds an interval trigger, or a non-CRON trigger, from stored values. */
    public static Trigger restore(
            TriggerType type,
            long intervalSeconds,
            Instant nextRunTime
    ) {
        return restore(type, intervalSeconds, null, null, nextRunTime);
    }

    /** Rebuilds any trigger from stored values, rejecting rows that mix or miss schedules. */
    public static Trigger restore(
            TriggerType type,
            long intervalSeconds,
            String cronExpression,
            String cronZone,
            Instant nextRunTime
    ) {
        Objects.requireNonNull(type, "type must not be null");

        if (type != TriggerType.CRON) {
            if (intervalSeconds != 0 || nextRunTime != null || cronExpression != null || cronZone != null) {
                throw new IllegalArgumentException("Invalid non-CRON trigger");
            }
            return new Trigger(type, 0, null, null, null);
        }

        if (nextRunTime == null) {
            throw new IllegalArgumentException("Invalid CRON trigger: next run time is missing");
        }

        if (cronExpression == null) {
            if (intervalSeconds <= 0 || cronZone != null) {
                throw new IllegalArgumentException("Invalid CRON trigger: interval must be positive");
            }
            return new Trigger(type, intervalSeconds, null, null, nextRunTime);
        }

        if (intervalSeconds != 0) {
            throw new IllegalArgumentException(
                    "Invalid CRON trigger: an interval and a cron expression cannot both be set");
        }

        String normalized = normalizeExpression(cronExpression);
        ZoneId zoneId = parseZone(cronZone);
        return new Trigger(type, 0, normalized, zoneId, nextRunTime);
    }

    /**
     * The first run time strictly after {@code after}: one interval later for an interval schedule,
     * the next matching time for a cron expression.
     */
    public Instant nextRunAfter(Instant after) {
        Objects.requireNonNull(after, "after must not be null");

        if (type != TriggerType.CRON) {
            throw new IllegalStateException("Only CRON triggers have a next run time");
        }

        if (cronExpression == null) {
            return after.plusSeconds(intervalSeconds);
        }

        return nextMatch(cronExpression, cronZone, after);
    }

    public void advanceNextRunTime() {
        this.nextRunTime = nextRunAfter(Instant.now());
    }

    public TriggerType getType() {
        return type;
    }

    public long getIntervalSeconds() {
        return intervalSeconds;
    }

    /** The cron expression, or {@code null} for an interval schedule and for non-CRON triggers. */
    public String getCronExpression() {
        return cronExpression;
    }

    /** The zone the cron expression is evaluated in, or {@code null} when there is no expression. */
    public ZoneId getCronZone() {
        return cronZone;
    }

    public Instant getNextRunTime() {
        return nextRunTime;
    }

    private static String normalizeExpression(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("cronExpression must not be blank");
        }

        String trimmed = expression.trim();

        if (trimmed.length() > MAX_CRON_EXPRESSION_LENGTH) {
            throw new IllegalArgumentException(
                    "cronExpression must be at most " + MAX_CRON_EXPRESSION_LENGTH + " characters");
        }

        if (!CronExpression.isValidExpression(trimmed)) {
            throw new IllegalArgumentException(
                    "Invalid cronExpression '" + trimmed + "': expected six fields "
                            + "(second minute hour day-of-month month day-of-week), e.g. '0 30 9 * * MON-FRI'");
        }

        return trimmed;
    }

    private static ZoneId parseZone(String zone) {
        if (zone == null || zone.isBlank()) {
            throw new IllegalArgumentException("cronZone must not be blank");
        }

        try {
            return ZoneId.of(zone.trim());
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("Invalid cronZone '" + zone + "'", e);
        }
    }

    private static Instant nextMatch(String expression, ZoneId zone, Instant after) {
        ZonedDateTime next = CronExpression.parse(expression).next(after.atZone(zone));

        if (next == null) {
            throw new IllegalArgumentException(
                    "cronExpression '" + expression + "' never matches a future time");
        }

        return next.toInstant();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Trigger trigger)) return false;

        return intervalSeconds == trigger.intervalSeconds
                && type == trigger.type
                && Objects.equals(cronExpression, trigger.cronExpression)
                && Objects.equals(cronZone, trigger.cronZone)
                && Objects.equals(nextRunTime, trigger.nextRunTime);
    }

    @Override
    public int hashCode() {
        return Objects.hash(type, intervalSeconds, cronExpression, cronZone, nextRunTime);
    }
}
