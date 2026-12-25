package com.equipops.shared.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;

import com.equipops.shared.web.TraceIdFilter;

@ExtendWith(OutputCaptureExtension.class)
class AuthzDenialLoggerTest {

    private final AuthzDenialLogger logger = new AuthzDenialLogger();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void logsOnlyOncePerRequestAndSanitizesUnsafeFields(CapturedOutput output) {
        MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, "trace-dedup-0001");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/work-orders/123");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/work-orders/{id}");
        request.setAttribute(AuthzDenialLogger.REQUIRED_PERMISSION_ATTRIBUTE, "work_order:read");

        logger.logDenied(request, AuthzDenialReason.OUT_OF_SCOPE, HttpStatus.NOT_FOUND);
        logger.logDenied(request, AuthzDenialReason.PERMISSION_DENIED, HttpStatus.FORBIDDEN);

        var lines = Arrays.stream(output.getOut().split("\\R"))
                .filter(line -> line.contains("event=authz_denied"))
                .filter(line -> line.contains("trace_id=trace-dedup-0001"))
                .toList();
        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst())
                .contains("route_template=/api/work-orders/{id}")
                .contains("reason=OUT_OF_SCOPE")
                .contains("http_status=404");
    }

    @Test
    void replacesUnsafeFieldValuesWithPlaceholderAndIgnoresNonDenialReasons(CapturedOutput output) {
        MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, "trace-sanitize-0001");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/work-orders/123");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/work-orders/{id}\nforged=line");
        request.setAttribute(AuthzDenialLogger.REQUIRED_PERMISSION_ATTRIBUTE, "work_order:read token=secret");

        logger.logDenied(request, AuthzDenialReason.NOT_FOUND, HttpStatus.NOT_FOUND);
        logger.logDenied(request, AuthzDenialReason.STATE_CONFLICT, HttpStatus.CONFLICT);

        assertThat(Arrays.stream(output.getOut().split("\\R"))
                .filter(line -> line.contains("trace_id=trace-sanitize-0001")))
                .isEmpty();

        logger.logDenied(request, AuthzDenialReason.PERMISSION_DENIED, HttpStatus.FORBIDDEN);

        var lines = Arrays.stream(output.getOut().split("\\R"))
                .filter(line -> line.contains("event=authz_denied"))
                .filter(line -> line.contains("trace_id=trace-sanitize-0001"))
                .toList();
        assertThat(lines).hasSize(1);
        String line = lines.getFirst();
        assertThat(line)
                .contains("permission=-")
                .contains("route_template=-")
                .doesNotContain("forged")
                .doesNotContain("token=secret")
                .doesNotContain("123");
    }
}