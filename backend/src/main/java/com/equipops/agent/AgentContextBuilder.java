package com.equipops.agent;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.equipops.agent.web.AgentAdviceResponse.ContextSummary;
import com.equipops.agent.web.AgentAdviceResponse.Metric;
import com.equipops.agent.web.AgentAdviceResponse.SimilarWorkOrder;
import com.equipops.agent.web.AgentAdviceResponse.TelemetrySummary;
import com.equipops.agent.web.AgentAdviceResponse.WorkOrderContext;
import com.equipops.catalog.CatalogRepository;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.inventory.InventoryRepository;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.repair.RepairRepository;
import com.equipops.repair.RepairRepository.RepairCycleRecord;
import com.equipops.repair.RepairRepository.RepairRecordRecord;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.WorkOrderAccessPolicy;
import com.equipops.shared.security.WorkOrderScope;
import com.equipops.shared.security.WorkOrderScopeSql;
import com.equipops.telemetry.TelemetryProperties;
import com.equipops.telemetry.TelemetryQueryService;
import com.equipops.telemetry.web.TelemetryItemResponse;
import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderRow;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Captures a self-contained snapshot and builds the only external model context
 * Java is allowed to send. All free text is redacted and length-capped before
 * serialization; raw alarm codes/source fault codes never enter this object.
 */
@Component
public class AgentContextBuilder {

    private static final Logger log = LoggerFactory.getLogger(AgentContextBuilder.class);
    private static final JsonMapper PLAIN_MAPPER = JsonMapper.builder().build();
    private static final int BUSINESS_CONTEXT_BUDGET_TOKENS = 2000;
    private static final int MAX_DESCRIPTION_CP = 500;
    private static final int MAX_QUERY_CP = 500;
    private static final int MAX_RAW_FAULT_TEXT_CP = 500;
    private static final int MAX_REPAIR_FIELD_CP = 300;
    private static final int MAX_HISTORY_CAUSE_CP = 70;
    private static final int MAX_HISTORY_MEASURES_CP = 70;
    private static final int MAX_HISTORY_TEST_CP = 50;

    private final JdbcTemplate jdbcTemplate;
    private final WorkOrderQuerySupport workOrderSupport;
    private final CatalogRepository catalogRepository;
    private final RepairRepository repairRepository;
    private final PermitSnapshotReader permitSnapshotReader;
    private final InventoryRepository inventoryRepository;
    private final TelemetryQueryService telemetryQueryService;
    private final SensitiveDataSanitizer sanitizer;
    private final TelemetryProperties telemetryProperties;
    private final Clock clock;

    public AgentContextBuilder(JdbcTemplate jdbcTemplate,
                               CatalogRepository catalogRepository,
                               RepairRepository repairRepository,
                               InventoryRepository inventoryRepository,
                               TelemetryQueryService telemetryQueryService,
                               SensitiveDataSanitizer sanitizer,
                               TelemetryProperties telemetryProperties,
                               Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.workOrderSupport = new WorkOrderQuerySupport(jdbcTemplate);
        this.catalogRepository = catalogRepository;
        this.repairRepository = repairRepository;
        this.permitSnapshotReader = new PermitSnapshotReader(jdbcTemplate);
        this.inventoryRepository = inventoryRepository;
        this.telemetryQueryService = telemetryQueryService;
        this.sanitizer = sanitizer;
        this.telemetryProperties = telemetryProperties;
        this.clock = clock;
    }

    public record BuiltContext(
            Map<String, Object> pythonRequest,
            ContextSummary summary,
            AgentOutcome.Snapshot snapshot,
            List<String> redactedFields,
            Map<String, Object> sanitizationSummary,
            List<String> trimmedSections,
            String equipmentType,
            List<Map<String, Object>> requestParts) {
    }

