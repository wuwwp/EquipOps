package com.equipops.permit;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

import jakarta.annotation.PostConstruct;

/**
 * Fixed three-segment safety-permit shift configuration. Times are local to
 * Asia/Shanghai and stored internally as UTC instants.
 */
@ConfigurationProperties(prefix = "equipops.permit")
public class SafetyShiftProperties {

    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private List<String> shiftStarts = new ArrayList<>(List.of("00:00", "08:00", "16:00"));

    public List<String> getShiftStarts() {
        return shiftStarts;
    }

    public void setShiftStarts(List<String> shiftStarts) {
        this.shiftStarts = shiftStarts == null ? new ArrayList<>() : new ArrayList<>(shiftStarts);
    }

    @PostConstruct
    public void validateOnStartup() {
        validatedShiftStarts();
    }

    public List<LocalTime> validatedShiftStarts() {
        if (shiftStarts == null || shiftStarts.size() != 3) {
            throw new IllegalStateException("equipops.permit.shift-starts must contain exactly three times");
        }
        List<LocalTime> starts = new ArrayList<>(shiftStarts.size());
        for (String raw : shiftStarts) {
            try {
                starts.add(LocalTime.parse(raw == null ? "" : raw.trim()));
            } catch (DateTimeParseException exception) {
                throw new IllegalStateException("Invalid shift start time: " + raw, exception);
            }
        }
        for (int i = 1; i < starts.size(); i++) {
            if (!starts.get(i).isAfter(starts.get(i - 1))) {
                throw new IllegalStateException(
                        "equipops.permit.shift-starts must be strictly increasing and distinct: " + shiftStarts);
            }
        }
        return List.copyOf(starts);
    }

    /** Returns the shift instance start containing {@code instant}. */
    public Instant shiftStartFor(Instant instant) {
        List<LocalTime> starts = validatedShiftStarts();
        ZonedDateTime local = instant.atZone(BUSINESS_ZONE);
        LocalTime time = local.toLocalTime();
        LocalDate date = local.toLocalDate();
        LocalTime startTime = starts.getLast();
        if (time.isBefore(starts.getFirst())) {
            startTime = starts.getLast();
            date = date.minusDays(1);
        } else {
            for (LocalTime candidate : starts) {
                if (!time.isBefore(candidate)) {
                    startTime = candidate;
                } else {
                    break;
                }
            }
        }
        return ZonedDateTime.of(date, startTime, BUSINESS_ZONE).toInstant();
    }

    /** Returns the end instant (exclusive) of the shift containing {@code instant}. */
    public Instant shiftEndFor(Instant instant) {
        List<LocalTime> starts = validatedShiftStarts();
        Instant shiftStart = shiftStartFor(instant);
        ZonedDateTime localStart = shiftStart.atZone(BUSINESS_ZONE);
        LocalTime startTime = localStart.toLocalTime();
        int index = starts.indexOf(startTime);
        if (index < 0) {
            throw new IllegalStateException("Shift start not found: " + startTime);
        }
        if (index + 1 < starts.size()) {
            return ZonedDateTime.of(localStart.toLocalDate(), starts.get(index + 1), BUSINESS_ZONE).toInstant();
        }
        return ZonedDateTime.of(localStart.toLocalDate().plusDays(1), starts.getFirst(), BUSINESS_ZONE).toInstant();
    }

    public boolean sameShift(Instant first, Instant second) {
        if (first == null || second == null) {
            return false;
        }
        return shiftStartFor(first).equals(shiftStartFor(second));
    }
}