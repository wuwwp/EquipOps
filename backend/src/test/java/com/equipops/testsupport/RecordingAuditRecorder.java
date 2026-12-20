package com.equipops.testsupport;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;

public class RecordingAuditRecorder implements AuditRecorder, TestTransactionalResource {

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

    @Override
    public Object snapshot() {
        return List.copyOf(entries);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void restore(Object snapshot) {
        entries.clear();
        entries.addAll((List<AuditEntry>) snapshot);
    }
}
