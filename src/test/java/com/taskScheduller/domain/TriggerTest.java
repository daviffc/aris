package com.taskScheduller.domain;

import com.taskScheduller.domain.enums.TriggerType;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TriggerTest {

    // Thursday 2026-12-31, 09:00 in São Paulo (UTC-3, no daylight saving).
    private static final Instant THURSDAY_0900_SAO_PAULO = Instant.parse("2026-12-31T12:00:00Z");

    @Test
    void intervalScheduleMovesOneIntervalAfterTheGivenTime() {
        Trigger trigger = Trigger.restore(TriggerType.CRON, 90, THURSDAY_0900_SAO_PAULO);

        assertThat(trigger.nextRunAfter(THURSDAY_0900_SAO_PAULO))
                .isEqualTo(Instant.parse("2026-12-31T12:01:30Z"));
        assertThat(trigger.getCronExpression()).isNull();
        assertThat(trigger.getCronZone()).isNull();
    }

    @Test
    void cronExpressionIsEvaluatedInItsZone() {
        Trigger trigger = Trigger.cronExpression(
                "0 30 9 * * MON-FRI", "America/Sao_Paulo", THURSDAY_0900_SAO_PAULO);

        // 09:30 in São Paulo is 12:30 UTC, not 09:30 UTC.
        assertThat(trigger.getNextRunTime()).isEqualTo(Instant.parse("2026-12-31T12:30:00Z"));
        assertThat(trigger.getIntervalSeconds()).isZero();
        assertThat(trigger.getCronZone()).isEqualTo(ZoneId.of("America/Sao_Paulo"));
    }

    @Test
    void cronExpressionSkipsDaysThatDoNotMatch() {
        Trigger trigger = Trigger.cronExpression(
                "0 30 9 * * MON-FRI", "America/Sao_Paulo", THURSDAY_0900_SAO_PAULO);

        // Friday 2027-01-01 10:00 in São Paulo: today's slot passed, the weekend is skipped.
        Instant fridayAfterTheSlot = Instant.parse("2027-01-01T13:00:00Z");

        assertThat(trigger.nextRunAfter(fridayAfterTheSlot))
                .isEqualTo(Instant.parse("2027-01-04T12:30:00Z"));
    }

    @Test
    void cronExpressionFollowsDaylightSavingChanges() {
        Trigger trigger = Trigger.cronExpression(
                "0 30 9 * * *", "America/New_York", Instant.parse("2027-03-13T15:00:00Z"));

        // New York moves from UTC-5 to UTC-4 on 2027-03-14: 09:30 local is 13:30 UTC that day.
        assertThat(trigger.getNextRunTime()).isEqualTo(Instant.parse("2027-03-14T13:30:00Z"));
    }

    @Test
    void nextRunIsStrictlyAfterTheGivenTime() {
        Trigger trigger = Trigger.cronExpression("0 0 * * * *", "UTC", THURSDAY_0900_SAO_PAULO);

        // 12:00 UTC matches the expression itself; the next run is the following hour.
        assertThat(trigger.nextRunAfter(THURSDAY_0900_SAO_PAULO))
                .isEqualTo(Instant.parse("2026-12-31T13:00:00Z"));
    }

    @Test
    void acceptsMacrosAndTrimsTheExpression() {
        Trigger trigger = Trigger.cronExpression("  @daily ", "UTC", THURSDAY_0900_SAO_PAULO);

        assertThat(trigger.getCronExpression()).isEqualTo("@daily");
        assertThat(trigger.getNextRunTime()).isEqualTo(Instant.parse("2027-01-01T00:00:00Z"));
    }

    @Test
    void rejectsFiveFieldUnixExpressionsWithAHint() {
        assertThatThrownBy(() -> Trigger.cronExpression("30 9 * * 1-5", "UTC", THURSDAY_0900_SAO_PAULO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("six fields");
    }

    @Test
    void rejectsBlankOrTooLongExpressions() {
        assertThatThrownBy(() -> Trigger.cronExpression(" ", "UTC", THURSDAY_0900_SAO_PAULO))
                .isInstanceOf(IllegalArgumentException.class);

        String tooLong = "0 0 0 * * " + "MON,".repeat(30) + "MON";
        assertThatThrownBy(() -> Trigger.cronExpression(tooLong, "UTC", THURSDAY_0900_SAO_PAULO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most");
    }

    @Test
    void rejectsUnknownZones() {
        assertThatThrownBy(() -> Trigger.cronExpression("0 0 * * * *", "Mars/Olympus", THURSDAY_0900_SAO_PAULO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cronZone");
    }

    @Test
    void rejectsExpressionsThatNeverMatch() {
        assertThatThrownBy(() -> Trigger.cronExpression("0 0 0 30 2 *", "UTC", THURSDAY_0900_SAO_PAULO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void restoresACronExpressionTrigger() {
        Instant next = Instant.parse("2026-12-31T12:30:00Z");

        Trigger trigger = Trigger.restore(
                TriggerType.CRON, 0, "0 30 9 * * MON-FRI", "America/Sao_Paulo", next);

        assertThat(trigger).isEqualTo(Trigger.cronExpression(
                "0 30 9 * * MON-FRI", "America/Sao_Paulo", THURSDAY_0900_SAO_PAULO));
    }

    @Test
    void restoreRejectsRowsThatMixOrMissSchedules() {
        Instant next = THURSDAY_0900_SAO_PAULO;

        assertThatThrownBy(() -> Trigger.restore(TriggerType.CRON, 60, "0 0 * * * *", "UTC", next))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Trigger.restore(TriggerType.CRON, 0, null, null, next))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Trigger.restore(TriggerType.CRON, 0, "0 0 * * * *", null, next))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Trigger.restore(TriggerType.MANUAL, 0, "0 0 * * * *", "UTC", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlyCronTriggersHaveANextRun() {
        assertThatThrownBy(() -> Trigger.manual().nextRunAfter(THURSDAY_0900_SAO_PAULO))
                .isInstanceOf(IllegalStateException.class);
    }
}
