package com.equipops.permit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

class SafetyShiftPropertiesTest {

    @Test
    void defaultsAreSortedAndShiftBoundariesUseShanghaiTimeWithNextDayRollover() {
        SafetyShiftProperties properties = new SafetyShiftProperties();

        assertThat(properties.validatedShiftStarts())
                .extracting(Object::toString)
                .containsExactly("00:00", "08:00", "16:00");
        Instant beforeFirstShiftEnd = Instant.parse("2026-12-17T15:59:59.999Z"); // 23:59:59.999 +08
        Instant firstNextDay = Instant.parse("2026-12-17T16:00:00Z"); // 00:00 next day +08
        assertThat(properties.shiftStartFor(beforeFirstShiftEnd))
                .isEqualTo(Instant.parse("2026-12-17T08:00:00Z")); // 16:00 +08 same day
        assertThat(properties.shiftEndFor(beforeFirstShiftEnd)).isEqualTo(firstNextDay);
        assertThat(properties.shiftStartFor(firstNextDay)).isEqualTo(firstNextDay);
        assertThat(properties.shiftEndFor(Instant.parse("2026-12-17T08:00:00Z"))) // 16:00 +08
                .isEqualTo(Instant.parse("2026-12-17T16:00:00Z")); // 00:00 next day +08
    }

    @Test
    void sameShiftComparesShiftInstanceIncludingDate() {
        SafetyShiftProperties properties = new SafetyShiftProperties();
        Instant day1Morning = Instant.parse("2026-12-17T00:30:00Z"); // 08:30 +08
        Instant day1Afternoon = Instant.parse("2026-12-17T07:50:00Z"); // 15:50 +08
        Instant day2Morning = Instant.parse("2026-12-18T00:30:00Z"); // next day 08:30 +08

        assertThat(properties.sameShift(day1Morning, day1Afternoon)).isTrue();
        assertThat(properties.sameShift(day1Morning, day2Morning)).isFalse();
        assertThat(properties.sameShift(day1Afternoon, day2Morning)).isFalse();
        assertThat(properties.sameShift(null, day1Morning)).isFalse();
    }

    @Test
    void startupValidationRejectsWrongCountDuplicatesAndUnorderedTimes() {
        SafetyShiftProperties wrongCount = new SafetyShiftProperties();
        wrongCount.setShiftStarts(List.of("00:00", "08:00"));
        assertThatThrownBy(wrongCount::validateOnStartup)
                .isInstanceOf(IllegalStateException.class);

        SafetyShiftProperties duplicate = new SafetyShiftProperties();
        duplicate.setShiftStarts(List.of("08:00", "08:00", "16:00"));
        assertThatThrownBy(duplicate::validateOnStartup)
                .isInstanceOf(IllegalStateException.class);

        SafetyShiftProperties unordered = new SafetyShiftProperties();
        unordered.setShiftStarts(List.of("16:00", "00:00", "08:00"));
        assertThatThrownBy(unordered::validateOnStartup)
                .isInstanceOf(IllegalStateException.class);

        SafetyShiftProperties invalid = new SafetyShiftProperties();
        invalid.setShiftStarts(List.of("00:00", "24:00", "16:00"));
        assertThatThrownBy(invalid::validateOnStartup)
                .isInstanceOf(IllegalStateException.class);
    }
}