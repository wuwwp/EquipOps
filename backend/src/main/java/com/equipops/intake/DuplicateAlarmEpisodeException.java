package com.equipops.intake;

public class DuplicateAlarmEpisodeException extends RuntimeException {

    public DuplicateAlarmEpisodeException(Throwable cause) {
        super("Active alarm episode already exists", cause);
    }
}