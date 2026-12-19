package com.equipops.shared.security;

import java.io.IOException;
import java.util.Map;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;

import com.equipops.shared.web.ApiErrorResponse;

import tools.jackson.databind.json.JsonMapper;

final class RestErrorWriter {

    private RestErrorWriter() {
    }

    static void write(JsonMapper jsonMapper, HttpServletResponse response, HttpStatus status,
                      String code, String message) throws IOException {
        ApiErrorResponse body = ApiErrorResponse.of(code, message, Map.of());
        byte[] bytes = jsonMapper.writeValueAsBytes(body);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }
}
