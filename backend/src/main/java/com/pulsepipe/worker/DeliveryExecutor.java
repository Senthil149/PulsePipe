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
    private final ExecutorService executor;
    private final long timeoutMs;

    public DeliveryExecutor(PulsePipeProperties props) {
        this.timeoutMs = props.worker().deliveryTimeoutMs();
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
        Future<DeliveryResult> future = executor.submit(() -> handler.handle(ctx));
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new DeliveryTimeoutException("No response from " + ctx.destination() + " within " + timeoutMs + "ms");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
