package com.equipops.sla;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.equipops.shared.web.ApiException;
import com.equipops.sla.SlaReportResponse.SlaCounts;

/**
 * Simplified SLA: deadline fields are written at creation, terminal results
 * are judged once at the corresponding end event or by the per-order scan.
 * Response time does not subtract pauses; resolve time subtracts all pause
 * intervals overlapping [created_at, t).
 */
@Service
public class SlaService {

    private static final Logger log = LoggerFactory.getLogger(SlaService.class);
    public static final String PENDING = "pending";
    public static final String MET = "met";
    public static final String BREACHED = "breached";
    public static final String TIMEZONE = "Asia/Shanghai";
    private static final ZoneOffset SHANGHAI_OFFSET = ZoneOffset.ofHours(8);
    private static final DateTimeFormatter ECHO_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");
    private static final Set<String> OPEN_STATUSES = Set.of(
            "pending_dispatch", "assigned", "accepted", "in_progress", "paused",
            "pending_acceptance", "returned");
    public static final String DEFINITION =
            "统计创建时间在 [from,to) 内且查询时未取消、对应截止值非空的工单；"
            + "响应结束点为首次接单时间，修复结束点为首次提交验收时间（扣除全部暂停时长，返工不重置）；"
            + "elapsed <= 目标时长为 met，> 目标时长为 breached，终值不可改；"
            + "分母为 met+breached（pending 不计入），超时率 = breachedCount / validCount，"
            + "为 0 到 1 之间最多 4 位小数，无有效样本时为 null。";

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate scanTransaction;
    private final Clock clock;

    public SlaService(JdbcTemplate jdbcTemplate,
                      ObjectProvider<PlatformTransactionManager> transactionManagers,
                      Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
        PlatformTransactionManager transactionManager = transactionManagers == null
                ? null : transactionManagers.getIfAvailable();
        if (transactionManager == null) {
            this.scanTransaction = null;
        } else {
            this.scanTransaction = new TransactionTemplate(transactionManager);
            this.scanTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.scanTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        }
    }

    public void recordResponseAtAcceptance(long workOrderId) {
        SlaRow row = loadRow(workOrderId, false);
        if (row == null || !PENDING.equals(row.responseResult())
                || row.dueResponseAt() == null || row.acceptedAt() == null) {
            return;
        }
        String result = elapsedCompare(row.createdAt(), row.acceptedAt(),
                Duration.ZERO, row.dueResponseAt()).compareTo(Duration.ZERO) <= 0 ? MET : BREACHED;
        jdbcTemplate.update(
                "update work_order set response_sla_result = ?, updated_at = updated_at "
                        + "where id = ? and response_sla_result = 'pending'",
                result, workOrderId);
    }

    public void recordResolveAtFirstSubmission(long workOrderId) {
        SlaRow row = loadRow(workOrderId, false);
        if (row == null || !PENDING.equals(row.resolveResult())
                || row.dueResolveAt() == null || row.firstSubmittedAt() == null) {
            return;
        }
        List<PauseInterval> pauses = loadPauses(workOrderId);
        Duration paused = pausedWithin(row.createdAt(), row.firstSubmittedAt(), pauses);
        String result = elapsedCompare(row.createdAt(), row.firstSubmittedAt(),
                paused, row.dueResolveAt()).compareTo(Duration.ZERO) <= 0 ? MET : BREACHED;
        jdbcTemplate.update(
                "update work_order set resolve_sla_result = ?, updated_at = updated_at "
                        + "where id = ? and resolve_sla_result = 'pending'",
                result, workOrderId);
    }

    @Scheduled(fixedDelayString = "${equipops.sla.scan-interval:PT1M}")
    public void scheduledScan() {
        try {
            scanOnce(clock.instant().truncatedTo(ChronoUnit.MILLIS));
        } catch (RuntimeException exception) {
            log.error("SLA scan run failed", exception);
        }
    }

    /** Scans candidate work orders and returns the number of result rows updated. */
    public int scanOnce(Instant t) {
        if (scanTransaction == null) {
            return 0;
        }
        List<Long> ids = jdbcTemplate.queryForList(
                "select id from work_order where status in ('pending_dispatch','assigned','accepted',"
                        + "'in_progress','paused','pending_acceptance','returned') and ("
                        + "(response_sla_result = 'pending' and due_response_at is not null and accepted_at is null) or "
                        + "(resolve_sla_result = 'pending' and due_resolve_at is not null and first_submitted_at is null)) "
                        + "order by id",
                Long.class);
        int updated = 0;
        for (Long id : ids) {
            try {
                Integer count = scanTransaction.execute(status -> scanOne(id, t));
                if (count != null) {
                    updated += count;
                }
            } catch (RuntimeException exception) {
                log.error("SLA scan failed for work order {}", id, exception);
            }
        }
        return updated;
    }

