package com.pulsepipe.worker;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-JVM worker heartbeats and counters, exposed on the dashboard as worker health.
 *
 * <p><b>Multi-instance limitation:</b> This registry is local to each JVM process; in multi-instance
 * deployments behind a load balancer, worker snapshots reflect only the instance serving the request.
 * Job claiming and lease ownership are coordinated in PostgreSQL.
 */
@Component
public class WorkerRegistry {
    private final Map<String, WorkerStats> workers = new ConcurrentHashMap<>();

    public WorkerStats register(String workerId) {
        WorkerStats stats = workers.computeIfAbsent(workerId, WorkerStats::new);
        if ("STOPPED".equals(stats.state)) {
            stats.state = "STARTING";
            stats.lastHeartbeat = Instant.now();
        }
        return stats;
    }

    public void unregister(String workerId) {
        WorkerStats s = workers.get(workerId);
        if (s != null) {
            s.state = "STOPPED";
        }
    }

    public List<WorkerSnapshot> snapshot() {
        Instant now = Instant.now();
        return workers.values().stream().sorted(Comparator.comparing(w -> w.id)).map(w -> new WorkerSnapshot(w.id, w.state,
                w.lastHeartbeat, w.processed.get(), w.failed.get(), w.currentEventId,
                !"STOPPED".equals(w.state) && w.lastHeartbeat != null && now.minusSeconds(15).isBefore(w.lastHeartbeat))).toList();
    }

    public static final class WorkerStats {
        final String id;
        volatile String state = "STARTING";
        volatile Instant lastHeartbeat;
        volatile String currentEventId;
        final AtomicLong processed = new AtomicLong();
        final AtomicLong failed = new AtomicLong();

        WorkerStats(String id) {
            this.id = id;
        }

        public void heartbeat(String state, String currentEventId) {
            this.state = state;
            this.currentEventId = currentEventId;
            this.lastHeartbeat = Instant.now();
        }

        public void processed() { processed.incrementAndGet(); }
        public void failed() { failed.incrementAndGet(); }
    }

    public record WorkerSnapshot(String id, String state, Instant lastHeartbeat, long processed, long failed,
                                 String currentEventId, boolean healthy) {
    }
}
