package com.equipops.agent;

public interface PythonAgentClient {

    record PythonResponse(int statusCode, String body) {
    }

    class PythonAgentException extends RuntimeException {

        public enum Kind {
            TIMEOUT,
            UNREACHABLE,
            UNAUTHORIZED,
            NON_200,
            INVALID_RESPONSE
        }

        private final Kind kind;
        private final Integer httpStatus;

        public PythonAgentException(Kind kind, Integer httpStatus, String message) {
            super(message);
            this.kind = kind;
            this.httpStatus = httpStatus;
        }

        public Kind kind() {
            return kind;
        }

        public Integer httpStatus() {
            return httpStatus;
        }
    }

    /**
     * Performs a bounded POST /advise. Only a failed TCP connect (request never delivered)
     * is retried once; timeouts and other I/O errors are not retried.
     */
    PythonResponse advise(String requestJson, String internalToken, long timeoutMillis);
}