    /** Initial snapshot capture (no row lock; final short transaction rechecks under lock). */
    public AgentOutcome.Snapshot captureSnapshot(WorkOrderRow row) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        WorkOrderQuerySupport.CurrentSnapshot current = workOrderSupport.currentSnapshot(row.id());
        if (current == null || current.statusHistoryId() == null || !row.status().equals(current.status())
                || !row.status().equals(current.statusHistoryToStatus())) {
            throw AgentErrors.invalidTransition();
        }
        return new AgentOutcome.Snapshot(
                row.id(), current.statusHistoryId(), current.repairCycleId(), current.permitVersion(),
                now.toString(), null);
    }

    public BuiltContext build(WorkOrderRow row, long actorId, String explicitQuery) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        WorkOrderQuerySupport.CurrentSnapshot current = workOrderSupport.currentSnapshot(row.id());
        if (current == null || current.statusHistoryId() == null
                || !row.status().equals(current.status())
                || !row.status().equals(current.statusHistoryToStatus())) {
            throw AgentErrors.invalidTransition();
        }
        SanitizeTracker tracker = new SanitizeTracker();

        String query = buildQuery(row, explicitQuery, tracker);
        String description = tracker.clean("work_order.description", row.description(), MAX_DESCRIPTION_CP);
        String sanitizedTitle = tracker.clean("work_order.title", row.title(), 120);

        EquipmentRecord equipment = catalogRepository.findEquipmentById(row.equipmentId()).orElse(null);
        String equipmentType = row.equipmentType() == null || row.equipmentType().isBlank()
                ? "air_compressor" : row.equipmentType();

        Map<String, Object> workOrder = new LinkedHashMap<>();
        workOrder.put("id", row.id());
        workOrder.put("order_no", row.orderNo());
        workOrder.put("status", row.status());
        workOrder.put("fault_type_code", row.faultTypeCode());
        workOrder.put("fault_type_name", row.faultTypeName());
        workOrder.put("description", emptyToNull(description));
        workOrder.put("is_downtime", row.isDowntime());

        Map<String, Object> equipmentMap = new LinkedHashMap<>();
        equipmentMap.put("asset_code", row.equipmentAssetCode());
        equipmentMap.put("name", row.equipmentName());
        equipmentMap.put("equipment_type", equipmentType);
        equipmentMap.put("workshop", row.workshop());
        equipmentMap.put("location", equipment == null ? null
                : tracker.clean("equipment.location", equipment.location(), 80));
        equipmentMap.put("criticality", equipment == null ? null : equipment.criticality());

        TelemetrySummary telemetrySummary = buildTelemetry(equipment, row.equipmentId(), now);
        Map<String, Object> telemetryMap = new LinkedHashMap<>();
        telemetryMap.put("available", telemetrySummary.available());
        telemetryMap.put("online", telemetrySummary.online());
        telemetryMap.put("stale", telemetrySummary.stale());
        telemetryMap.put("simulated", telemetrySummary.simulated());
        telemetryMap.put("latest_at", telemetrySummary.latest_at());
        telemetryMap.put("metrics", telemetrySummary.metrics().stream().map(metric -> Map.of(
                "code", metric.code(), "name", metric.name(),
                "value", metric.value(), "unit", metric.unit())).toList());
        if (telemetrySummary.note() != null) {
            telemetryMap.put("note", telemetrySummary.note());
        }

        List<Map<String, Object>> events = buildEvents(row, tracker);

        Map<String, Object> currentRepair = new LinkedHashMap<>();
        repairRepository.findLatestCycle(row.id()).ifPresent(cycle -> repairRepository.findRepairRecordByCycle(cycle.id())
                .ifPresent(record -> {
                    currentRepair.put("cause", emptyToNull(tracker.clean("current_repair.cause", record.cause(), MAX_REPAIR_FIELD_CP)));
                    currentRepair.put("measures", emptyToNull(tracker.clean("current_repair.measures", record.measures(), MAX_REPAIR_FIELD_CP)));
                    currentRepair.put("test_result", emptyToNull(tracker.clean("current_repair.test_result", record.testResult(), MAX_REPAIR_FIELD_CP)));
                }));

        List<Map<String, Object>> history = buildHistory(row, actorId, tracker);
        List<Map<String, Object>> parts = buildParts();
        List<Map<String, Object>> requestParts = parts.stream().map(part -> {
            Map<String, Object> copy = new LinkedHashMap<>();
            copy.put("part_code", part.get("part_code"));
            copy.put("name", part.get("name"));
            copy.put("available_quantity", part.get("available_quantity"));
            return copy;
        }).toList();

        List<String> trimmedSections = new ArrayList<>();
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("context_version", "ai-context-v1");
        request.put("query", query);
        request.put("work_order", workOrder);
        request.put("equipment", equipmentMap);
        request.put("telemetry", telemetryMap);
        request.put("events", events);
        request.put("current_repair", currentRepair);
        request.put("history", history);
        request.put("parts", parts);

        List<Map<String, Object>> fittedHistory = new ArrayList<>(history);
        List<Map<String, Object>> fittedEvents = new ArrayList<>(events);
        int budget = businessContextTokens(request);
        if (budget > BUSINESS_CONTEXT_BUDGET_TOKENS) {
            for (int target : new int[] {3, 1, 0}) {
                if (fittedHistory.size() > target) {
                    fittedHistory = new ArrayList<>(history.subList(0, Math.min(target, history.size())));
                    request.put("history", fittedHistory);
                    trimmedSections.add("similar_work_orders:" + history.size() + "->" + fittedHistory.size());
                    budget = businessContextTokens(request);
                    if (budget <= BUSINESS_CONTEXT_BUDGET_TOKENS) {
                        break;
                    }
                }
            }
        }
        if (budget > BUSINESS_CONTEXT_BUDGET_TOKENS) {
            for (int target : new int[] {3, 1, 0}) {
                if (fittedEvents.size() > target) {
                    fittedEvents = new ArrayList<>(events.subList(0, Math.min(target, events.size())));
                    request.put("events", fittedEvents);
                    trimmedSections.add("events:" + events.size() + "->" + fittedEvents.size());
                    budget = businessContextTokens(request);
                    if (budget <= BUSINESS_CONTEXT_BUDGET_TOKENS) {
                        break;
                    }
                }
            }
        }

        List<SimilarWorkOrder> summaryHistory = fittedHistory.stream().map(item -> new SimilarWorkOrder(
                (String) item.get("source_work_order_no"),
                (String) item.get("completed_at"),
                (String) item.get("cause"),
                (String) item.get("measures"),
                (String) item.get("test_result"))).toList();
        WorkOrderContext workOrderContext = new WorkOrderContext(
                row.id(), row.status(), current.repairCycleId(), current.statusHistoryId(),
                current.permitVersion(), now.toString());
        ContextSummary summary = new ContextSummary(workOrderContext, telemetrySummary, summaryHistory);

        String latestTelemetryAt = telemetrySummary.latest_at();
        AgentOutcome.Snapshot snapshot = new AgentOutcome.Snapshot(
                row.id(), current.statusHistoryId(), current.repairCycleId(), current.permitVersion(),
                now.toString(), latestTelemetryAt);

        Map<String, Object> sanitizationSummary = tracker.summary();
        return new BuiltContext(request, summary, snapshot, tracker.fields(), sanitizationSummary,
                trimmedSections, equipmentType, requestParts);
    }

    private String buildQuery(WorkOrderRow row, String explicitQuery, SanitizeTracker tracker) {
        String value = tracker.clean("query", explicitQuery, MAX_QUERY_CP);
        if (value == null || value.isBlank()) {
            value = tracker.clean("work_order.description", row.description(), MAX_DESCRIPTION_CP);
        }
        if ((value == null || value.isBlank())) {
            value = tracker.clean("work_order.title", row.title(), 120);
        }
        if (value == null || value.isBlank()) {
            value = "空压机故障排查";
        }
        return value;
    }

    private TelemetrySummary buildTelemetry(EquipmentRecord equipment, long equipmentId, Instant now) {
        if (equipment == null) {
            return new TelemetrySummary(false, false, false, false, null, List.of(), "暂无遥测数据");
        }
        try {
            Duration staleAfter = telemetryProperties.staleAfter();
            TelemetryItemResponse item = telemetryQueryService.snapshotFor(equipment, now, staleAfter);
            Instant latest = item.occurred_at() != null ? item.occurred_at() : item.last_seen_at();
            boolean available = latest != null;
            if (!available) {
                return new TelemetrySummary(false, false, false, false, null, List.of(), "暂无遥测数据");
            }
            boolean online = item.online();
            boolean stale = !online;
            List<Metric> metrics = new ArrayList<>();
            addMetric(metrics, "temperature_c", "排气温度", item.temperature_c(), "℃");
            addMetric(metrics, "discharge_pressure_mpa", "排气压力", item.discharge_pressure_mpa(), "MPa");
            addMetric(metrics, "vibration_mm_s", "振动速度", item.vibration_mm_s(), "mm/s");
            addMetric(metrics, "current_a", "电流", item.current_a(), "A");
            String note = stale ? "遥测数据已过期，仅作参考" : null;
            return new TelemetrySummary(true, item.simulated(), online, stale, latest.toString(), List.copyOf(metrics), note);
        } catch (RuntimeException exception) {
            log.warn("Unable to read telemetry for AI context [equipment_id={} type={}]",
                    equipmentId, exception.getClass().getSimpleName());
            return new TelemetrySummary(false, false, false, false, null, List.of(), "暂无遥测数据");
        }
    }

    private static void addMetric(List<Metric> metrics, String code, String name, BigDecimal value, String unit) {
        if (value != null) {
            metrics.add(new Metric(code, name, value.toPlainString(), unit));
        }
    }

    private List<Map<String, Object>> buildEvents(WorkOrderRow row, SanitizeTracker tracker) {
        List<Map<String, Object>> events = new ArrayList<>();
        List<Map<String, Object>> rows = jdbcTemplate.query(
                "select e.occurred_at, e.payload as payload_json "
                        + "from work_order_source_event wse "
                        + "join equipment_event e on e.id = wse.equipment_event_id "
                        + "where wse.work_order_id = ? order by e.occurred_at desc, e.id desc limit 5",
                (rs, rowNum) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("occurred_at", rs.getTimestamp("occurred_at").toInstant().toString());
                    item.put("payload_json", rs.getString("payload_json"));
                    return item;
                }, row.id());
        for (Map<String, Object> raw : rows) {
            String payloadJson = (String) raw.get("payload_json");
            try {
                JsonNode node = PLAIN_MAPPER.readTree(payloadJson == null ? "{}" : payloadJson);
                Map<String, Object> event = new LinkedHashMap<>();
                event.put("occurred_at", raw.get("occurred_at"));
                event.put("fault_type_code", row.faultTypeCode());
                String rawFaultText = textField(node, "raw_fault_text");
                if (rawFaultText == null || rawFaultText.isBlank()) {
                    rawFaultText = textField(node, "description");
                }
                if (rawFaultText != null && !rawFaultText.isBlank()) {
                    event.put("raw_fault_text", emptyToNull(tracker.clean(
                            "event.raw_fault_text", rawFaultText, MAX_RAW_FAULT_TEXT_CP)));
                }
                for (String metric : List.of("temperature_c", "discharge_pressure_mpa", "vibration_mm_s", "current_a")) {
                    JsonNode metricNode = node.get(metric);
                    if (metricNode != null && metricNode.isNumber()) {
                        event.put(metric, metricNode.decimalValue().toPlainString());
                    }
                }
                JsonNode stopped = node.get("stopped");
                if (stopped != null && stopped.isBoolean()) {
                    event.put("stopped", stopped.booleanValue());
                }
                events.add(event);
            } catch (RuntimeException exception) {
                log.warn("Skipping unreadable source event payload for AI context [work_order_id={}]", row.id());
            }
        }
        return events;
    }

    private static String textField(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }

    private List<Map<String, Object>> buildHistory(WorkOrderRow row, long actorId, SanitizeTracker tracker) {
        List<Map<String, Object>> history = new ArrayList<>();
        WorkOrderScope ownerScope = WorkOrderAccessPolicy.scopeFor(Role.TECHNICIAN, actorId, null);
        WorkOrderScopeSql.Fragment ownerPredicate = WorkOrderScopeSql.predicate(
                ownerScope, "e.workshop", "wo.reporter_id", "wo.assigned_to", "wo.id");
        List<Object> args = new ArrayList<>();
        args.add(row.id());
        args.addAll(ownerPredicate.args());
        args.add(row.equipmentId());
        args.add(row.faultTypeCode());
        List<Map<String, Object>> rows = jdbcTemplate.query(
                "select wo.order_no, wo.closed_at, rr.cause, rr.measures, rr.test_result "
                        + "from work_order wo "
                        + "left join repair_record rr on rr.id = ("
                        + "  select rr2.id from repair_record rr2 where rr2.work_order_id = wo.id "
                        + "  order by rr2.submitted_at desc, rr2.id desc limit 1"
                        + ") "
                        + "where wo.status = 'completed' and wo.id <> ? "
                        + "and " + ownerPredicate.sql() + " "
                        + "and (wo.equipment_id = ? or wo.fault_type_code = ?) "
                        + "order by coalesce(wo.closed_at, wo.updated_at) desc limit 5",
                (rs, rowNum) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("source_work_order_no", rs.getString("order_no"));
                    var closedAt = rs.getTimestamp("closed_at");
                    item.put("completed_at", closedAt == null ? null : closedAt.toInstant().toString());
                    item.put("cause", rs.getString("cause"));
                    item.put("measures", rs.getString("measures"));
                    item.put("test_result", rs.getString("test_result"));
                    return item;
                },
                args.toArray());
        for (Map<String, Object> raw : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("source_work_order_no", raw.get("source_work_order_no"));
            item.put("completed_at", raw.get("completed_at"));
            item.put("cause", emptyToNull(tracker.clean("history.cause", (String) raw.get("cause"), MAX_HISTORY_CAUSE_CP)));
            item.put("measures", emptyToNull(tracker.clean("history.measures", (String) raw.get("measures"), MAX_HISTORY_MEASURES_CP)));
            item.put("test_result", emptyToNull(tracker.clean("history.test_result", (String) raw.get("test_result"), MAX_HISTORY_TEST_CP)));
            history.add(item);
        }
        return history;
    }

    private List<Map<String, Object>> buildParts() {
        List<SparePartRecord> parts = inventoryRepository.findSpareParts(1, 20);
        List<Map<String, Object>> result = new ArrayList<>();
        for (SparePartRecord part : parts) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("part_code", part.partCode());
            item.put("name", part.name());
            item.put("available_quantity", part.availableQuantity() == null ? BigDecimal.ZERO : part.availableQuantity());
            result.add(item);
        }
        return result;
    }

    private static int businessContextTokens(Map<String, Object> request) {
        try {
            String json = PLAIN_MAPPER.writeValueAsString(request);
            int cjk = 0;
            for (int i = 0; i < json.length(); ) {
                int cp = json.codePointAt(i);
                i += Character.charCount(cp);
                if (cp >= 0x3400 && cp <= 0x9FFF) {
                    cjk++;
                }
            }
            int other = json.codePointCount(0, json.length()) - cjk;
            return (int) Math.ceil(cjk * 1.1 + other / 3.0);
        } catch (RuntimeException exception) {
            return Integer.MAX_VALUE;
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private final class SanitizeTracker {
        private final Set<String> fields = new LinkedHashSet<>();
        private final Map<String, Set<String>> methods = new LinkedHashMap<>();

        String clean(String field, String rawValue, int maxCodePoints) {
            SensitiveDataSanitizer.Result result = sanitizer.sanitize(field, rawValue, maxCodePoints);
            if (result.redacted()) {
                fields.add(field);
                methods.computeIfAbsent(field, ignored -> new LinkedHashSet<>()).addAll(result.methods());
            }
            return result.value();
        }

        List<String> fields() {
            return List.copyOf(fields);
        }

        Map<String, Object> summary() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("rule_version", SensitiveDataSanitizer.RULE_VERSION);
            result.put("redacted_fields", List.copyOf(fields));
            Map<String, Object> methodMap = new LinkedHashMap<>();
            methods.forEach((field, values) -> methodMap.put(field, List.copyOf(values)));
            result.put("methods", methodMap);
            return result;
        }
    }

    /** Tiny read helper shared by snapshot capture; keeps SQL in one place. */
    private static final class WorkOrderQuerySupport {
        private final JdbcTemplate jdbcTemplate;

        private WorkOrderQuerySupport(JdbcTemplate jdbcTemplate) {
            this.jdbcTemplate = jdbcTemplate;
        }

        record CurrentSnapshot(long workOrderId, String status, Long statusHistoryId,
                               String statusHistoryToStatus, Long repairCycleId, Integer permitVersion) {
        }

        CurrentSnapshot currentSnapshot(long workOrderId) {
            List<CurrentSnapshot> rows = jdbcTemplate.query(
                    "select wo.status, "
                            + "(select h.id from work_order_status_history h where h.work_order_id = wo.id "
                            + " and h.left_at is null order by h.id desc limit 1) as history_id, "
                            + "(select h.to_status from work_order_status_history h where h.work_order_id = wo.id "
                            + " and h.left_at is null order by h.id desc limit 1) as history_status, "
                            + "(select rc.id from repair_cycle rc where rc.work_order_id = wo.id "
                            + " order by rc.cycle_no desc limit 1) as repair_cycle_id, "
                            + "(select sp.version from safety_permit sp where sp.work_order_id = wo.id "
                            + " order by sp.version desc limit 1) as permit_version "
                            + "from work_order wo where wo.id = ?",
                    (rs, rowNum) -> new CurrentSnapshot(
                            workOrderId,
                            rs.getString("status"),
                            rs.getObject("history_id") == null ? null : rs.getLong("history_id"),
                            rs.getString("history_status"),
                            rs.getObject("repair_cycle_id") == null ? null : rs.getLong("repair_cycle_id"),
                            rs.getObject("permit_version") == null ? null : rs.getInt("permit_version")),
                    workOrderId);
            return rows.isEmpty() ? null : rows.getFirst();
        }
    }

    private static final class PermitSnapshotReader {
        private PermitSnapshotReader(JdbcTemplate ignored) {
        }
    }
}