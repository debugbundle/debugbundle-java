package com.debugbundle.spring.boot;

import com.debugbundle.sdk.DebugBundleClient;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

public class DebugBundleExceptionResolver implements HandlerExceptionResolver, Ordered {
    private final DebugBundleClient client;

    public DebugBundleExceptionResolver(DebugBundleClient client) {
        this.client = client;
    }

    @Override
    public ModelAndView resolveException(
            HttpServletRequest request,
            HttpServletResponse response,
            Object handler,
            Exception ex
    ) {
        if (request.getAttribute(DebugBundleRequestAttributes.EXCEPTION_CAPTURED) == null) {
            if (!isClientHttpError(ex)) {
                try {
                    client.captureException(ex, buildContext(request, response));
                } catch (RuntimeException ignored) {
                }
            }
            request.setAttribute(DebugBundleRequestAttributes.EXCEPTION_CAPTURED, Boolean.TRUE);
        }

        return null;
    }

    private static final java.util.Set<String> EXCLUDED_SERVER_ERROR_TYPES = java.util.Set.of(
            "org.springframework.beans.ConversionNotSupportedException"
    );

    private static final java.util.Set<String> KNOWN_CLIENT_ERROR_TYPES = java.util.Set.of(
            "org.springframework.http.converter.HttpMessageNotReadableException",
            "org.springframework.beans.TypeMismatchException",
            "org.springframework.validation.BindException",
            "org.springframework.security.access.AccessDeniedException"
    );

    /**
     * Routine 4xx Spring HTTP exceptions (ResponseStatusException, ErrorResponse,
     * @ResponseStatus(4xx), and standard 4xx client-input exceptions, including
     * ServletException wrappers) flow through request_event + capture policy rather
     * than opening backend_exception incidents directly.
     */
    static boolean isClientHttpError(Throwable ex) {
        if (ex == null) {
            return false;
        }
        try {
            Throwable current = ex;
            for (int depth = 0; current != null && depth < 8; depth++) {
                if (isDirectClientHttpError(current)) {
                    return true;
                }
                if (current instanceof jakarta.servlet.ServletException servletException) {
                    Throwable next = servletException.getRootCause();
                    if (next == null) {
                        next = servletException.getCause();
                    }
                    if (next == current) {
                        break;
                    }
                    current = next;
                } else {
                    break;
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
        return false;
    }

    private static boolean isDirectClientHttpError(Throwable ex) {
        if (ex instanceof ErrorResponse errorResponse) {
            int status = errorResponse.getStatusCode().value();
            return status >= 400 && status < 500;
        }
        ResponseStatus responseStatus = AnnotatedElementUtils.findMergedAnnotation(
                ex.getClass(),
                ResponseStatus.class
        );
        if (responseStatus != null) {
            int status = responseStatus.code().value();
            return status >= 400 && status < 500;
        }
        for (Class<?> cls = ex.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            if (EXCLUDED_SERVER_ERROR_TYPES.contains(cls.getName())) {
                return false;
            }
            if (KNOWN_CLIENT_ERROR_TYPES.contains(cls.getName())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    private Map<String, Object> buildContext(HttpServletRequest request, HttpServletResponse response) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("method", request.getMethod());
        context.put("path", request.getRequestURI());
        context.put("response_status", response == null ? 500 : response.getStatus());
        context.put("trace_id", request.getHeader("X-DebugBundle-Trace-Id"));
        context.put("request_id", request.getHeader("X-Request-Id"));
        return context;
    }
}
