package com.equipops.shared.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@ExtendWith(OutputCaptureExtension.class)
class TraceIdFilterTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new TestController())
                .setControllerAdvice(new GlobalExceptionHandler(
                        new com.equipops.shared.security.AuthzDenialLogger()))
                .addFilters(new TraceIdFilter())
                .build();
    }

    @Test
    void generatesTraceIdWhenHeaderIsMissing() throws Exception {
        MvcResult result = mockMvc.perform(get("/test/trace"))
                .andExpect(status().isOk())
                .andExpect(header().exists(TraceIdFilter.TRACE_ID_HEADER))
                .andExpect(jsonPath("$.trace_id").isNotEmpty())
                .andReturn();

        String headerValue = result.getResponse().getHeader(TraceIdFilter.TRACE_ID_HEADER);
        assertThat(headerValue).matches("[0-9a-f-]{36}");
        assertThat(result.getResponse().getContentAsString()).contains(headerValue);
        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @Test
    void propagatesValidIncomingTraceId() throws Exception {
        String incoming = "client-trace-123";
        MvcResult result = mockMvc.perform(get("/test/trace").header(TraceIdFilter.TRACE_ID_HEADER, incoming))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, incoming))
                .andExpect(jsonPath("$.trace_id").value(incoming))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).contains(incoming);
    }

    @Test
    void replacesInvalidIncomingTraceId() throws Exception {
        MvcResult result = mockMvc.perform(get("/test/trace").header(TraceIdFilter.TRACE_ID_HEADER, "bad id!"))
                .andExpect(status().isOk())
                .andExpect(header().exists(TraceIdFilter.TRACE_ID_HEADER))
                .andReturn();

        assertThat(result.getResponse().getHeader(TraceIdFilter.TRACE_ID_HEADER)).isNotEqualTo("bad id!");
    }

    @Test
    void errorResponseContainsTraceIdAndLogsIt(CapturedOutput output) throws Exception {
        MvcResult result = mockMvc.perform(get("/test/error"))
                .andExpect(status().isInternalServerError())
                .andExpect(header().exists(TraceIdFilter.TRACE_ID_HEADER))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.trace_id").isNotEmpty())
                .andReturn();

        String traceId = result.getResponse().getHeader(TraceIdFilter.TRACE_ID_HEADER);
        assertThat(result.getResponse().getContentAsString()).contains("\"trace_id\":\"" + traceId + "\"");
        assertThat(output.getAll()).contains(traceId);
        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @RestController
    static class TestController {

        @GetMapping("/test/trace")
        Map<String, String> trace() {
            return Map.of("trace_id", String.valueOf(TraceIdFilter.currentTraceId()));
        }

        @GetMapping("/test/error")
        String error() {
            throw new IllegalStateException("boom");
        }
    }
}
