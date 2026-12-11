package com.pulsepipe.unit;

import com.pulsepipe.entity.FailureCategory;
import com.pulsepipe.entity.FailureCode;
import com.pulsepipe.integration.*;
import com.pulsepipe.recovery.Classification;
import com.pulsepipe.recovery.FailureClassifier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class FailureClassifierTest {
    private final FailureClassifier classifier = new FailureClassifier();

    static Stream<Arguments> cases() {
        return Stream.of(
                Arguments.of(new DeliveryTimeoutException("slow"), FailureCode.NETWORK_TIMEOUT),
                Arguments.of(new DestinationConnectionException("reset"), FailureCode.CONNECTION_ERROR),
                Arguments.of(new ConnectException("refused"), FailureCode.CONNECTION_ERROR),
                Arguments.of(new DeliveryException("d", 500, "boom"), FailureCode.SERVER_ERROR),
                Arguments.of(new DeliveryException("d", 503, "down"), FailureCode.SERVICE_UNAVAILABLE),
                Arguments.of(new DeliveryException("d", 502, "gw"), FailureCode.SERVICE_UNAVAILABLE),
                Arguments.of(new DeliveryException("d", 504, "gw-timeout"), FailureCode.SERVICE_UNAVAILABLE),
                Arguments.of(new TimeoutException("timed out"), FailureCode.NETWORK_TIMEOUT),
                Arguments.of(new IOException("broken pipe"), FailureCode.CONNECTION_ERROR),
                Arguments.of(new DeliveryException("d", 429, "slow down"), FailureCode.RATE_LIMITED),
                Arguments.of(new DeliveryException("d", 408, "timeout"), FailureCode.NETWORK_TIMEOUT),
                Arguments.of(new DeliveryException("d", 422, "bad"), FailureCode.REJECTED_BY_DESTINATION),
                Arguments.of(new DeliveryException("d", 400, "bad"), FailureCode.REJECTED_BY_DESTINATION),
                Arguments.of(new DeliveryException("d", 404, "missing"), FailureCode.REJECTED_BY_DESTINATION),
                Arguments.of(new DeliveryException("d", 401, "unauth"), FailureCode.REJECTED_BY_DESTINATION),
                Arguments.of(new DeliveryException("d", 302, "redirect"), FailureCode.REJECTED_BY_DESTINATION),
                Arguments.of(new PayloadValidationException("amount"), FailureCode.INVALID_PAYLOAD),
                Arguments.of(new UnsupportedEventTypeException("X"), FailureCode.UNSUPPORTED_EVENT_TYPE),
                Arguments.of(new IllegalStateException("weird"), FailureCode.UNKNOWN_ERROR),
                Arguments.of(new NullPointerException(), FailureCode.UNKNOWN_ERROR));
    }

    @ParameterizedTest
    @MethodSource("cases")
    void classifiesDeterministically(Throwable error, FailureCode expected) {
        Classification c = classifier.classify(error);
        assertThat(c.code()).isEqualTo(expected);
        assertThat(c.category()).isEqualTo(expected.category());
        assertThat(c.reason()).isNotBlank();
        assertThat(c.errorMessage()).isNotBlank();
    }

    @Test
    void unwrapsExecutionAndCompletionExceptions() {
        Classification c = classifier.classify(new ExecutionException(new DeliveryException("d", 503, "down")));
        assertThat(c.category()).isEqualTo(FailureCategory.TRANSIENT);

        Classification c2 = classifier.classify(new CompletionException(new PayloadValidationException("invalid")));
        assertThat(c2.category()).isEqualTo(FailureCategory.PERMANENT);
        assertThat(c2.code()).isEqualTo(FailureCode.INVALID_PAYLOAD);
    }

    @Test
    void permanentCodesAreNeverTransient() {
        for (FailureCode code : FailureCode.values()) {
            if (code.name().contains("PAYLOAD") || code.name().contains("REJECTED") || code.name().contains("UNSUPPORTED")) {
                assertThat(code.category()).isEqualTo(FailureCategory.PERMANENT);
            }
        }
    }
}
