package com.equipops.telemetry;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.equipops.shared.web.ApiException;

import jakarta.annotation.PreDestroy;

/**
 * Paho MQTT subscriber for equipops/telemetry/+. Disabled by default so tests
 * and local runs do not require a broker; enable with MQTT_ENABLED=true
 * (or equipops.telemetry.mqtt.enabled=true).
 *
 * Incoming messages are handed to a single-thread executor so threshold
 * evaluation and alarm aggregation for one device keep arrival order. With
 * manual acks enabled, Paho's QoS1 PUBACK is sent only after the worker
 * finishes persisting or deliberately dropping the message, so a crash before
 * commit causes redelivery (deduped by source_event_id). Malformed, duplicate
 * or conflicting messages are logged and dropped without touching the
 * database, then acknowledged.
 */
@Component
@ConditionalOnProperty(prefix = "equipops.telemetry.mqtt", name = "enabled", havingValue = "true")
public class MqttTelemetrySubscriber implements MqttCallbackExtended {

    private static final Logger log = LoggerFactory.getLogger(MqttTelemetrySubscriber.class);
    private static final int QOS = 1;

    private final TelemetryProperties properties;
    private final TelemetryIngestionService ingestionService;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mqtt-telemetry-worker");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService reconnectScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mqtt-telemetry-connector");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicInteger connectAttempts = new AtomicInteger();

    private volatile MqttClient client;
    private volatile boolean shuttingDown;

    public MqttTelemetrySubscriber(TelemetryProperties properties,
                                   TelemetryIngestionService ingestionService) {
        this.properties = properties;
        this.ingestionService = ingestionService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        TelemetryProperties.Mqtt mqtt = properties.mqtt();
        if (!mqtt.enabled()) {
            return;
        }
        reconnectScheduler.execute(this::attemptConnect);
    }

    /**
     * Paho's automaticReconnect only retries after an established connection
     * drops; a broker that is down when the backend starts would otherwise
     * stay unsubscribed forever. Retry initial connect with bounded backoff.
     */
    private void attemptConnect() {
        if (shuttingDown) {
            return;
        }
        TelemetryProperties.Mqtt mqtt = properties.mqtt();
        try {
            connectAndSubscribe(mqtt);
            connectAttempts.set(0);
        } catch (MqttException exception) {
            int attempt = connectAttempts.incrementAndGet();
            long delaySeconds = Math.min(30L, 5L * attempt);
            log.error("MQTT connect failed at startup (broker={}, attempt={}): {}; retry in {}s",
                    mqtt.brokerUrl(), attempt, exception.getMessage(), delaySeconds);
            if (!shuttingDown) {
                reconnectScheduler.schedule(this::attemptConnect, delaySeconds, TimeUnit.SECONDS);
            }
        }
    }

    private void connectAndSubscribe(TelemetryProperties.Mqtt mqtt) throws MqttException {
        String clientId = (mqtt.clientId() == null || mqtt.clientId().isBlank())
                ? "equipops-backend-" + UUID.randomUUID().toString().substring(0, 8)
                : mqtt.clientId();
        MqttClient mqttClient = new MqttClient(
                mqtt.brokerUrl(), clientId, new MemoryPersistence());
        try {
            mqttClient.setCallback(this);
            mqttClient.setManualAcks(true);
            MqttConnectOptions options = new MqttConnectOptions();
            options.setCleanSession(true);
            options.setAutomaticReconnect(true);
            options.setMaxReconnectDelay(30_000);
            options.setConnectionTimeout(5);
            options.setKeepAliveInterval(30);
            if (mqtt.username() != null && !mqtt.username().isBlank()) {
                options.setUserName(mqtt.username());
                options.setPassword(mqtt.password() == null ? new char[0] : mqtt.password().toCharArray());
            }
            mqttClient.connect(options);
            mqttClient.subscribe(mqtt.topic(), mqtt.qos());
            this.client = mqttClient;
            log.info("MQTT telemetry subscriber connected: broker={} clientId={} topic={} qos={} cleanSession=true",
                    mqtt.brokerUrl(), clientId, mqtt.topic(), mqtt.qos());
        } catch (MqttException exception) {
            try {
                if (mqttClient.isConnected()) {
                    mqttClient.disconnect(1000);
                }
                mqttClient.close();
            } catch (MqttException closeFailure) {
                log.debug("MQTT cleanup after failed connect: {}", closeFailure.getMessage());
            }
            throw exception;
        }
    }

    @Override
    public void connectionLost(Throwable cause) {
        if (!shuttingDown) {
            log.warn("MQTT connection lost, Paho automatic reconnect active: {}",
                    cause == null ? "unknown" : cause.getMessage());
        }
    }

    @Override
    public void connectComplete(boolean reconnect, String serverURI) {
        if (!reconnect || shuttingDown) {
            return;
        }
        TelemetryProperties.Mqtt mqtt = properties.mqtt();
        try {
            MqttClient current = this.client;
            if (current != null) {
                current.subscribe(mqtt.topic(), mqtt.qos());
                log.info("MQTT reconnected, resubscribed topic={} qos={}", mqtt.topic(), mqtt.qos());
            }
        } catch (MqttException exception) {
            log.warn("MQTT resubscribe failed after reconnect: {}", exception.getMessage());
        }
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) {
        if (shuttingDown) {
            return;
        }
        byte[] payloadBytes = message.getPayload();
        String rawJson = new String(payloadBytes, StandardCharsets.UTF_8);
        int messageId = message.getId();
        int qos = message.getQos();
        worker.execute(() -> {
            try {
                handleMessage(topic, rawJson);
            } finally {
                acknowledge(messageId, qos);
            }
        });
    }

    private void acknowledge(int messageId, int qos) {
        if (qos == 0) {
            return;
        }
        MqttClient current = this.client;
        if (current == null) {
            return;
        }
        try {
            current.messageArrivedComplete(messageId, qos);
        } catch (MqttException exception) {
            log.debug("MQTT manual ack failed for messageId={}: {}", messageId, exception.getMessage());
        }
    }

    private void handleMessage(String topic, String rawJson) {
        try {
            TelemetryIngestOutcome outcome = ingestionService.ingest(rawJson, "mqtt:" + topic);
            if (outcome.duplicate()) {
                log.info("[MQTT duplicate] topic={} ignored without re-evaluation", topic);
            } else if (outcome.stored()) {
                log.debug("[MQTT telemetry] topic={} equipment={} alarms={}",
                        topic, outcome.telemetry().asset_code(), outcome.alarms().size());
            }
        } catch (TelemetryValidationException exception) {
            log.warn("[MQTT rejected] topic={} reason={}", topic, exception.getMessage());
        } catch (ApiException exception) {
            log.warn("[MQTT alarm linked rejected] topic={} code={} message={}",
                    topic, exception.getCode(), exception.getMessage());
        } catch (RuntimeException exception) {
            log.error("[MQTT ingestion failed] topic={}", topic, exception);
        }
    }

    @Override
    public void deliveryComplete(IMqttDeliveryToken token) {
        // subscriber only; publishing is done by the Python simulator
    }

    @PreDestroy
    public void stop() {
        shuttingDown = true;
        reconnectScheduler.shutdownNow();
        worker.shutdown();
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        MqttClient current = this.client;
        if (current != null) {
            try {
                if (current.isConnected()) {
                    current.disconnect(1000);
                }
                current.close();
            } catch (MqttException exception) {
                log.debug("MQTT shutdown error: {}", exception.getMessage());
            }
        }
    }
}