package com.debugbundle.sdk;

import java.time.Instant;
import java.lang.ref.WeakReference;
import java.util.function.BiFunction;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.Consumer;

/** Owns finite, privacy-safe pending events and all blocking transport calls. */
final class EventDeliveryWorker {
    private static final int MAX_EVENTS = 1_000;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int MAX_CAPTURE_RESERVATIONS = 64;
    private static final int MAX_FLUSH_WAITERS = 64;

    private final DebugBundleConfig config;
    private final EvidenceDeliveryState evidence;
    private final Consumer<Map<String, Object>> releaseEvidence;
    private final Function<Map<String, Object>, Map<String, Object>> finalGate;
    private final DebugBundleTransport transport;
    private final Supplier<Long> clockMillis;
    private final Runnable beforeFlush;
    private final LongFunction<Map<String, Object>> pressureAggregate;
    private final Function<Map<String, Object>, Map<String, Object>> finalizeEvent;
    private final BiFunction<Map<String, Object>, Throwable, Map<String, Object>> snapshotException;
    private final AtomicBoolean snapshotQueued = new AtomicBoolean();
    private final ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1,
            new DebugBundleThreadFactory("debugbundle-java-flush")
    );
    private final ReentrantLock queueLock = new ReentrantLock();
    private final List<PendingEvent> pending = new ArrayList<>();
    private final AtomicLong pressureDrops = new AtomicLong();
    private final AtomicInteger reservations = new AtomicInteger();
    private final AtomicInteger flushWaiterCount = new AtomicInteger();
    private final AtomicBoolean explicitFlushQueued = new AtomicBoolean();
    private final ConcurrentLinkedQueue<CompletableFuture<Void>> flushWaiters = new ConcurrentLinkedQueue<>();

    private ScheduledFuture<?> flushTask;
    private int pendingBytes;
    private int inFlightCount;
    private int evictableLowPriorityCount;
    private long firstBufferedAtMillis;
    private long nextRetryAtMillis;
    private long nextPressureReportAtMillis;
    private volatile int consecutiveFailures;
    private volatile DebugBundleStatus status = DebugBundleStatus.HEALTHY;
    private volatile Optional<Instant> lastEventAt = Optional.empty();
    private volatile boolean closed;

    EventDeliveryWorker(
            DebugBundleConfig config,
            DebugBundleTransport transport,
            Supplier<Long> clockMillis,
            Runnable beforeFlush,
            LongFunction<Map<String, Object>> pressureAggregate,
            Function<Map<String, Object>, Map<String, Object>> finalizeEvent,
            BiFunction<Map<String, Object>, Throwable, Map<String, Object>> snapshotException
    ) {
        this(config, transport, clockMillis, beforeFlush, pressureAggregate, finalizeEvent, snapshotException,
                new EvidenceDeliveryState(config.evidenceCapabilities()), event -> { }, event -> event);
    }

    EventDeliveryWorker(DebugBundleConfig config, DebugBundleTransport transport, Supplier<Long> clockMillis,
            Runnable beforeFlush, LongFunction<Map<String, Object>> pressureAggregate,
            Function<Map<String, Object>, Map<String, Object>> finalizeEvent,
            BiFunction<Map<String, Object>, Throwable, Map<String, Object>> snapshotException, EvidenceDeliveryState evidence,
            Consumer<Map<String, Object>> releaseEvidence, Function<Map<String, Object>, Map<String, Object>> finalGate) {
        this.finalGate = finalGate;
        this.releaseEvidence = releaseEvidence;
        this.evidence = evidence;
        this.config = config;
        this.transport = transport;
        this.clockMillis = clockMillis;
        this.beforeFlush = beforeFlush;
        this.pressureAggregate = pressureAggregate;
        this.finalizeEvent = finalizeEvent;
        this.snapshotException = snapshotException;
        // Cancelled coalesced wakeups must not accumulate behind a held sender.
        executor.setRemoveOnCancelPolicy(true);
    }

    boolean offer(Map<String, Object> event, boolean incidentPriority) {
        return offerInternal(event, true, incidentPriority || isHighPriority(event));
    }

    boolean offerException(Map<String, Object> shell, Throwable error) {
        boolean accepted = offerInternal(shell, true, true, new WeakReference<>(error));
        if (accepted) scheduleSnapshots();
        return accepted;
    }

    private void scheduleSnapshots() {
        if (closed || !snapshotQueued.compareAndSet(false, true)) return;
        try {
            // Coalesce short capture bursts before scanning their snapshots. This
            // avoids needless admission contention while keeping weak-handle delay
            // independent of the much longer transport batching interval.
            executor.schedule(() -> {
                try {
                    if (!closed) snapshotPending();
                } catch (Throwable ignored) {
                    // A hostile accessor stalls at most this one existing daemon worker.
                } finally {
                    snapshotQueued.set(false);
                    queueLock.lock();
                    try {
                        if (!closed && pending.stream().anyMatch(item -> item.exception() != null)) scheduleSnapshots();
                    } finally {
                        releaseQueueLock();
                    }
                }
            }, 10L, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            snapshotQueued.set(false);
        }
    }

    boolean tryReserve(boolean highPriority) {
        if (closed || !queueLock.tryLock()) {
            pressureDrops.incrementAndGet();
            return false;
        }
        try {
            if (closed || reservations.get() >= MAX_CAPTURE_RESERVATIONS) {
                pressureDrops.incrementAndGet();
                return false;
            }
            boolean full = pending.size() + reservations.get() >= MAX_EVENTS || pendingBytes >= MAX_BYTES;
            if (full && (!highPriority || evictableLowPriorityCount <= reservations.get())) {
                pressureDrops.incrementAndGet();
                return false;
            }
            reservations.incrementAndGet();
            return true;
        } finally {
            releaseQueueLock();
        }
    }

    void releaseReservation() {
        reservations.decrementAndGet();
    }

    private boolean offerInternal(Map<String, Object> event, boolean accountDrop, boolean highPriority) {
        return offerInternal(event, accountDrop, highPriority, null);
    }

    private boolean offerInternal(Map<String, Object> event, boolean accountDrop, boolean highPriority,
            WeakReference<Throwable> exception) {
        int bytes = estimateBytes(event);
        if (closed || bytes > MAX_BYTES || !queueLock.tryLock()) {
            if (accountDrop) pressureDrops.incrementAndGet();
            return false;
        }
        try {
            if (closed) return false;
            while (pending.size() >= MAX_EVENTS || pendingBytes + bytes > MAX_BYTES) {
                if (!evictLowerPriority(highPriority)) {
                    if (accountDrop) pressureDrops.incrementAndGet();
                    return false;
                }
            }
            if (pending.isEmpty()) {
                firstBufferedAtMillis = now();
                scheduleFlush(config.flushInterval().toMillis());
            }
            PendingEvent admitted = new PendingEvent(event, bytes, highPriority, false, exception);
            if (highPriority) {
                int insertion = inFlightCount;
                while (insertion < pending.size() && pending.get(insertion).highPriority()) insertion++;
                pending.add(insertion, admitted);
            } else {
                pending.add(admitted);
                evictableLowPriorityCount++;
            }
            pendingBytes += bytes;
            if (pending.size() - inFlightCount >= config.batchSize()
                    || now() - firstBufferedAtMillis >= config.flushInterval().toMillis()) {
                scheduleFlush(1L);
            }
            return true;
        } finally {
            releaseQueueLock();
        }
    }

    private boolean evictLowerPriority(boolean incomingHighPriority) {
        if (!incomingHighPriority) return false;
        for (int index = inFlightCount; index < pending.size(); index++) {
            if (!pending.get(index).highPriority()) {
                PendingEvent removed = pending.remove(index);
                pendingBytes -= removed.bytes();
                releaseEvidence.accept(removed.event());
                evictableLowPriorityCount--;
                pressureDrops.incrementAndGet();
                return true;
            }
        }
        return false;
    }

    CompletableFuture<Void> flush() {
        if (closed) return CompletableFuture.completedFuture(null);
        while (true) {
            int current = flushWaiterCount.get();
            if (current >= MAX_FLUSH_WAITERS) return CompletableFuture.completedFuture(null);
            if (flushWaiterCount.compareAndSet(current, current + 1)) break;
        }
        CompletableFuture<Void> result = new CompletableFuture<>();
        flushWaiters.add(result);
        if (closed) {
            if (flushWaiters.remove(result)) flushWaiterCount.decrementAndGet();
            result.complete(null);
            return result;
        }
        requestExplicitFlush();
        return result;
    }

    private void requestExplicitFlush() {
        if (closed || !explicitFlushQueued.compareAndSet(false, true)) return;
        try {
            executor.execute(() -> {
                // Requests arriving after this snapshot need another worker pass.
                int waitersAtStart = flushWaiters.size();
                try {
                    flushSafely();
                } finally {
                    completeFlushWaiters(waitersAtStart);
                    explicitFlushQueued.set(false);
                    if (!flushWaiters.isEmpty()) requestExplicitFlush();
                }
            });
        } catch (Throwable ignored) {
            explicitFlushQueued.set(false);
            completeFlushWaiters(Integer.MAX_VALUE);
        }
    }

    private void completeFlushWaiters(int limit) {
        CompletableFuture<Void> waiter;
        for (int index = 0; index < limit && (waiter = flushWaiters.poll()) != null; index++) {
            flushWaiterCount.decrementAndGet();
            waiter.complete(null);
        }
    }

    void close() {
        closed = true;
        clearClosedQueue();
        executor.shutdownNow();
        completeFlushWaiters(Integer.MAX_VALUE);
        if (transport instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Throwable ignored) {
                // Transport cleanup must never throw into host shutdown.
            }
        }
    }

    private void releaseQueueLock() {
        queueLock.unlock();
        // Check after unlocking: close either acquires the free lock itself or
        // leaves cleanup to its current owner, including an admission in progress.
        clearClosedQueue();
    }

    private void clearClosedQueue() {
        if (!closed || !queueLock.tryLock()) return;
        try {
            cancelFlush();
            pending.forEach(event -> releaseEvidence.accept(event.event()));
            pending.clear();
            pendingBytes = 0;
            evictableLowPriorityCount = 0;
            inFlightCount = 0;
        } finally {
            queueLock.unlock();
        }
    }

    DebugBundleStatus status() {
        return consecutiveFailures >= 3 ? DebugBundleStatus.DISCONNECTED : status;
    }

    Optional<Instant> lastEventAt() {
        return lastEventAt;
    }

    int pendingCount() {
        if (closed) return 0;
        if (!queueLock.tryLock()) return MAX_EVENTS;
        try {
            return pending.size();
        } finally {
            releaseQueueLock();
        }
    }

    int pendingBytes() {
        if (closed) return 0;
        if (!queueLock.tryLock()) return MAX_BYTES;
        try {
            return pendingBytes;
        } finally {
            releaseQueueLock();
        }
    }

    int pendingHighPriorityCount() {
        if (closed) return 0;
        if (!queueLock.tryLock()) return 0;
        try {
            return (int) pending.stream().filter(PendingEvent::highPriority).count();
        } finally {
            releaseQueueLock();
        }
    }

    private void flushSafely() {
        try {
            if (!closed) flushInternal();
        } catch (Throwable ignored) {
            // A worker failure must never escape to application threads.
        } finally {
            reportPressureOnce();
        }
    }

    private void flushInternal() {
        snapshotPending();
        beforeFlush.run();
        List<PendingEvent> batch;
        queueLock.lock();
        try {
            if (closed || pending.isEmpty() || (nextRetryAtMillis > 0 && now() < nextRetryAtMillis)) return;
            batch = new ArrayList<>(pending.subList(0, Math.min(config.batchSize(), pending.size())));
            inFlightCount = batch.size();
            for (PendingEvent event : batch) {
                if (!event.highPriority()) evictableLowPriorityCount--;
            }
        } finally {
            releaseQueueLock();
        }

        finalizeBatch(batch, false);
        queueLock.lock();
        try {
            if (closed || inFlightCount == 0) {
                scheduleNextIfBuffered();
                return;
            }
            batch = List.copyOf(pending.subList(0, inFlightCount));
        } finally {
            releaseQueueLock();
        }

        if (transport instanceof HttpTransport) {
            int count = IngestionWire.prefix(batch.stream().map(PendingEvent::event).toList());
            queueLock.lock();
            try {
                if (closed) return;
                for (int index = count; index < batch.size(); index++) {
                    if (!batch.get(index).highPriority()) evictableLowPriorityCount++;
                }
                inFlightCount = count;
                batch = batch.subList(0, count);
                if (count == 0) { scheduleNextIfBuffered(); return; }
            } finally { releaseQueueLock(); }
        }

        TransportResponse response;
        try {
            response = transport.send(new EventBatchRequest(batch.stream().map(PendingEvent::event).toList()));
        } catch (Throwable ignored) {
            response = new TransportResponse(500, null);
        }

        queueLock.lock();
        try {
            if (closed) return;
            inFlightCount = 0;
            for (PendingEvent event : batch) {
                if (!event.highPriority()) evictableLowPriorityCount++;
            }
            if (response.isSuccess()) {
                applyAcknowledgement(response, batch);
            } else if (response.isRateLimited()) {
                markRetry(boundedRetryAfterMillis(response.retryAfterMillis()));
            } else if (!response.isRetryableFailure()) {
                removeSent(batch.size());
                nextRetryAtMillis = 0L;
                consecutiveFailures = 0;
                status = DebugBundleStatus.HEALTHY;
                scheduleNextIfBuffered();
            } else {
                markRetry(boundedRetryAfterMillis(response.retryAfterMillis()));
            }
        } finally {
            releaseQueueLock();
        }
    }

    private void snapshotPending() {
        List<PendingEvent> batch;
        queueLock.lock();
        try {
            if (closed || pending.stream().noneMatch(item -> item.exception() != null)) return;
            batch = new ArrayList<>(pending);
            inFlightCount = batch.size();
            evictableLowPriorityCount = 0;
        } finally {
            releaseQueueLock();
        }
        finalizeBatch(batch, true);
        queueLock.lock();
        try {
            inFlightCount = 0;
            evictableLowPriorityCount = (int) pending.stream().filter(item -> !item.highPriority()).count();
        } finally {
            releaseQueueLock();
        }
    }

    private Map<String, Object> snapshot(PendingEvent candidate) {
        // The handle never extends input lifetime. Only this worker temporarily
        // owns a raw graph while reading it; clear the handle before hook work.
        try {
            return snapshotException.apply(candidate.event(), candidate.exception().get());
        } catch (Throwable ignored) {
            return candidate.event();
        } finally {
            candidate.exception().clear();
        }
    }

    private void finalizeBatch(List<PendingEvent> batch, boolean snapshotsOnly) {
        for (int index = 0; index < batch.size(); index++) {
            // Release old batch slots incrementally; a later blocked accessor/hook
            // must not retain prior originals in addition to charged replacements.
            PendingEvent candidate = batch.set(index, null);
            if (closed) return;
            if (snapshotsOnly && candidate.exception() == null) continue;
            Map<String, Object> output = candidate.exception() == null ? candidate.event() : snapshot(candidate);
            if (!snapshotsOnly && !candidate.finalized() && output != null) {
                try {
                    output = finalizeEvent.apply(output);
                } catch (Throwable ignored) {
                    // Keep the already protected snapshot on hook failure.
                }
            }
            if (!snapshotsOnly && output != null) {
                output = finalGate.apply(evidence.filter(output, config.captureExceptionEvidence()));
                if (transport instanceof HttpTransport) output = IngestionWire.fit(output);
            }
            int bytes = output == null ? 0 : estimateBytes(output);
            queueLock.lock();
            try {
                if (closed) return;
                int position = -1;
                for (int item = 0; item < inFlightCount; item++) {
                    if (pending.get(item) == candidate) { position = item; break; }
                }
                if (position < 0) continue;
                // Reserved sender/snapshot events are never eviction candidates.
                while (output != null && bytes <= MAX_BYTES && pendingBytes - candidate.bytes() + bytes > MAX_BYTES) {
                    if (!evictLowerPriority(candidate.highPriority())) break;
                }
                pendingBytes -= candidate.bytes();
                if (output == null || bytes > MAX_BYTES || pendingBytes + bytes > MAX_BYTES) {
                    releaseEvidence.accept(output == null ? candidate.event() : output);
                    pending.remove(position);
                    inFlightCount--;
                    if (output != null) pressureDrops.incrementAndGet();
                } else {
                    pending.set(position, new PendingEvent(output, bytes,
                            candidate.highPriority() || isHighPriority(output), !snapshotsOnly, null));
                    pendingBytes += bytes;
                }
            } finally {
                releaseQueueLock();
            }
        }
    }

    private void applyAcknowledgement(TransportResponse response, List<PendingEvent> batch) {
        IngestionAcknowledgementDecision acknowledgement = IngestionAcknowledgementDecision.decide(
                response.body(), batch.size(), transport instanceof HttpTransport
        );
        boolean lost = evidence.observeBody(response.body(), transport instanceof HttpTransport,
                acknowledgement.kind() == IngestionAcknowledgementDecision.Kind.ACKNOWLEDGED);
        if (acknowledgement.kind() == IngestionAcknowledgementDecision.Kind.PROTOCOL_FAILURE) {
            markRetry(boundedRetryAfterMillis(response.retryAfterMillis()));
            return;
        }
        if (acknowledgement.kind() == IngestionAcknowledgementDecision.Kind.LEGACY) {
            removeSent(batch.size());
            nextRetryAtMillis = 0L;
            consecutiveFailures = 0;
            status = DebugBundleStatus.HEALTHY;
            lastEventAt = Optional.of(Instant.ofEpochMilli(now()));
            scheduleNextIfBuffered();
            return;
        }

        List<PendingEvent> retryable = new ArrayList<>(acknowledgement.retryableIndices().stream()
                .filter(index -> index >= 0 && index < batch.size())
                .map(batch::get)
                .toList());
        if (lost) for (var rejection : acknowledgement.terminalErrors()) {
            if (!"invalid_event".equals(rejection.reason())) continue;
            var original = batch.get(rejection.index());
            if (!List.of("backend_exception", "frontend_exception").contains(original.event().get("event_type"))) continue;
            var reduced = evidence.filter(original.event(), config.captureExceptionEvidence());
            if (reduced != null && !reduced.equals(original.event())) {
                retryable.add(new PendingEvent(reduced, estimateBytes(reduced), original.highPriority(), true, null));
            }
        }
        removeSent(batch.size(), retryable);
        pending.addAll(0, retryable);
        for (PendingEvent event : retryable) {
            pendingBytes += event.bytes();
            if (!event.highPriority()) evictableLowPriorityCount++;
        }
        if (acknowledgement.accepted() > 0) {
            lastEventAt = Optional.of(Instant.ofEpochMilli(now()));
        }
        if (!retryable.isEmpty()) {
            markRetry(boundedRetryAfterMillis(response.retryAfterMillis()));
            return;
        }
        nextRetryAtMillis = 0L;
        consecutiveFailures = acknowledgement.accepted() > 0 ? 0 : 3;
        status = acknowledgement.accepted() > 0 ? DebugBundleStatus.HEALTHY : DebugBundleStatus.DISCONNECTED;
        scheduleNextIfBuffered();
    }

    private void removeSent(int count) { removeSent(count, List.of()); }

    private void removeSent(int count, List<PendingEvent> retained) {
        for (int index = 0; index < count; index++) {
            PendingEvent event = pending.get(index);
            pendingBytes -= event.bytes();
            if (!retained.contains(event)) releaseEvidence.accept(event.event());
            if (index >= inFlightCount && !event.highPriority()) evictableLowPriorityCount--;
        }
        pending.subList(0, count).clear();
    }

    private void markRetry(long delayMillis) {
        consecutiveFailures++;
        status = DebugBundleStatus.DEGRADED;
        nextRetryAtMillis = now() + delayMillis;
        scheduleFlush(delayMillis);
    }

    private void scheduleNextIfBuffered() {
        if (pending.isEmpty()) {
            firstBufferedAtMillis = 0L;
            cancelFlush();
        } else {
            firstBufferedAtMillis = now();
            scheduleFlush(pending.size() >= config.batchSize()
                    || transport instanceof HttpTransport && pending.get(0).finalized() ? 1L : config.flushInterval().toMillis());
        }
    }

    private void scheduleFlush(long delayMillis) {
        if (closed) return;
        cancelFlush();
        flushTask = executor.schedule(this::flushSafely, Math.max(1L, delayMillis), TimeUnit.MILLISECONDS);
    }

    private void cancelFlush() {
        if (flushTask != null) {
            flushTask.cancel(false);
            flushTask = null;
        }
    }

    private void reportPressureOnce() {
        if (now() < nextPressureReportAtMillis) return;
        long count = pressureDrops.getAndSet(0L);
        if (count == 0 || closed) return;
        try {
            Map<String, Object> summary = pressureAggregate.apply(count);
            if (summary == null || !offerInternal(summary, false, isHighPriority(summary))) {
                pressureDrops.addAndGet(count);
            } else {
                nextPressureReportAtMillis = now() + 60_000L;
            }
        } catch (Throwable ignored) {
            pressureDrops.addAndGet(count);
        }
    }

    private boolean isHighPriority(Map<String, Object> event) {
        if ("backend_exception".equals(event.get("event_type"))) return true;
        if (!(event.get("payload") instanceof Map<?, ?> payload)) return false;
        Object level = payload.get("level");
        return "error".equals(level) || "critical".equals(level);
    }

    private int estimateBytes(Object event) {
        int bytes = 0;
        int visited = 0;
        ArrayDeque<Object> nodes = new ArrayDeque<>();
        nodes.add(event);
        while (!nodes.isEmpty() && bytes <= MAX_BYTES && visited++ < 8_192) {
            Object value = nodes.removeLast();
            if (value instanceof String text) {
                bytes += (int) Math.min(MAX_BYTES + 1L, (long) text.length() * 2L + 16L);
            } else if (value instanceof Map<?, ?> map) {
                bytes += 64;
                map.forEach((key, item) -> {
                    if (key != null) nodes.add(key);
                    if (item != null) nodes.add(item);
                });
            } else if (value instanceof List<?> list) {
                bytes += 32;
                for (Object item : list) if (item != null) nodes.add(item);
            } else {
                bytes += 32;
            }
        }
        return visited >= 8_192 ? MAX_BYTES + 1 : bytes;
    }

    private long boundedRetryAfterMillis(Long retryAfterMillis) {
        return retryAfterMillis == null || retryAfterMillis <= 0L
                ? 1_000L : Math.min(retryAfterMillis, 300_000L);
    }

    private long now() {
        return clockMillis.get();
    }

    private record PendingEvent(Map<String, Object> event, int bytes, boolean highPriority, boolean finalized,
            WeakReference<Throwable> exception) {}
}
