package com.pulsepipe.analytics;

import com.pulsepipe.config.PulsePipeProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Server-Sent Events fan-out. Signals are queued only AFTER the originating transaction commits
 * (so the dashboard never shows something that was rolled back) and delivered by one dispatcher
 * thread, so slow browsers cannot stall workers. Under extreme load the bounded queue drops
 * signals (counted and reported) rather than applying back-pressure to event processing.
 *
 * <p><b>Multi-instance limitation:</b> Signal fan-out is local to each JVM; browser SSE clients
 * connected to one instance receive real-time events committed on that instance while database-backed
 * {@code /analytics/overview} metrics synchronize across instances on the periodic tick.
 */
@Component
public class LiveEventBroadcaster {
    private static final Logger log = LoggerFactory.getLogger(LiveEventBroadcaster.class);

    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final BlockingQueue<Object[]> queue;
    private final AnalyticsService analytics;
    private final AtomicLong dropped = new AtomicLong();
    private final ExecutorService dispatcher = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pulsepipe-sse-dispatch");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    public LiveEventBroadcaster(PulsePipeProperties props, AnalyticsService analytics) {
        this.queue = new ArrayBlockingQueue<>(props.stream().queueCapacity());
        this.analytics = analytics;
        dispatcher.submit(this::dispatchLoop);
    }

    public SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(30 * 60 * 1000L);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> emitters.remove(emitter));
        emitter.onError(e -> emitters.remove(emitter));
        emitters.add(emitter);
        try {
            emitter.send(SseEmitter.event().name("hello").data(Map.of("subscribers", emitters.size()), MediaType.APPLICATION_JSON));
        } catch (IOException e) {
            emitters.remove(emitter);
        }
        return emitter;
    }

    public int subscribers() {
        return emitters.size();
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onSignal(PipelineSignal signal) {
        if (emitters.isEmpty()) {
            return;
        }
        if (!queue.offer(new Object[]{"pipeline", signal})) {
            dropped.incrementAndGet();
        }
    }

    @Scheduled(fixedDelayString = "${pulsepipe.stream.metrics-interval-ms:2000}")
    public void publishMetrics() {
        if (emitters.isEmpty()) {
            return;
        }
        try {
            queue.offer(new Object[]{"metrics", analytics.overview()});
            long d = dropped.getAndSet(0);
            if (d > 0) {
                queue.offer(new Object[]{"dropped", Map.of("count", d)});
            }
        } catch (RuntimeException e) {
            log.warn("Could not compute live metrics: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 15_000)
    public void heartbeat() {
        if (!emitters.isEmpty()) {
            queue.offer(new Object[]{"heartbeat", Map.of("ts", System.currentTimeMillis())});
        }
    }

    private void dispatchLoop() {
        while (running) {
            try {
                Object[] item = queue.poll(1, TimeUnit.SECONDS);
                if (item == null) {
                    continue;
                }
                List<SseEmitter> dead = new ArrayList<>();
                for (SseEmitter emitter : emitters) {
                    try {
                        emitter.send(SseEmitter.event().name((String) item[0]).data(item[1], MediaType.APPLICATION_JSON));
                    } catch (IOException | IllegalStateException e) {
                        dead.add(emitter);
                    }
                }
                emitters.removeAll(dead);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                log.debug("SSE dispatch error: {}", e.getMessage());
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        emitters.forEach(SseEmitter::complete);
        dispatcher.shutdownNow();
    }
}
