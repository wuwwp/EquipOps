package com.equipops.intake;

/**
 * Raised when (source_type, source_event_id) already exists in equipment_event.
 */
public class DuplicateSourceEventException extends RuntimeException {

    public DuplicateSourceEventException(Throwable cause) {
        super("Source event already exists", cause);
    }
}
