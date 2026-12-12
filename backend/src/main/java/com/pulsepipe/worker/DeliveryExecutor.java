package com.pulsepipe.worker;

import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.integration.DeliveryResult;
import com.pulsepipe.integration.DeliveryTimeoutException;
import com.pulsepipe.integration.EventContext;
import com.pulsepipe.integration.EventHandler;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs a handler with a hard timeout. The worker thread waits on a Future so a hung destination
 * cannot pin a worker forever; on timeout the handler thread is interrupted.
 */
@Component
public class DeliveryExecutor {
    private static final long MAX_DELIVERY_TIMEOUT_MS = 15_000L;

    private final ExecutorService executor;
    private final long defaultTimeoutMs;
    private final long leaseMs;

    public DeliveryExecutor(PulsePipeProperties props) {
        this.defaultTimeoutMs = props.worker().deliveryTimeoutMs();
        this.leaseMs = props.worker().leaseSeconds() * 1000L;
        int threads = Math.max(2, props.worker().count() * 2);
        AtomicInteger n = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(threads * 4),
                r -> {
                    Thread t = new Thread(r, "pulsepipe-delivery-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.CallerRunsPolicy());
    }

    public DeliveryResult execute(EventHandler handler, EventContext ctx) throws Exception {
        return execute(handler, ctx, defaultTimeoutMs);
    }

    public DeliveryResult execute(EventHandler handler, EventContext ctx, long requestedTimeoutMs) throws Exception {
        long effectiveTimeoutMs = clampToSafeTimeout(requestedTimeoutMs);
        Future<DeliveryResult> future = executor.submit(() -> handler.handle(ctx));
        try {
            return future.get(effectiveTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new DeliveryTimeoutException("No response from " + ctx.destination() + " within " + effectiveTimeoutMs + "ms");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }

    public long clampToSafeTimeout(long requestedTimeoutMs) {
        long overheadReserveMs = Math.min(2000L, Math.max(250L, leaseMs / 4));
        long maxSafeForLease = Math.max(250L, leaseMs - overheadReserveMs);
        long requested = requestedTimeoutMs > 0 ? requestedTimeoutMs : defaultTimeoutMs;
        return Math.max(100L, Math.min(requested, Math.min(MAX_DELIVERY_TIMEOUT_MS, maxSafeForLease)));
    }

    public int getActiveCount() {
        return executor instanceof ThreadPoolExecutor tpe ? tpe.getActiveCount() : 0;
    }

    public int getQueueSize() {
        return executor instanceof ThreadPoolExecutor tpe ? tpe.getQueue().size() : 0;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
