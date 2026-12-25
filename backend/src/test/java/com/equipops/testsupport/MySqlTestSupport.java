package com.equipops.testsupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.Map;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.equipops.bootstrap.DatabaseSeeder;
import com.equipops.shared.web.ApiException;

/**
 * Shared real-MySQL helpers: cleanup of business rows, reseeding, row counts
 * and id/count lookups used by the Testcontainers integration tests.
 */
public abstract class MySqlTestSupport extends HttpTestSupport {

    protected static final String PASSWORD = "DemoPass123";

    @Autowired
    protected DataSource dataSource;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    protected void cleanupBusinessRows() {
        for (String table : new String[] {
                "agent_run",
                "acceptance_record", "stock_movement", "spare_part_reservation",
                "repair_record", "repair_cycle", "work_order_pause_part", "work_order_pause", "safety_permit_check",
                "safety_permit", "work_order_source_event", "work_order_status_history",
                "downtime_work_order", "downtime", "equipment_event", "alarm_episode", "idempotency_record",
                "audit_log", "work_order", "work_order_no_seq"}) {
            jdbcTemplate.update("delete from " + table);
        }
        jdbcTemplate.update("delete from `user` where username in "
                + "('operator2', 'supervisor2', 'technician2', 'technician3')");
        jdbcTemplate.update("delete from spare_part where part_code not in ('SP-OIL-001', 'SP-FILTER-001')");
        jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                + "issued_quantity = 0, returned_quantity = 0");
        jdbcTemplate.update("update equipment set status = 'running'");
    }

    protected void seedDatabase() throws Exception {
        DatabaseSeeder.seed(dataSource, PASSWORD);
    }

    protected long userId(String username) {
        return queryLong("select id from `user` where username = ?", username);
    }

    protected long equipmentId(String assetCode) {
        return queryLong("select id from equipment where asset_code = ?", assetCode);
    }

    protected long partId(String partCode) {
        return queryLong("select id from spare_part where part_code = ?", partCode);
    }

    protected long orderId(String orderNo) {
        return queryLong("select id from work_order where order_no = ?", orderNo);
    }

    private long queryLong(String sql, String parameter) {
        Long id = jdbcTemplate.queryForObject(sql, Long.class, parameter);
        return id == null ? 0L : id;
    }

    protected int count(String table) {
        return queryCount("select count(*) from " + table);
    }

    protected int countWhere(String table, String condition) {
        return queryCount("select count(*) from " + table + " where " + condition);
    }

    private int queryCount(String sql) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class);
        return value == null ? 0 : value;
    }

    @SuppressWarnings("unchecked")
    protected Map<String, Object> parseJson(Object raw) {
        if (raw == null) {
            return Map.of();
        }
        return jsonMapper.readValue(TestValues.jsonText(raw), Map.class);
    }

    protected static <T> ApiException assertThrowsApi(Supplier<T> action) {
        Throwable thrown = catchThrowable(action::get);
        assertThat(thrown).isInstanceOf(ApiException.class);
        return (ApiException) thrown;
    }
}
