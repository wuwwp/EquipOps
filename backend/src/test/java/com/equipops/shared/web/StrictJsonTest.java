package com.equipops.shared.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.equipops.identity.web.LoginRequest;
import com.equipops.intake.AlarmEventRequest;
import com.equipops.intake.CreateWorkOrderRequest;
import com.equipops.intake.DedupReviewRequest;
import com.equipops.intake.SimulatedAlarmRequest;
import com.equipops.permit.SafetyConfirmationRequest;
import com.equipops.repair.PauseRequest;
import com.equipops.repair.RepairRecordRequest;

class StrictJsonTest {

    @Test
    void rejectsDuplicateKeysAtAnyLevelWithoutLastValueWinning() {
        assertBadRequest("{\"username\":\"a\",\"username\":\"b\",\"password\":\"DemoPass123\"}",
                LoginRequest.class);
        assertBadRequest("{\"decision\":\"resolved_merged\",\"comment\":\"x\",\"comment\":\"y\"}",
                DedupReviewRequest.class);
        assertBadRequest("{\"expected_version\":0,\"checks\":[{\"check_code\":\"loto\",\"satisfied\":true,"
                + "\"satisfied\":false}]}", SafetyConfirmationRequest.class);
        assertBadRequest("{\"expected_version\":0,\"expected_version\":1,\"checks\":[{\"check_code\":\"loto\","
                + "\"satisfied\":true}]}", SafetyConfirmationRequest.class);
    }

