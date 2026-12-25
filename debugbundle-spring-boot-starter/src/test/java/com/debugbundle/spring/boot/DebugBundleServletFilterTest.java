package com.debugbundle.spring.boot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.debugbundle.sdk.DebugBundleClient;
import com.debugbundle.sdk.DebugBundleConfig;
import com.debugbundle.sdk.DebugBundleRequestScope;
import com.debugbundle.sdk.DebugBundleStatus;
import com.debugbundle.sdk.LogLevel;
import com.debugbundle.sdk.ProbeOptions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;

class DebugBundleServletFilterTest {
    @Test
    void filterBeginsAndEndsRequestScopeWithNormalizedTriggerInputs() throws Exception {
        RecordingClient client = new RecordingClient();
        DebugBundleServletFilter filter = new DebugBundleServletFilter(client);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/checkout");
        request.setQueryString("_debug_probe=query-token");
        request.addHeader("X-DebugBundle-Probe-Trigger", "header-token");
        request.addHeader("X-DebugBundle-Trace-Id", "trace-123");
        request.addHeader("X-Request-Id", "req-123");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/checkout/{id}");

        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(201);

        filter.doFilter(request, response, new MockFilterChain());

        assertThat(client.begunRequests).hasSize(1);
        assertThat(client.endedScopes).hasSize(1);
        assertThat(client.endedScopes.get(0)).isSameAs(client.begunScope);
        assertThat(client.capturedRequests).hasSize(1);

        @SuppressWarnings("unchecked")
        Map<String, Object> begunHeaders = (Map<String, Object>) client.begunRequests.get(0).get("headers");
        @SuppressWarnings("unchecked")
        Map<String, Object> begunQuery = (Map<String, Object>) client.begunRequests.get(0).get("query");

        assertThat(client.begunRequests.get(0)).containsEntry("method", "GET");
        assertThat(client.begunRequests.get(0)).containsEntry("path", "/checkout");
        assertThat(begunHeaders).containsEntry("X-DebugBundle-Probe-Trigger", "header-token");
        assertThat(begunHeaders).containsEntry("X-DebugBundle-Trace-Id", "trace-123");
        assertThat(begunQuery).containsEntry("_debug_probe", "query-token");
    }

