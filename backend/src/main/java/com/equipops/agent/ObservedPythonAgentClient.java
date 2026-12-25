package com.equipops.agent;

/**
 * Python Agent 客户端的可观测性边界装饰器。
 *
 * <p>只记录一次逻辑调用的最终结果；重试细节留在传输实现与日志中。
 */
public class ObservedPythonAgentClient implements PythonAgentClient {

    private final PythonAgentClient delegate;
    private final AgentClientMetrics metrics;

    public ObservedPythonAgentClient(PythonAgentClient delegate, AgentClientMetrics metrics) {
        this.delegate = delegate;
        this.metrics = metrics;
    }

    @Override
    public PythonResponse advise(String requestJson, String internalToken, long timeoutMillis) {
        long started = System.nanoTime();
        String outcome = AgentClientMetrics.UNEXPECTED;
        try {
            PythonResponse response = delegate.advise(requestJson, internalToken, timeoutMillis);
            outcome = AgentClientMetrics.OK;
            return response;
        } catch (PythonAgentException exception) {
            outcome = outcomeFor(exception.kind());
            throw exception;
        } finally {
            metrics.record(outcome, System.nanoTime() - started);
        }
    }

    static String outcomeFor(PythonAgentException.Kind kind) {
        if (kind == null) {
            return AgentClientMetrics.UNEXPECTED;
        }
        return switch (kind) {
            case TIMEOUT -> "timeout";
            case UNREACHABLE -> "unreachable";
            case UNAUTHORIZED -> "unauthorized";
            case NON_200 -> "non_200";
            case INVALID_RESPONSE -> "invalid_response";
        };
    }
}