    @Test
    void rejectsScalarCoercionInsteadOfBinding() {
        assertBadRequest("{\"equipment_id\":100.75,\"fault_type_code\":\"overheat\",\"description\":\"x\"}",
                CreateWorkOrderRequest.class);
        assertBadRequest("{\"equipment_id\":\"100\",\"fault_type_code\":\"overheat\",\"description\":\"x\"}",
                CreateWorkOrderRequest.class);
        assertBadRequest("{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":123}",
                CreateWorkOrderRequest.class);
        assertBadRequest("{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":\"x\","
                + "\"is_downtime\":\"false\"}", CreateWorkOrderRequest.class);
        assertBadRequest("{\"decision\":123,\"comment\":\"x\"}", DedupReviewRequest.class);
        assertBadRequest("{\"decision\":\"resolved_merged\",\"comment\":123}", DedupReviewRequest.class);
        assertBadRequest("{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"temperature_c\":105.5}",
                SimulatedAlarmRequest.class);
        assertBadRequest("{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"is_downtime\":1}",
                SimulatedAlarmRequest.class);
        assertBadRequest("{\"equipment_code\":\"CP-01-001\",\"source_event_id\":"
                + "\"00000000-0000-4000-8000-000000000001\","
                + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"temperature_c\":105.5}",
                AlarmEventRequest.class);
    }

    @Test
    void rejectsDuplicateAlarmKeysBeforeAnyPayloadWork() {
        assertBadRequest("{\"equipment_code\":\"CP-01-001\",\"source_event_id\":"
                + "\"00000000-0000-4000-8000-000000000001\","
                + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                + "\"alarm_code\":\"E057\",\"alarm_code\":\"E058\"}",
                AlarmEventRequest.class);
        assertBadRequest("{\"equipment_code\":\"CP-01-001\",\"source_event_id\":\"not-a-uuid\","
                + "\"source_event_id\":\"00000000-0000-4000-8000-000000000001\","
                + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\"}",
                AlarmEventRequest.class);
    }

    @Test
    void distinguishesMissingExplicitNullAndTypeErrorsPerOpenApi() {
        ApiException missing = assertApiException("{\"username\":\"a\"}", LoginRequest.class);
        assertThat(missing.getMessage()).contains("字段缺失").contains("password");
        ApiException explicitNull = assertApiException(
                "{\"username\":\"a\",\"password\":null}", LoginRequest.class);
        assertThat(explicitNull.getMessage()).contains("不能为 null").contains("password");
        ApiException typeError = assertApiException(
                "{\"username\":123,\"password\":\"DemoPass123\"}", LoginRequest.class);
        assertThat(typeError.getMessage()).contains("类型错误").contains("username");

        ApiException nonNullableNull = assertApiException(
                "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"title\":null}",
                SimulatedAlarmRequest.class);
        assertThat(nonNullableNull.getMessage()).contains("不能为 null").contains("title");

        PauseRequest pause = StrictJson.bind(
                "{\"reason\":\"waiting_parts\",\"note\":null,\"parts\":[{\"part_id\":1,\"quantity\":\"1.00\"}]}",
                PauseRequest.class);
        assertThat(pause.note()).isNull();
        assertThat(pause.parts()).hasSize(1);
        SafetyConfirmationRequest confirmation = StrictJson.bind(
                "{\"expected_version\":0,\"checks\":[{\"check_code\":\"loto\",\"satisfied\":true,"
                        + "\"evidence\":null}]}",
                SafetyConfirmationRequest.class);
        assertThat(confirmation.checks().getFirst().evidence()).isNull();
    }

    @Test
    void rejectsUnknownFieldsIncludingNestedObjects() {
        assertBadRequest("{\"reason\":\"waiting_parts\",\"parts\":[{\"part_id\":1,\"quantity\":\"1.00\"}],"
                + "\"extra\":1}", PauseRequest.class);
        assertBadRequest("{\"reason\":\"waiting_parts\",\"parts\":null}", PauseRequest.class);
        assertBadRequest("{\"reason\":\"waiting_parts\",\"parts\":[{\"part_id\":1,\"quantity\":1.0}]}",
                PauseRequest.class);
        assertBadRequest("{\"reason\":\"waiting_parts\",\"parts\":[{\"part_id\":1,\"quantity\":\"1.00\","
                + "\"extra\":1}]}", PauseRequest.class);
        assertBadRequest("{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":\"x\","
                + "\"extra\":1}", CreateWorkOrderRequest.class);
        assertBadRequest("{\"expected_version\":0,\"checks\":[{\"check_code\":\"loto\",\"satisfied\":true,"
                + "\"unexpected\":1}]}", SafetyConfirmationRequest.class);
    }

    @Test
    void enforcesDecimalStringFormatAndCanonicalPrecision() {
        SimulatedAlarmRequest valid = StrictJson.bind(
                "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"temperature_c\":\"1.230\"}",
                SimulatedAlarmRequest.class);
        assertThat(valid.temperature_c()).isEqualByComparingTo(new BigDecimal("1.23"));

        assertBadRequest("{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"temperature_c\":\"1.234\"}",
                SimulatedAlarmRequest.class);
        assertBadRequest("{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"temperature_c\":\"1e2\"}",
                SimulatedAlarmRequest.class);
        assertBadRequest("{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"temperature_c\":\"1234567890123\"}",
                SimulatedAlarmRequest.class);
    }

    @Test
    void bindsValidDtoAndRejectsInvalidUtf8Requests() {
        CreateWorkOrderRequest request = StrictJson.bind(
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":\"高温\"}",
                CreateWorkOrderRequest.class);
        assertThat(request.equipment_id()).isEqualTo(100L);
        assertThat(request.description()).isEqualTo("高温");
        RepairRecordRequest record = StrictJson.bind(
                "{\"cause\":\"过热\",\"measures\":\"更换\",\"test_result\":\"正常\",\"labor_hours\":\"1.50\"}",
                RepairRecordRequest.class);
        assertThat(record.labor_hours()).isEqualByComparingTo(new BigDecimal("1.50"));

        assertBadRequest("{\"username\":\"a\",\"password\":\"x\",}", LoginRequest.class);
        assertBadRequest(() -> StrictRequestBody.decode(new byte[] {(byte) 0xFF}));
    }

    private static <T> void assertBadRequest(String json, Class<T> type) {
        assertBadRequest(() -> StrictJson.bind(json, type));
    }

    private static void assertBadRequest(Runnable action) {
        assertApiException(action);
    }

    private static <T> ApiException assertApiException(String json, Class<T> type) {
        return assertApiException(() -> StrictJson.bind(json, type));
    }

    private static ApiException assertApiException(Runnable action) {
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(action::run);
        assertThat(thrown).isInstanceOf(ApiException.class);
        ApiException exception = (ApiException) thrown;
        assertThat(exception.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exception.code()).isEqualTo("VALIDATION_ERROR");
        return exception;
    }
}
