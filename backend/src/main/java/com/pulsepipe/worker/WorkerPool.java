package com.pulsepipe.worker;

import com.pulsepipe.config.PulsePipeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Starts {@code pulsepipe.worker.count} worker threads. Each loop: claim a small batch with
 * SKIP LOCKED, process each event, sleep (or wait for an ingestion signal) when idle.
 * On shutdown, events claimed but not yet started are released immediately; an event in flight
 * finishes or is recovered by lease expiry.
 */
@Component
public class WorkerPool implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(WorkerPool.class);

    private final PulsePipeProperties.Worker cfg;
    private final PulsePipeProperties.Circuit circuitCfg;
    private final EventProcessor processor;
    private final com.pulsepipe.repository.EventStateRepository state;
    private final WorkerRegistry registry;
    private final WorkSignal signal;
    private final String instanceId = UUID.randomUUID().toString().substring(0, 8);
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running;
    private volatile Instant startedAt;

    public WorkerPool(PulsePipeProperties props, EventProcessor processor,
                      com.pulsepipe.repository.EventStateRepository state, WorkerRegistry registry, WorkSignal signal) {
        this.cfg = props.worker();
        this.circuitCfg = props.circuit();
        this.processor = processor;
        this.state = state;
        this.registry = registry;
        this.signal = signal;
    }

    @Override
    public synchronized void start() {
        if (!cfg.enabled() || running) {
            log.info("Event workers {}", cfg.enabled() ? "already running" : "disabled by configuration");
            return;
        }
        startedAt = Instant.now();
        running = true;
        for (int i = 1; i <= cfg.count(); i++) {
            String workerId = "worker-" + instanceId + "-" + i;
            Thread t = new Thread(() -> loop(workerId), "pulsepipe-" + workerId);
            t.setDaemon(false);
            threads.add(t);
            t.start();
        }
        log.info("Started {} event workers (instance {})", cfg.count(), instanceId);
    }

    private void loop(String workerId) {
        WorkerRegistry.WorkerStats stats = registry.register(workerId);
        while (running) {
            try {
                stats.heartbeat("POLLING", null);
                List<ClaimedEvent> batch = state.claim(workerId, cfg.batchSize(), cfg.leaseSeconds(), circuitCfg.halfOpenMaxCalls());
                if (batch.isEmpty()) {
                    stats.heartbeat("IDLE", null);
                    signal.awaitWork(cfg.pollIntervalMs());
                    continue;
                }
                for (int i = 0; i < batch.size(); i++) {
                    ClaimedEvent event = batch.get(i);
                    if (!running) {
                        batch.subList(i, batch.size()).forEach(e -> state.release(e.id(), workerId, 0));
                        break;
                    }
                    stats.heartbeat("PROCESSING", event.eventId().toString());
                    EventProcessor.Result r = processor.process(event, workerId);
                    if (r == EventProcessor.Result.PROCESSED) {
                        stats.processed();
                    } else if (r == EventProcessor.Result.FAILED) {
                        stats.failed();
                    }
                    if (running && i + 1 < batch.size()) {
                        // Extend leases only for remaining items still owned and non-expired by this worker.
                        List<Long> remainingIds = batch.subList(i + 1, batch.size()).stream().map(ClaimedEvent::id).toList();
                        state.renewBatchLeases(remainingIds, workerId, cfg.leaseSeconds());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.error("Worker {} loop error; backing off", workerId, e);
                sleepQuietly(1000);
            }
        }
        registry.unregister(workerId);
    }

    @Override
    public synchronized void stop() {
        running = false;
        startedAt = null;
        signal.notifyWork();
        for (Thread t : threads) {
            try {
                t.join(cfg.deliveryTimeoutMs() + 5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        threads.clear();
        log.info("Event workers stopped");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Start after the web server and other beans; stop before the datasource closes. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    public String instanceId() {
        return instanceId;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
