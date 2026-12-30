package com.debugbundle.sdk;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

final class EventFactory {
    private static final String SCHEMA_VERSION = "2026-03-01";
    private static final String SDK_NAME = "@debugbundle/sdk-java";
    private static final String SDK_VERSION = "3.4.2";

    private final DebugBundleConfig config;
    private final Set<String> sensitiveFields;
    private final Set<String> exactFields;
    private final TelemetryPrivacy.CompiledPolicy privacyPolicy;
    private final Map<String, List<Map<String, Object>>> probeBuffers;
    private final Supplier<Long> clockMillis;

    EventFactory(
            DebugBundleConfig config,
            Set<String> sensitiveFields,
            Map<String, List<Map<String, Object>>> probeBuffers,
            Supplier<Long> clockMillis
    ) {
        this(
                config,
                sensitiveFields,
                Set.of(),
                TelemetryPrivacy.tryCompile(sensitiveFields, Set.of()),
                probeBuffers,
                clockMillis
        );
    }

    EventFactory(
            DebugBundleConfig config,
            Set<String> sensitiveFields,
            Set<String> exactFields,
            TelemetryPrivacy.CompiledPolicy privacyPolicy,
            Map<String, List<Map<String, Object>>> probeBuffers,
            Supplier<Long> clockMillis
    ) {
        this.config = config;
        this.sensitiveFields = sensitiveFields;
        this.exactFields = exactFields == null ? Set.of() : exactFields;
        this.privacyPolicy = privacyPolicy;
        this.probeBuffers = probeBuffers;
        this.clockMillis = clockMillis;
    }

    Map<String, Object> buildExceptionEvent(Throwable error, Map<String, Object> inputContext) {
        return buildExceptionEvent(error, inputContext, List.of());
    }

    Map<String, Object> buildExceptionEvent(
            Throwable error,
            Map<String, Object> inputContext,
            List<Map<String, Object>> breadcrumbs
    ) {
        return completeExceptionEvent(buildExceptionShell(error.getClass().getSimpleName(), inputContext, breadcrumbs), error);
    }

    Map<String, Object> buildExceptionShell(
            String name, Map<String, Object> inputContext, List<Map<String, Object>> breadcrumbs
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name.isEmpty() ? "Throwable" : name);
        payload.put("message", "[exception details unavailable]");
        payload.put("handled", true);
        payload.put("runtime", Map.of("version", "unavailable", "thread_id", Thread.currentThread().getId()));
        payload.put("stack", "[exception details unavailable: input no longer reachable]");

        Map<String, Object> request = extractMap(inputContext, "request");
        payload.put("request", redact(requestPayload(request)));

        Map<String, Object> response = extractMap(inputContext, "response");
        payload.put("response", redact(responsePayload(response)));

