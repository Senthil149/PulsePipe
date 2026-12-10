package com.pulsepipe.unit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsepipe.circuitbreaker.CircuitBreakerService;
import com.pulsepipe.circuitbreaker.CircuitPermit;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.entity.AttemptType;
import com.pulsepipe.entity.FailureCode;
import com.pulsepipe.integration.DeliveryResult;
import com.pulsepipe.integration.DestinationConnectionException;
import com.pulsepipe.integration.EventHandler;
import com.pulsepipe.integration.HandlerRegistry;
import com.pulsepipe.recovery.Classification;
import com.pulsepipe.recovery.FailureClassifier;
import com.pulsepipe.repository.EventStateRepository;
import com.pulsepipe.worker.ClaimedEvent;
import com.pulsepipe.worker.DeliveryExecutor;
import com.pulsepipe.worker.EventProcessor;
import com.pulsepipe.worker.ProcessingOutcomeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EventProcessorTest {
    private EventStateRepository state;
    private CircuitBreakerService circuit;
    private HandlerRegistry handlers;
    private DeliveryExecutor executor;
    private FailureClassifier classifier;
    private ProcessingOutcomeService outcomes;
    private EventProcessor processor;
    private ClaimedEvent event;

    @BeforeEach
    void setUp() throws Exception {
        state = mock(EventStateRepository.class);
        circuit = mock(CircuitBreakerService.class);
        handlers = mock(HandlerRegistry.class);
        executor = mock(DeliveryExecutor.class);
        classifier = new FailureClassifier();
        outcomes = mock(ProcessingOutcomeService.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        PulsePipeProperties props = new PulsePipeProperties(null,
                new PulsePipeProperties.Worker(true, 4, 10, 50, 30, 1500, 5000),
                null, null, null, null, null, null, null);
        processor = new EventProcessor(state, circuit, handlers, executor, classifier, outcomes, publisher, props);
        event = new ClaimedEvent(1L, UUID.randomUUID(), "default", "ORDER_CREATED", "orders-service",
                new ObjectMapper().readTree("{}"), 0, 5, 1, AttemptType.INITIAL, 0);
        when(state.renewLease(1L, "w-1", 30L)).thenReturn(true);
        when(handlers.get("ORDER_CREATED")).thenReturn(mock(EventHandler.class));
    }

    @Test
    void lostLeaseOnSuccessDoesNotUpdateCircuitAndReleasesProbe() throws Exception {
        when(circuit.acquire("orders-service")).thenReturn(CircuitPermit.halfOpenProbe());
        when(executor.execute(any(), any())).thenReturn(new DeliveryResult(202, "ok", false));
        when(outcomes.recordSuccess(eq(event), eq("w-1"), any(), any(), eq("ok"))).thenReturn(false);

        EventProcessor.Result result = processor.process(event, "w-1");

        assertThat(result).isEqualTo(EventProcessor.Result.SKIPPED);
        verify(circuit, never()).onSuccess(anyString(), anyBoolean());
        verify(circuit).releaseProbe("orders-service");
    }

    @Test
    void lostLeaseOnFailureDoesNotUpdateCircuitAndReleasesProbe() throws Exception {
        when(circuit.acquire("orders-service")).thenReturn(CircuitPermit.halfOpenProbe());
        when(executor.execute(any(), any())).thenThrow(new DestinationConnectionException("reset"));
        when(outcomes.recordFailure(eq(event), eq("w-1"), any(), any(), any(Classification.class))).thenReturn(null);

        EventProcessor.Result result = processor.process(event, "w-1");

        assertThat(result).isEqualTo(EventProcessor.Result.SKIPPED);
        verify(circuit, never()).onFailure(anyString(), anyBoolean(), anyBoolean(), anyString());
        verify(circuit).releaseProbe("orders-service");
    }

    @Test
    void rejectedPermitDefersEventWithoutRunningHandler() throws Exception {
        when(circuit.acquire("orders-service")).thenReturn(CircuitPermit.rejected("circuit open"));

        EventProcessor.Result result = processor.process(event, "w-1");

        assertThat(result).isEqualTo(EventProcessor.Result.DEFERRED);
        verify(state).release(1L, "w-1", 1000L);
        verifyNoInteractions(executor);
    }
}
