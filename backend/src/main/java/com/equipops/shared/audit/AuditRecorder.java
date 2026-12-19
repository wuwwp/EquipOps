package com.equipops.shared.audit;

public interface AuditRecorder {

    void record(AuditEntry entry);
}
