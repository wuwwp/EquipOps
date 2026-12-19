package com.equipops.testsupport;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;

public class RecordingAuditRecorder implements AuditRecorder {

    private final CopyOnWriteArrayList<AuditEntry> entries = new CopyOnWriteArrayList<>();

    @Override
    public void record(AuditEntry entry) {
        entries.add(entry);
    }

    public List<AuditEntry> entries() {
        return List.copyOf(entries);
    }

    public void clear() {
        entries.clear();
    }
}
