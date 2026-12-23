package com.equipops.agent;

import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AgentSnapshotRepository {

    private final JdbcTemplate jdbcTemplate;

    public AgentSnapshotRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public record SnapshotState(
            long workOrderId,
            String status,
            Long assignedTo,
            Long statusHistoryId,
            String statusHistoryToStatus,
            Long repairCycleId,
            Integer permitVersion) {

        public boolean matches(AgentOutcome.Snapshot snapshot) {
            return workOrderId == snapshot.workOrderId()
                    && statusHistoryId != null
                    && statusHistoryId == snapshot.statusHistoryId()
                    && java.util.Objects.equals(repairCycleId, snapshot.repairCycleId())
                    && java.util.Objects.equals(permitVersion, snapshot.permitVersion());
        }
    }

    /** Unlocked read for GET visibility checks; never used to authorize a mutation. */
    public SnapshotState readCurrent(long workOrderId) {
        var rows = jdbcTemplate.query(
                "select id, status, assigned_to from work_order where id = ?",
                (rs, rowNum) -> new Object[] {
                        rs.getLong("id"),
                        rs.getString("status"),
                        rs.getObject("assigned_to") == null ? null : rs.getLong("assigned_to")
                },
                workOrderId);
        if (rows.isEmpty()) {
            return null;
        }
        Object[] row = rows.getFirst();
        SnapshotState withoutSnapshot = withLatestSnapshotFields(workOrderId, (String) row[1]);
        return new SnapshotState(
                workOrderId, (String) row[1], (Long) row[2],
                withoutSnapshot.statusHistoryId(), withoutSnapshot.statusHistoryToStatus(),
                withoutSnapshot.repairCycleId(), withoutSnapshot.permitVersion());
    }

    public Optional<SnapshotState> lockAndRead(long workOrderId) {
        var rows = jdbcTemplate.query(
                "select id, status, assigned_to from work_order where id = ? for update",
                (rs, rowNum) -> new Object[] {
                        rs.getLong("id"),
                        rs.getString("status"),
                        rs.getObject("assigned_to") == null ? null : rs.getLong("assigned_to")
                },
                workOrderId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Object[] row = rows.getFirst();
        String status = (String) row[1];
        Long assignedTo = (Long) row[2];
        SnapshotState withoutSnapshot = withLatestSnapshotFields(workOrderId, status);
        return Optional.of(new SnapshotState(
                workOrderId, status, assignedTo,
                withoutSnapshot.statusHistoryId(), withoutSnapshot.statusHistoryToStatus(),
                withoutSnapshot.repairCycleId(), withoutSnapshot.permitVersion()));
    }

    private SnapshotState withLatestSnapshotFields(long workOrderId, String status) {
        String historyRow = jdbcTemplate.query(
                "select id, to_status from work_order_status_history "
                        + "where work_order_id = ? and left_at is null order by id desc limit 1",
                (rs, rowNum) -> rs.getLong("id") + "|" + rs.getString("to_status"),
                workOrderId).stream().findFirst().orElse(null);
        Long statusHistoryId = null;
        String historyToStatus = null;
        if (historyRow != null) {
            int separator = historyRow.indexOf('|');
            statusHistoryId = Long.parseLong(historyRow.substring(0, separator));
            historyToStatus = historyRow.substring(separator + 1);
        }
        Long repairCycleId = jdbcTemplate.query(
                "select id from repair_cycle where work_order_id = ? order by cycle_no desc limit 1",
                (rs, rowNum) -> rs.getLong("id"),
                workOrderId).stream().findFirst().orElse(null);
        Integer permitVersion = jdbcTemplate.query(
                "select version from safety_permit where work_order_id = ? order by version desc limit 1",
                (rs, rowNum) -> rs.getInt("version"),
                workOrderId).stream().findFirst().orElse(null);
        return new SnapshotState(workOrderId, status, null, statusHistoryId, historyToStatus, repairCycleId, permitVersion);
    }
}