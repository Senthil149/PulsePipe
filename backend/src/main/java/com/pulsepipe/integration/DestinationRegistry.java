package com.pulsepipe.integration;

import com.pulsepipe.dto.DestinationDtos;
import com.pulsepipe.dto.Mappers;
import com.pulsepipe.entity.Destination;
import com.pulsepipe.repository.DestinationRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cached metadata view of configured destinations, refreshed periodically and immediately
 * after administrative mutations commit. Outbound webhook delivery continues loading live
 * encrypted secrets via {@link DestinationRepository} to guarantee fresh rotation state.
 *
 * <p><b>Multi-instance limitation:</b> Immediate post-commit refresh applies to the mutating JVM;
 * peer instances refresh metadata reads within the 30s scheduled interval.
 */
@Component
public class DestinationRegistry {
    private final DestinationRepository repository;
    private volatile Map<String, DestinationDtos.DestinationDto> cache = Map.of();

    public DestinationRegistry(DestinationRepository repository) {
        this.repository = repository;
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 0)
    @Transactional(readOnly = true)
    public void refresh() {
        Map<String, DestinationDtos.DestinationDto> fresh = new ConcurrentHashMap<>();
        for (Destination d : repository.findAllByOrderByCodeAsc()) {
            fresh.put(d.getCode(), Mappers.destination(d));
        }
        cache = Map.copyOf(fresh);
    }

    public List<DestinationDtos.DestinationDto> list() {
        if (cache.isEmpty()) {
            refresh();
        }
        return cache.values().stream()
                .sorted(Comparator.comparing(DestinationDtos.DestinationDto::code))
                .toList();
    }

    public Optional<DestinationDtos.DestinationDto> find(String code) {
        if (cache.isEmpty()) {
            refresh();
        }
        return Optional.ofNullable(cache.get(code));
    }
}
