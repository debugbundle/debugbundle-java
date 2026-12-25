package com.debugbundle.sdk.web;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

public final class DebugBundleWebCapture {
    private static final int MAX_QUERY_PARAMETERS = 256;

    private DebugBundleWebCapture() {
    }

    @FunctionalInterface
    public interface HeaderLookup {
        String get(String name);
    }

    public static Map<String, Object> beginRequestSnapshot(
            String method,
            String path,
            Object routeTemplate,
            Map<String, Object> headers,
            Map<String, Object> query
    ) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("method", method);
        snapshot.put("path", path);
        snapshot.put("route_template", routeTemplate);
        snapshot.put("headers", copyMap(headers));
        snapshot.put("query", copyMap(query));
        return snapshot;
    }

    public static Map<String, Object> requestSnapshot(
            String method,
            String path,
            Map<String, Object> headers,
            Map<String, Object> query
    ) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("method", method);
        snapshot.put("path", path);
        snapshot.put("headers", copyMap(headers));
        snapshot.put("query", copyMap(query));
        return snapshot;
    }

    public static Map<String, Object> responseSnapshot(int statusCode, long durationMillis) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("status_code", statusCode);
        snapshot.put("duration_ms", Math.max(0L, durationMillis));
        return snapshot;
    }

    public static Map<String, Object> context(
            String method,
            String path,
            Object routeTemplate,
            int responseStatus,
            long durationMillis,
            String traceId,
            String requestId
    ) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("method", method);
        context.put("path", path);
        context.put("route_template", routeTemplate);
        context.put("response_status", responseStatus);
        context.put("duration_ms", Math.max(0L, durationMillis));
        context.put("trace_id", traceId);
        context.put("request_id", requestId);
        return context;
    }

    public static Map<String, Object> selectedHeaders(
            HeaderLookup headerLookup,
            Iterable<String> headerNames,
            boolean includeNullValues
    ) {
        Map<String, Object> headers = new LinkedHashMap<>();
        if (headerLookup == null || headerNames == null) {
            return headers;
        }

        for (String headerName : headerNames) {
            if (headerName == null || headerName.isBlank()) {
                continue;
            }
            String value = headerLookup.get(headerName);
            if (value != null && !value.isBlank()) {
                headers.put(headerName, value);
                continue;
            }
            if (includeNullValues) {
                headers.put(headerName, null);
            }
        }
        return headers;
    }

    public static Map<String, Object> queryParameters(
            Iterable<String> parameterNames,
            Function<String, String[]> valuesByName
    ) {
        Map<String, Object> query = new LinkedHashMap<>();
        if (parameterNames == null || valuesByName == null) {
            return query;
        }

        for (String name : parameterNames) {
            if (name == null || name.isBlank()) {
                continue;
            }
            String[] values = valuesByName.apply(name);
            if (values == null || values.length == 0) {
                continue;
            }
            if (values.length == 1) {
                query.put(name, values[0]);
                continue;
            }

            List<String> listValues = new ArrayList<>();
            for (String value : values) {
                if (value != null) {
                    listValues.add(value);
                }
            }
            query.put(name, listValues);
        }
        return query;
    }

    /** Parses a raw HTTP query string safely without touching the servlet request body stream. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseQueryString(String queryString) {
        Map<String, Object> query = new LinkedHashMap<>();
        if (queryString == null || queryString.isBlank()) {
            return query;
        }
        String normalized = queryString.startsWith("?") ? queryString.substring(1) : queryString;
        if (normalized.isBlank()) {
            return query;
        }
        int parsedCount = 0;
        int start = 0;
        int length = normalized.length();
        while (start <= length && parsedCount < MAX_QUERY_PARAMETERS) {
            int amp = normalized.indexOf('&', start);
            int end = amp >= 0 ? amp : length;
            if (end > start) {
                int eq = normalized.indexOf('=', start);
                String rawKey = (eq >= 0 && eq < end) ? normalized.substring(start, eq) : normalized.substring(start, end);
                String rawValue = (eq >= 0 && eq < end) ? normalized.substring(eq + 1, end) : "";
                String key = safeUrlDecode(rawKey);
                if (!key.isBlank()) {
                    String value = safeUrlDecode(rawValue);
                    Object existing = query.get(key);
                    if (existing == null) {
                        query.put(key, value);
                    } else if (existing instanceof List<?> existingList) {
                        ((List<String>) existingList).add(value);
                    } else {
                        List<String> values = new ArrayList<>(2);
                        values.add((String) existing);
                        values.add(value);
                        query.put(key, values);
                    }
                    parsedCount++;
                }
            }
            if (amp < 0) {
                break;
            }
            start = amp + 1;
        }
        return query;
    }

    /** Returns a lazy, unmodifiable query map that defers parsing until accessed. */
    public static Map<String, Object> lazyQueryParameters(String queryString) {
        if (queryString == null || queryString.isBlank()) {
            return Map.of();
        }
        return new LazyQueryMap(queryString);
    }

    public static long durationMillis(Instant startedAt, Instant endedAt) {
        if (startedAt == null || endedAt == null) {
            return 0L;
        }
        return Math.max(0L, Duration.between(startedAt, endedAt).toMillis());
    }

    public static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static String safeUrlDecode(String raw) {
        if (raw.isEmpty() || (raw.indexOf('%') < 0 && raw.indexOf('+') < 0)) {
            return raw;
        }
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ignored) {
            return raw;
        }
    }

    private static Map<String, Object> copyMap(Map<String, Object> source) {
        if (source instanceof LazyQueryMap) {
            return source;
        }
        if (source == null || source.isEmpty()) {
            return new LinkedHashMap<>();
        }
        return new LinkedHashMap<>(source);
    }

    private static final class LazyQueryMap extends AbstractMap<String, Object> {
        private final String rawQueryString;
        private volatile Map<String, Object> parsed;

        private LazyQueryMap(String rawQueryString) {
            this.rawQueryString = rawQueryString;
        }

        private Map<String, Object> delegate() {
            Map<String, Object> current = parsed;
            if (current == null) {
                current = Collections.unmodifiableMap(parseQueryString(rawQueryString));
                parsed = current;
            }
            return current;
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            return delegate().entrySet();
        }

        @Override
        public Object get(Object key) {
            return delegate().get(key);
        }

        @Override
        public boolean containsKey(Object key) {
            return delegate().containsKey(key);
        }

        @Override
        public boolean isEmpty() {
            return delegate().isEmpty();
        }

        @Override
        public int size() {
            return delegate().size();
        }
    }
}