    @Test
    void filterSwallowsSdkFailuresWithoutBreakingServletChain() {
        DebugBundleServletFilter filter = new DebugBundleServletFilter(new ThrowingClient());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/checkout");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatCode(() -> filter.doFilter(request, response, new MockFilterChain()))
                .doesNotThrowAnyException();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void filterSkipsCaptureExceptionFor4xxResponseStatusExceptionWhileStillCapturingRequest() {
        RecordingClient client = new RecordingClient();
        DebugBundleServletFilter filter = new DebugBundleServletFilter(client);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/orders/missing");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(404);

        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "not found");
        })).isInstanceOf(ResponseStatusException.class);

        assertThat(client.capturedExceptions).isEmpty();
        assertThat(client.capturedRequests).hasSize(1);
        assertThat(client.endedScopes).hasSize(1);
    }

    @Test
    void filterNeverCallsGetParameterNamesOrConsumesPostFormBody() throws Exception {
        RecordingClient client = new RecordingClient();
        DebugBundleServletFilter filter = new DebugBundleServletFilter(client);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhooks/stripe") {
            @Override
            public java.util.Enumeration<String> getParameterNames() {
                throw new AssertionError("getParameterNames must not be called");
            }

            @Override
            public String[] getParameterValues(String name) {
                throw new AssertionError("getParameterValues must not be called");
            }

            @Override
            public String getParameter(String name) {
                throw new AssertionError("getParameter must not be called");
            }

            @Override
            public Map<String, String[]> getParameterMap() {
                throw new AssertionError("getParameterMap must not be called");
            }
        };
        request.setContentType("application/x-www-form-urlencoded");
        request.setQueryString("source=stripe&tag=a&tag=b&q=hello+world");
        byte[] formBody = "secret_field=form_secret&amount=500".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        request.setContent(formBody);

        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(500);
        var downstreamBody = new java.util.concurrent.atomic.AtomicReference<String>();

        filter.doFilter(request, response, (req, res) ->
                downstreamBody.set(new String(req.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)));

        assertThat(downstreamBody).hasValue("secret_field=form_secret&amount=500");
        assertThat(client.capturedRequestObjects).hasSize(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> capturedReq = (Map<String, Object>) client.capturedRequestObjects.get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> capturedQuery = (Map<String, Object>) capturedReq.get("query");
        assertThat(capturedQuery)
                .containsEntry("source", "stripe")
                .containsEntry("tag", List.of("a", "b"))
                .containsEntry("q", "hello world")
                .doesNotContainKey("secret_field")
                .doesNotContainKey("amount");
    }

    @Test
    void filterDefersQueryParsingOnUncaptured200Requests() throws Exception {
        RecordingClient client = new RecordingClient();
        DebugBundleServletFilter filter = new DebugBundleServletFilter(client);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/health");
        request.setQueryString("page=1&sort=asc");
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);

        filter.doFilter(request, response, new MockFilterChain());

        Object lazyBegunQuery = client.begunRequests.get(0).get("query");
        var parsedField = lazyBegunQuery.getClass().getDeclaredField("parsed");
        parsedField.setAccessible(true);
        assertThat(parsedField.get(lazyBegunQuery)).isNull();

        @SuppressWarnings("unchecked")
        Object lazyCapturedQuery = ((Map<String, Object>) client.capturedRequestObjects.get(0)).get("query");
        assertThat(parsedField.get(lazyCapturedQuery)).isNull();
    }

    private static final class RecordingClient implements DebugBundleClient {
        private final List<Map<String, Object>> begunRequests = new ArrayList<>();
        private final List<DebugBundleRequestScope> endedScopes = new ArrayList<>();
        private final List<Map<String, Object>> capturedRequests = new ArrayList<>();
        private final List<Object> capturedRequestObjects = new ArrayList<>();
        private final List<Throwable> capturedExceptions = new ArrayList<>();
        private DebugBundleRequestScope begunScope;

        @Override
        public DebugBundleConfig config() {
            return DebugBundleConfig.builder().enabled(false).build();
        }

        @Override
        public void captureException(Throwable error) {
        }

        @Override
        public void captureException(Throwable error, Map<String, Object> context) {
            capturedExceptions.add(error);
        }

        @Override
        public void captureError(Throwable error) {
        }

        @Override
        public void captureLog(String message, LogLevel level) {
        }

        @Override
        public void captureLog(String message, LogLevel level, Map<String, Object> context) {
        }

        @Override
        public void captureRequest(Object request, Object response, Map<String, Object> context) {
            capturedRequestObjects.add(request);
            capturedRequests.add(context);
        }

        @Override
        public void captureMessage(String message) {
        }

        @Override
        public void captureMessage(String message, LogLevel level, Map<String, Object> context) {
        }

        @Override
        public void setContext(String key, Object value) {
        }

        @Override
        public void probe(String label, Object data) {
        }

        @Override
        public void probe(String label, Supplier<?> dataSupplier) {
        }

        @Override
        public void probe(String label, Supplier<?> dataSupplier, ProbeOptions options) {
        }

        @Override
        public DebugBundleRequestScope beginRequest(Map<String, Object> request) {
            begunRequests.add(request);
            begunScope = new DebugBundleRequestScope();
            return begunScope;
        }

        @Override
        public void endRequest(DebugBundleRequestScope scope) {
            endedScopes.add(scope);
        }

        @Override
        public CompletableFuture<Void> flush() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public DebugBundleStatus status() {
            return DebugBundleStatus.HEALTHY;
        }

        @Override
        public Optional<Instant> lastEventAt() {
            return Optional.empty();
        }
    }

    private static final class ThrowingClient implements DebugBundleClient {
        @Override
        public DebugBundleConfig config() {
            throw new IllegalStateException("config failed");
        }

        @Override
        public void captureException(Throwable error) {
            throw new IllegalStateException("capture failed");
        }

        @Override
        public void captureException(Throwable error, Map<String, Object> context) {
            throw new IllegalStateException("capture failed");
        }

        @Override
        public void captureError(Throwable error) {
            throw new IllegalStateException("capture failed");
        }

        @Override
        public void captureLog(String message, LogLevel level) {
            throw new IllegalStateException("capture failed");
        }

        @Override
        public void captureLog(String message, LogLevel level, Map<String, Object> context) {
            throw new IllegalStateException("capture failed");
        }

        @Override
        public void captureRequest(Object request, Object response, Map<String, Object> context) {
            throw new IllegalStateException("capture failed");
        }

        @Override
        public void captureMessage(String message) {
            throw new IllegalStateException("capture failed");
        }

        @Override
        public void captureMessage(String message, LogLevel level, Map<String, Object> context) {
            throw new IllegalStateException("capture failed");
        }

        @Override
        public void setContext(String key, Object value) {
            throw new IllegalStateException("context failed");
        }

        @Override
        public void probe(String label, Object data) {
            throw new IllegalStateException("probe failed");
        }

        @Override
        public void probe(String label, Supplier<?> dataSupplier) {
            throw new IllegalStateException("probe failed");
        }

        @Override
        public void probe(String label, Supplier<?> dataSupplier, ProbeOptions options) {
            throw new IllegalStateException("probe failed");
        }

        @Override
        public DebugBundleRequestScope beginRequest(Map<String, Object> request) {
            throw new IllegalStateException("begin failed");
        }

        @Override
        public void endRequest(DebugBundleRequestScope scope) {
            throw new IllegalStateException("end failed");
        }

        @Override
        public CompletableFuture<Void> flush() {
            throw new IllegalStateException("flush failed");
        }

        @Override
        public DebugBundleStatus status() {
            return DebugBundleStatus.DEGRADED;
        }

        @Override
        public Optional<Instant> lastEventAt() {
            return Optional.empty();
        }
    }
}