        Map<String, Object> probeData = config.probeFlushOnError() ? flushProbeData() : Map.of();
        if (!probeData.isEmpty() || !breadcrumbs.isEmpty()) {
            List<Map<String, Object>> items = new ArrayList<>();
            if (probeData.get("items") instanceof List<?> bufferedProbes) {
                for (Object item : bufferedProbes) {
                    if (item instanceof Map<?, ?> probe) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> safeProbe = (Map<String, Object>) probe;
                        items.add(safeProbe);
                    }
                }
            }
            items.addAll(breadcrumbs);
            payload.put("probe_data", Map.of("version", 1, "items", items));
        }

        return baseEvent("backend_exception", payload, extractCorrelation(inputContext), residualContext(inputContext));
    }

    Map<String, Object> completeExceptionEvent(Map<String, Object> shell, Throwable error) {
        return completeExceptionEvent(shell, error, config.captureExceptionEvidence());
    }

    Map<String, Object> completeExceptionEvent(Map<String, Object> shell, Throwable error, boolean evidence) {
        Map<String, Object> event = new LinkedHashMap<>(shell);
        Map<String, Object> payload = new LinkedHashMap<>(extractMap(shell, "payload"));
        Map<String, Object> runtime = RuntimeFacts.capture();
        runtime.put("thread_id", extractMap(payload, "runtime").get("thread_id"));
        payload.put("runtime", runtime);
        if (error != null) {
            payload.put("message", safeThrowableMessage(error));
            var snapshot = ExceptionSnapshot.capture(error, this::safeThrowableMessage, evidence, Boolean.FALSE.equals(payload.get("handled")));
            payload.put("stack", snapshot.stack());
            if (snapshot.evidence() != null) payload.put("exception_evidence", snapshot.evidence());
        }
        event.put("payload", payload);
        if (Boolean.FALSE.equals(payload.get("handled"))) ExceptionEvidenceBudget.fitFatal(event);
        return event;
    }

    Map<String, Object> buildReportedStackEvent(
            String name,
            String message,
            String stack,
            Map<String, Object> inputContext,
            Instant occurredAt
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("message", message);
        payload.put("stack", stack);
        payload.put("handled", true);
        // Stack-pressure fallback can run on a logger caller. DNS/host discovery
        // belongs to the native exception worker, never this bounded text path.
        payload.put("runtime", Map.of("version", System.getProperty("java.version", "unknown"),
                "thread_id", inputContext.getOrDefault("thread_id", Thread.currentThread().getId())));
        Map<String, Object> request = extractMap(inputContext, "request");
        payload.put("request", redact(requestPayload(request.isEmpty() ? inputContext : request)));
        Map<String, Object> response = extractMap(inputContext, "response");
        payload.put("response", redact(responsePayload(response.isEmpty() ? inputContext : response)));
        return baseEvent("backend_exception", payload, extractCorrelation(inputContext),
                residualContext(inputContext), occurredAt);
    }

    Map<String, Object> buildDiagnosticEvent(Map<String, Object> payload, Map<String, Object> context) {
        return baseEvent("diagnostic_context", payload, extractCorrelation(context), Map.of());
    }

    Map<String, Object> buildLogEvent(String message, LogLevel level, Map<String, Object> inputContext) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("level", level.name().toLowerCase(Locale.ROOT));
        payload.put("message", message);
        payload.put("attributes", redact(residualContext(inputContext)));
        return baseEvent("log_event", payload, extractCorrelation(inputContext), new LinkedHashMap<>());
    }

    Map<String, Object> buildRequestEvent(Object request, Object response, Map<String, Object> inputContext) {
        Map<String, Object> requestMap = new LinkedHashMap<>();
        requestMap.putAll(asMap(request));

        Map<String, Object> responseMap = asMap(response);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("method", firstString(requestMap.get("method"), "UNKNOWN"));
        payload.put("path", firstString(requestMap.get("path"), "/"));
        payload.put("query", redact(asMap(requestMap.get("query"))));
        payload.put("headers", redact(asMap(requestMap.get("headers"))));
        payload.put("response_status", firstNumber(responseMap.get("status_code"), 0));
        payload.put("duration_ms", firstNumber(responseMap.get("duration_ms"), 0));
        Map<String, Object> eventContext = residualContext(inputContext);
        if (eventContext.get("route_template") instanceof String routeTemplate && !routeTemplate.isBlank()) {
            payload.put("route_template", routeTemplate);
        }
        return baseEvent("request_event", payload, extractCorrelation(inputContext), eventContext);
    }

    Map<String, Object> buildMessageEvent(String message, LogLevel level, Map<String, Object> inputContext) {
        return buildLogEvent(message, level, inputContext);
    }

    Map<String, Object> buildProbeEvent(
            String label,
            Object data,
            String activationId,
            String probeLabelPattern,
            Map<String, Object> inputContext
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("label", label);
        payload.put("data", normalizeProbeData(data));
        payload.put("activation_id", activationId);
        payload.put("probe_label_pattern", probeLabelPattern);
        return baseEvent("probe_event", payload, extractCorrelation(inputContext), residualContext(inputContext));
    }

    Map<String, Object> buildErrorSuppressedEvent(EventSuppressionTracker.SuppressionAggregate aggregate) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("fingerprint", aggregate.fingerprint());
        payload.put("suppressed_count", aggregate.suppressedCount());
        payload.put("window_seconds", aggregate.windowSeconds());
        payload.put("first_seen", isoTimestamp(aggregate.firstSeen()));
        payload.put("last_seen", isoTimestamp(aggregate.lastSeen()));
        return baseEvent("error_suppressed", payload, Map.of(), Map.of(), aggregate.lastSeen());
    }

    void bufferProbe(String label, Object data) {
        if (config.maxProbeLabels() <= 0 || config.maxProbeEntriesPerLabel() <= 0) return;
        String safeLabel;
        try {
            safeLabel = (String) TelemetryPrivacy.protect(label, privacyPolicy);
        } catch (RuntimeException ignored) {
            return;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("label", safeLabel);
        entry.put("data", normalizeProbeData(data));
        entry.put("timestamp", isoTimestamp(now()));
        entry.put("activation_id", null);
        synchronized (probeBuffers) {
            if (!probeBuffers.containsKey(safeLabel) && probeBuffers.size() >= config.maxProbeLabels()) {
                return;
            }
            List<Map<String, Object>> entries = probeBuffers.computeIfAbsent(safeLabel, ignored -> new ArrayList<>());
            entries.add(entry);
            while (entries.size() > config.maxProbeEntriesPerLabel()) {
                entries.remove(0);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> normalizeProbeData(Object data) {
        Object redacted;
        try {
            redacted = TelemetryPrivacy.protect(redact(data), privacyPolicy);
        } catch (RuntimeException ignored) {
            redacted = "[REDACTED]";
        }
        if (redacted instanceof Map<?, ?>) {
            return new LinkedHashMap<>((Map<String, Object>) redacted);
        }

        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("value", redacted);
        return wrapped;
    }

    private Map<String, Object> baseEvent(
            String eventType,
            Map<String, Object> payload,
            Map<String, Object> correlation,
            Map<String, Object> eventContext
    ) {
        return baseEvent(eventType, payload, correlation, eventContext, now());
    }

    private Map<String, Object> baseEvent(
            String eventType,
            Map<String, Object> payload,
            Map<String, Object> correlation,
            Map<String, Object> eventContext,
            Instant occurredAt
    ) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("schema_version", SCHEMA_VERSION);
        event.put("event_id", UUID.randomUUID().toString());
        event.put("event_type", eventType);
        event.put("sdk_name", SDK_NAME);
        event.put("sdk_version", SDK_VERSION);
        event.put("occurred_at", isoTimestamp(occurredAt));
        Map<String, Object> service = new LinkedHashMap<>();
        service.put("name", config.service());
        service.put("runtime", "java");
        service.put("framework", null);
        service.put("environment", config.environment());
        event.put("service", service);
        if (!correlation.isEmpty()) {
            event.put("correlation", correlation);
        }
        if (!eventContext.isEmpty()) {
            event.put("context", redactContextPreservingProtocol(eventContext));
        }
        event.put("payload", redactPayloadPreservingProtocol(eventType, payload));
        return event;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> redactContextPreservingProtocol(Map<String, Object> eventContext) {
        Map<String, Object> copy = new LinkedHashMap<>(eventContext);
        Map<String, Object> preserved = new LinkedHashMap<>();
        if (copy.containsKey("evidence_reference") && EvidenceWire.reference(copy.get("evidence_reference"))) {
            preserved.put("evidence_reference", copy.remove("evidence_reference"));
        }
        if (copy.containsKey("evidence_limits") && ProtocolPrivacyBoundary.isValidEvidenceLimits(copy.get("evidence_limits"))) {
            preserved.put("evidence_limits", copy.remove("evidence_limits"));
        }
        Map<String, Object> result = new LinkedHashMap<>((Map<String, Object>) redact(copy));
        result.putAll(preserved);
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> redactPayloadPreservingProtocol(String eventType, Map<String, Object> payload) {
        if ("diagnostic_context".equals(eventType)) {
            return new LinkedHashMap<>(payload);
        }
        Map<String, Object> copy = new LinkedHashMap<>(payload);
        Map<String, Object> preserved = new LinkedHashMap<>();
        if ("error_suppressed".equals(eventType) && "queue_pressure".equals(copy.get("reason"))) {
            preserved.put("reason", copy.remove("reason"));
        }
        Map<String, Object> result = new LinkedHashMap<>((Map<String, Object>) redact(copy));
        result.putAll(preserved);
        return result;
    }

    private Map<String, Object> extractCorrelation(Map<String, Object> inputContext) {
        Object correlationValue = inputContext.get("correlation");
        Map<String, Object> correlation = asMap(correlationValue);
        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("request_id", firstNonNull(correlation.get("request_id"), inputContext.get("request_id")));
        normalized.put("trace_id", firstNonNull(correlation.get("trace_id"), inputContext.get("trace_id")));
        normalized.put("session_id", firstNonNull(correlation.get("session_id"), inputContext.get("session_id")));
        normalized.put("user_id_hash", firstNonNull(correlation.get("user_id_hash"), inputContext.get("user_id_hash")));
        return normalized;
    }

    private Map<String, Object> residualContext(Map<String, Object> inputContext) {
        Map<String, Object> context = new LinkedHashMap<>(inputContext);
        context.remove("request");
        context.remove("response");
        context.remove("correlation");
        context.remove("request_id");
        context.remove("trace_id");
        context.remove("session_id");
        context.remove("user_id_hash");
        return context;
    }

    private Map<String, Object> flushProbeData() {
        synchronized (probeBuffers) {
            if (probeBuffers.isEmpty()) {
                return Map.of();
            }

            List<Map<String, Object>> items = new ArrayList<>();
            for (List<Map<String, Object>> entries : probeBuffers.values()) {
                items.addAll(entries);
            }
            probeBuffers.clear();
            return Map.of("version", 1, "items", items);
        }
    }

    private String safeThrowableMessage(Throwable error) {
        try {
            String message = error.getMessage();
            if (message == null || message.isBlank()) return fallbackThrowableName(error);
            String safe = (String) TelemetryPrivacy.protect(message, privacyPolicy);
            return safe.length() <= 4_096 ? safe : safe.substring(0, 4_096);
        } catch (Throwable ignored) {
            return fallbackThrowableName(error);
        }
    }

    private String fallbackThrowableName(Throwable error) {
        String simple = error.getClass().getSimpleName();
        if (simple != null && !simple.isBlank()) return simple;
        String name = error.getClass().getName();
        return name != null && !name.isBlank() ? name : "Throwable";
    }

    private Map<String, Object> requestPayload(Map<String, Object> request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("method", firstString(request.get("method"), "UNKNOWN"));
        payload.put("path", firstString(request.get("path"), "/"));
        payload.put("query", asMap(request.get("query")));
        payload.put("headers", asMap(request.get("headers")));
        if (request.containsKey("body")) {
            payload.put("body", request.get("body"));
        }
        return payload;
    }

    private Map<String, Object> responsePayload(Map<String, Object> response) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status_code", firstNumber(response.get("status_code"), 0));
        if (response.containsKey("headers")) {
            payload.put("headers", asMap(response.get("headers")));
        }
        if (response.containsKey("body")) {
            payload.put("body", response.get("body"));
        }
        return payload;
    }

    private String firstString(Object value, String fallback) {
        if (value instanceof String stringValue && !stringValue.isBlank()) {
            return stringValue;
        }
        return fallback;
    }

    private Number firstNumber(Object value, Number fallback) {
        if (value instanceof Number numberValue) {
            return numberValue;
        }
        return fallback;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> extractMap(Map<String, Object> source, String key) {
        Object value = source.get(key);
        if (value instanceof Map<?, ?> mapValue) {
            return (Map<String, Object>) mapValue;
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> mapValue) {
            return (Map<String, Object>) mapValue;
        }
        return Map.of();
    }

    private Object redact(Object value) {
        return Redaction.redact(value, sensitiveFields, exactFields);
    }

    private String isoTimestamp(Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant);
    }

    private Instant now() {
        return Instant.ofEpochMilli(clockMillis.get());
    }

    private Object firstNonNull(Object first, Object second) {
        return first != null ? first : second;
    }
}