    private int scanOne(long workOrderId, Instant t) {
        SlaRow row = loadRow(workOrderId, true);
        if (row == null) {
            return 0;
        }
        int updated = 0;
        if (PENDING.equals(row.responseResult())
                && row.dueResponseAt() != null && row.acceptedAt() == null) {
            Duration elapsed = Duration.between(row.createdAt(), t);
            Duration target = Duration.between(row.createdAt(), row.dueResponseAt());
            if (elapsed.compareTo(target) > 0) {
                updated += jdbcTemplate.update(
                        "update work_order set response_sla_result = 'breached', updated_at = updated_at "
                                + "where id = ? and response_sla_result = 'pending'",
                        workOrderId);
            }
        }
        if (PENDING.equals(row.resolveResult())
                && row.dueResolveAt() != null && row.firstSubmittedAt() == null) {
            List<PauseInterval> pauses = loadPauses(workOrderId);
            Duration elapsed = Duration.between(row.createdAt(), t)
                    .minus(pausedWithin(row.createdAt(), t, pauses));
            Duration target = Duration.between(row.createdAt(), row.dueResolveAt());
            if (elapsed.compareTo(target) > 0) {
                updated += jdbcTemplate.update(
                        "update work_order set resolve_sla_result = 'breached', updated_at = updated_at "
                                + "where id = ? and resolve_sla_result = 'pending'",
                        workOrderId);
            }
        }
        return updated;
    }

    public SlaReportResponse report(Instant from, Instant to) {
        if (from == null || to == null) {
            throw ApiException.badRequest("from 和 to 必填");
        }
        if (!from.isBefore(to)) {
            throw ApiException.badRequest("from 必须早于 to");
        }
        if (Duration.between(from, to).compareTo(Duration.ofDays(366)) > 0) {
            throw ApiException.badRequest("查询区间不得超过 366 天");
        }
        SlaCounts response = aggregate(from, to, "response");
        SlaCounts resolve = aggregate(from, to, "resolve");
        return new SlaReportResponse(
                ECHO_FORMAT.format(from.atOffset(SHANGHAI_OFFSET)),
                ECHO_FORMAT.format(to.atOffset(SHANGHAI_OFFSET)),
                TIMEZONE,
                DEFINITION,
                response,
                resolve);
    }

    private SlaCounts aggregate(Instant from, Instant to, String kind) {
        String resultColumn = "response".equals(kind) ? "response_sla_result" : "resolve_sla_result";
        String dueColumn = "response".equals(kind) ? "due_response_at" : "due_resolve_at";
        String sql = "select "
                + "coalesce(sum(case when " + resultColumn + " = 'breached' then 1 else 0 end), 0) as breached, "
                + "coalesce(sum(case when " + resultColumn + " in ('met','breached') then 1 else 0 end), 0) as valid "
                + "from work_order where created_at >= ? and created_at < ? "
                + "and status <> 'cancelled' and " + dueColumn + " is not null";
        return jdbcTemplate.queryForObject(sql, (rs, rowNum) -> {
            long breached = rs.getLong("breached");
            long valid = rs.getLong("valid");
            BigDecimal rate = null;
            if (valid > 0) {
                rate = BigDecimal.valueOf(breached)
                        .divide(BigDecimal.valueOf(valid), 4, RoundingMode.HALF_UP)
                        .stripTrailingZeros();
            }
            return new SlaCounts(breached, valid, rate);
        }, Timestamp.from(from), Timestamp.from(to));
    }

    private SlaRow loadRow(long workOrderId, boolean forUpdate) {
        String sql = "select id, status, created_at, due_response_at, due_resolve_at, "
                + "response_sla_result, resolve_sla_result, accepted_at, first_submitted_at "
                + "from work_order where id = ?" + (forUpdate ? " for update" : "");
        List<SlaRow> rows = jdbcTemplate.query(sql, (rs, rowNum) -> mapRow(rs), workOrderId);
        return rows == null || rows.isEmpty() ? null : rows.getFirst();
    }

    private static SlaRow mapRow(ResultSet rs) throws SQLException {
        return new SlaRow(
                rs.getLong("id"),
                rs.getString("status"),
                instant(rs, "created_at"),
                instant(rs, "due_response_at"),
                instant(rs, "due_resolve_at"),
                rs.getString("response_sla_result"),
                rs.getString("resolve_sla_result"),
                instant(rs, "accepted_at"),
                instant(rs, "first_submitted_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private List<PauseInterval> loadPauses(long workOrderId) {
        List<PauseInterval> pauses = jdbcTemplate.query(
                "select started_at, ended_at from work_order_pause where work_order_id = ? order by started_at, id",
                (rs, rowNum) -> new PauseInterval(
                        instant(rs, "started_at"), instant(rs, "ended_at")),
                workOrderId);
        return pauses == null ? List.of() : pauses;
    }

    private static Duration pausedWithin(Instant createdAt, Instant end, List<PauseInterval> pauses) {
        Duration total = Duration.ZERO;
        for (PauseInterval pause : pauses) {
            if (pause.startedAt() == null) {
                continue;
            }
            Instant pauseStart = pause.startedAt().isBefore(createdAt) ? createdAt : pause.startedAt();
            Instant pauseEnd = pause.endedAt() == null || pause.endedAt().isAfter(end)
                    ? end : pause.endedAt();
            if (pauseEnd.isAfter(pauseStart)) {
                total = total.plus(Duration.between(pauseStart, pauseEnd));
            }
        }
        return total;
    }

    private static Duration elapsedCompare(Instant createdAt, Instant end, Duration paused, Instant due) {
        Duration elapsed = Duration.between(createdAt, end).minus(paused);
        Duration target = Duration.between(createdAt, due);
        return elapsed.minus(target);
    }

    private record SlaRow(long id, String status, Instant createdAt, Instant dueResponseAt,
                          Instant dueResolveAt, String responseResult, String resolveResult,
                          Instant acceptedAt, Instant firstSubmittedAt) {
    }

    private record PauseInterval(Instant startedAt, Instant endedAt) {
    }
}