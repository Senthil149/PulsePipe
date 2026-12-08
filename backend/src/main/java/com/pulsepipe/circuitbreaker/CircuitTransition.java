package com.pulsepipe.circuitbreaker;

import com.pulsepipe.entity.CircuitState;

public record CircuitTransition(String destination, CircuitState from, CircuitState to, String reason) {
}
