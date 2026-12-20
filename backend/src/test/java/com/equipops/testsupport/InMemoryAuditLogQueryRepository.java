package com.equipops.testsupport;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import com.equipops.audit.AuditLogQueryRepository;
import com.equipops.shared.audit.AuditEntry;

public class InMemoryAuditLogQueryRepository implements AuditLogQueryRepository {

    private final RecordingAuditRecorder recordingAuditRecorder;

    public InMemoryAuditLogQueryRepository(RecordingAuditRecorder recordingAuditRecorder) {
        this.recordingAuditRecorder = recordingAuditRecorder;
    }

    @Override
    public List<AuditLogRow> findAuditLogs(AuditLogFilter filter, int page, int size) {
        List<AuditLogRow> matching = matchingRows(filter);
        matching.sort(Comparator
                .comparing(AuditLogRow::createdAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Comparator.comparingLong(AuditLogRow::id).reversed()));
        long offset = (long) (page - 1) * size;
        if (offset >= matching.size()) {
            return List.of();
        }
        int from = (int) offset;
        int to = Math.min(matching.size(), from + size);
        return List.copyOf(matching.subList(from, to));
    }

    @Override
    public long countAuditLogs(AuditLogFilter filter) {
        return matchingRows(filter).size();
    }

    private List<AuditLogRow> matchingRows(AuditLogFilter filter) {
        List<AuditEntry> entries = recordingAuditRecorder.entries();
        List<AuditLogRow> rows = new ArrayList<>(entries.size());
        for (int index = 0; index < entries.size(); index++) {
            AuditEntry entry = entries.get(index);
            AuditLogRow row = new AuditLogRow(
                    index + 1L,
                    entry.actorId(),
                    entry.actorRole(),
                    entry.action(),
                    entry.objectType(),
                    entry.objectId(),
                    entry.before(),
                    entry.after(),
                    entry.traceId(),
                    entry.ip(),
                    entry.createdAt());
            if (matches(row, filter)) {
                rows.add(row);
            }
        }
        return rows;
    }

    private static boolean matches(AuditLogRow row, AuditLogFilter filter) {
        if (filter.objectType() != null && !filter.objectType().equals(row.objectType())) {
            return false;
        }
        if (filter.objectId() != null && !Objects.equals(filter.objectId(), row.objectId())) {
            return false;
        }
        if (filter.actorId() != null && !Objects.equals(filter.actorId(), row.actorId())) {
            return false;
        }
        if (filter.action() != null && !filter.action().equals(row.action())) {
            return false;
        }
        if (filter.from() != null
                && (row.createdAt() == null || row.createdAt().isBefore(filter.from()))) {
            return false;
        }
        if (filter.to() != null
                && (row.createdAt() == null || !row.createdAt().isBefore(filter.to()))) {
            return false;
        }
        return true;
    }
}
