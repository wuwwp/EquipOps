package com.equipops.shared.security;

import java.io.IOException;
import java.util.Map;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

import com.equipops.shared.web.ApiErrorResponse;

import tools.jackson.databind.json.JsonMapper;

/** Writes the unified error envelope from filter-chain components. */
public final class RestErrorWriter {

    private RestErrorWriter() {
    }

    public static void write(JsonMapper jsonMapper, HttpServletResponse response, HttpStatus status,
                             String code, String message) throws IOException {
        write(jsonMapper, response, status, code, message, Map.of());
    }

    public static void write(JsonMapper jsonMapper, HttpServletResponse response, HttpStatus status,
                             String code, String message, Map<String, Object> details) throws IOException {
        ApiErrorResponse body = ApiErrorResponse.of(code, message, details == null ? Map.of() : details);
        byte[] bytes = jsonMapper.writeValueAsBytes(body);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }
}