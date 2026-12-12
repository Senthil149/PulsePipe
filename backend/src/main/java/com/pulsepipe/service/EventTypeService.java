package com.pulsepipe.service;

import com.pulsepipe.dto.OpsDtos;
import com.pulsepipe.entity.EventType;
import com.pulsepipe.repository.EventTypeRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cached view of configurable event types (refreshed every 30s on each JVM and on change).
 *
 * <p><b>Multi-instance limitation:</b> Peer instances observe schema/enablement updates within the
 * 30s scheduled refresh interval.
 */
@Service
public class EventTypeService {
    private final EventTypeRepository repository;
    private volatile Map<String, EventType> cache = Map.of();

    public EventTypeService(EventTypeRepository repository) {
        this.repository = repository;
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 0)
    @Transactional(readOnly = true)
    public void refresh() {
        Map<String, EventType> fresh = new ConcurrentHashMap<>();
        repository.findAll().forEach(t -> fresh.put(t.getCode(), t));
        cache = fresh;
    }

    public Optional<EventType> find(String code) {
        if (cache.isEmpty()) {
            refresh();
        }
        return Optional.ofNullable(cache.get(code));
    }

    public List<String> requiredFields(EventType type) {
        List<String> fields = new ArrayList<>();
        type.getRequiredFields().forEach(n -> fields.add(n.asText()));
        return fields;
    }

    public List<OpsDtos.EventTypeDto> list() {
        if (cache.isEmpty()) {
            refresh();
        }
        return cache.values().stream()
                .sorted((a, b) -> a.getCode().compareTo(b.getCode()))
                .map(t -> new OpsDtos.EventTypeDto(t.getCode(), t.getDescription(), t.getDestination(),
                        requiredFields(t), t.getMaxRetries(), t.getDefaultPriority(), t.isEnabled()))
                .toList();
    }
}
