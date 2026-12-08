package com.pulsepipe.integration;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public class HandlerRegistry {
    private final Map<String, EventHandler> handlers;

    public HandlerRegistry(List<EventHandler> handlers) {
        this.handlers = handlers.stream().collect(Collectors.toUnmodifiableMap(EventHandler::eventType, Function.identity()));
    }

    public EventHandler get(String eventType) {
        EventHandler handler = handlers.get(eventType);
        if (handler == null) {
            throw new UnsupportedEventTypeException(eventType);
        }
        return handler;
    }
}
