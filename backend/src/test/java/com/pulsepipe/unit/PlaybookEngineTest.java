package com.pulsepipe.unit;

import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.entity.EventStatus;
import com.pulsepipe.entity.FailureCode;
import com.pulsepipe.entity.RecoveryPlaybook;
import com.pulsepipe.recovery.*;
import com.pulsepipe.repository.RecoveryActionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlaybookEngineTest {
    private PlaybookRegistry registry;
    private RecoveryActionRepository actions;
    private PlaybookEngine engine;

    record View(int retryCount, int maxRetries, String destination) implements ClaimedEventView {
    }

    @BeforeEach
    void setUp() {
        registry = mock(PlaybookRegistry.class);
        actions = mock(RecoveryActionRepository.class);
        when(registry.isEnabled(anyString())).thenReturn(true);
        PulsePipeProperties props = new PulsePipeProperties(null, null,
                new PulsePipeProperties.Retry(100, 1000, 2.0, false, 2), null, null, null, null, null, null);
        engine = new PlaybookEngine(registry, new RetryPolicy(100, 1000, 2.0, false, () -> 0), props, actions);
    }

    @Test
    void transientWithinBudgetIsRetriedWithBackoff() {
        FailureDecision d = engine.decide(new View(2, 5, "x"), Classification.of(FailureCode.SERVICE_UNAVAILABLE, "r", "503"));
        assertThat(d.newStatus()).isEqualTo(EventStatus.RETRY_SCHEDULED);
        assertThat(d.newRetryCount()).isEqualTo(3);
        assertThat(d.retryDelayMs()).isEqualTo(400);
        assertThat(d.playbookCode()).isEqualTo(PlaybookRegistry.NETWORK_TIMEOUT);
        assertThat(d.openIncident()).isFalse();
    }

    @Test
    void transientOutOfBudgetGoesToDlqWithIncident() {
        FailureDecision d = engine.decide(new View(5, 5, "x"), Classification.of(FailureCode.NETWORK_TIMEOUT, "r", "t"));
        assertThat(d.newStatus()).isEqualTo(EventStatus.DEAD_LETTER);
        assertThat(d.playbookCode()).isEqualTo(PlaybookRegistry.REPEATED_FAILURE);
        assertThat(d.openIncident()).isTrue();
    }

    @Test
    void zeroMaxRetriesDeadLettersImmediatelyOnTransientFailure() {
        FailureDecision d = engine.decide(new View(0, 0, "x"), Classification.of(FailureCode.CONNECTION_ERROR, "r", "conn"));
        assertThat(d.newStatus()).isEqualTo(EventStatus.DEAD_LETTER);
        assertThat(d.newRetryCount()).isZero();
        assertThat(d.openIncident()).isTrue();
    }

    @Test
    void finalRetryAllowedWhenOneBelowMaxRetries() {
        FailureDecision d = engine.decide(new View(4, 5, "x"), Classification.of(FailureCode.SERVICE_UNAVAILABLE, "r", "503"));
        assertThat(d.newStatus()).isEqualTo(EventStatus.RETRY_SCHEDULED);
        assertThat(d.newRetryCount()).isEqualTo(5);
    }

    @Test
    void permanentIsQuarantinedImmediately() {
        FailureDecision d = engine.decide(new View(0, 5, "x"), Classification.of(FailureCode.INVALID_PAYLOAD, "r", "bad"));
        assertThat(d.newStatus()).isEqualTo(EventStatus.QUARANTINED);
        assertThat(d.newRetryCount()).isZero();
        assertThat(d.retryDelayMs()).isZero();
    }

    @Test
    void permanentWithQuarantineDisabledIsDeadLettered() {
        when(registry.isEnabled(PlaybookRegistry.INVALID_PAYLOAD)).thenReturn(false);
        assertThat(engine.decide(new View(0, 5, "x"), Classification.of(FailureCode.INVALID_PAYLOAD, "r", "bad")).newStatus())
                .isEqualTo(EventStatus.DEAD_LETTER);
    }

    @Test
    void unknownErrorsGetBoundedBudgetThenFailed() {
        Classification c = Classification.of(FailureCode.UNKNOWN_ERROR, "r", "?");
        assertThat(engine.decide(new View(1, 5, "x"), c).newStatus()).isEqualTo(EventStatus.RETRY_SCHEDULED);
        assertThat(engine.decide(new View(2, 5, "x"), c).newStatus()).isEqualTo(EventStatus.FAILED);
    }

    @Test
    void disabledUnknownPlaybookExplainsDisabledReason() {
        when(registry.isEnabled(PlaybookRegistry.UNKNOWN_FAILURE)).thenReturn(false);
        FailureDecision d = engine.decide(new View(0, 5, "x"), Classification.of(FailureCode.UNKNOWN_ERROR, "r", "?"));
        assertThat(d.newStatus()).isEqualTo(EventStatus.FAILED);
        assertThat(d.explanation()).contains("disabled");
    }

    @Test
    void disabledRetryPlaybookMeansNoRetry() {
        when(registry.isEnabled(PlaybookRegistry.NETWORK_TIMEOUT)).thenReturn(false);
        FailureDecision d = engine.decide(new View(0, 5, "x"), Classification.of(FailureCode.SERVER_ERROR, "r", "500"));
        assertThat(d.newStatus()).isEqualTo(EventStatus.DEAD_LETTER);
        assertThat(d.explanation()).contains("disabled");
    }

    @Test
    void guardrailBlocksWhenMaxExecutionsReached() {
        RecoveryPlaybook pb = Mockito.mock(RecoveryPlaybook.class);
        when(pb.isEnabled()).thenReturn(true);
        when(pb.getMaxExecutions()).thenReturn(3);
        when(pb.getExecutionWindowSeconds()).thenReturn(3600);
        when(registry.get("DESTINATION_RECOVERED")).thenReturn(Optional.of(pb));
        when(actions.countExecutions(eq("DESTINATION_RECOVERED"), eq("d"), any(), any())).thenReturn(3L);
        assertThat(engine.guardrailViolation("DESTINATION_RECOVERED", "d")).hasValueSatisfying(v -> assertThat(v).contains("max executions"));
        when(actions.countExecutions(eq("DESTINATION_RECOVERED"), eq("d"), any(), any())).thenReturn(1L);
        assertThat(engine.guardrailViolation("DESTINATION_RECOVERED", "d")).isEmpty();
    }
}
