package com.pulsepipe.service;

import com.pulsepipe.dto.EventDtos;
import com.pulsepipe.dto.Mappers;
import com.pulsepipe.dto.PageResponse;
import com.pulsepipe.entity.Event;
import com.pulsepipe.entity.EventStatus;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.repository.EventAttemptRepository;
import com.pulsepipe.repository.EventRepository;
import com.pulsepipe.repository.RecoveryActionRepository;
import com.pulsepipe.security.AuthPrincipal;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Service
public class EventQueryService {
    private final EventRepository events;
    private final EventAttemptRepository attempts;
    private final RecoveryActionRepository actions;

    public EventQueryService(EventRepository events, EventAttemptRepository attempts, RecoveryActionRepository actions) {
        this.events = events;
        this.attempts = attempts;
        this.actions = actions;
    }

    public record Filter(String status, String eventType, String destination, String failureCode, String search,
                         Instant from, Instant to) {
    }

    @Transactional(readOnly = true)
    public PageResponse<EventDtos.EventSummary> list(Filter f, int page, int size, AuthPrincipal principal) {
        Specification<Event> spec = (root, q, cb) -> {
            List<Predicate> p = new ArrayList<>();
            if (principal.isApiKey()) {
                p.add(cb.equal(root.get("tenantId"), principal.tenantId()));
            }
            if (f.status() != null && !f.status().isBlank()) {
                List<EventStatus> statuses = Arrays.stream(f.status().split(",")).map(String::trim)
                        .map(s -> parseStatus(s)).toList();
                p.add(root.get("status").in(statuses));
            }
            if (notBlank(f.eventType())) p.add(cb.equal(root.get("eventType"), f.eventType()));
            if (notBlank(f.destination())) p.add(cb.equal(root.get("destination"), f.destination()));
            if (notBlank(f.failureCode())) p.add(cb.equal(root.get("failureCode").as(String.class), f.failureCode()));
            if (f.from() != null) p.add(cb.greaterThanOrEqualTo(root.get("createdAt"), f.from()));
            if (f.to() != null) p.add(cb.lessThan(root.get("createdAt"), f.to()));
            if (notBlank(f.search())) {
                String s = f.search().trim();
                List<Predicate> any = new ArrayList<>();
                any.add(cb.equal(root.get("idempotencyKey"), s));
                parseUuid(s).ifPresent(u -> any.add(cb.equal(root.get("eventId"), u)));
                any.add(cb.like(cb.lower(root.get("lastError")), "%" + s.toLowerCase().replace("%", "") + "%"));
                p.add(cb.or(any.toArray(new Predicate[0])));
            }
            return cb.and(p.toArray(new Predicate[0]));
        };
        PageRequest pageable = PageRequest.of(Math.max(0, page), Math.min(Math.max(1, size), 200),
                Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by(Sort.Direction.DESC, "id")));
        return PageResponse.of(events.findAll(spec, pageable), Mappers::summary);
    }

    @Transactional(readOnly = true)
    public EventDtos.EventDetail get(UUID eventId, AuthPrincipal principal) {
        Event e = events.findByEventId(eventId)
                .filter(ev -> !principal.isApiKey() || ev.getTenantId().equals(principal.tenantId()))
                .orElseThrow(() -> ApiException.notFound("Event"));
        return Mappers.detail(e, attempts.findByEventDbIdOrderByAttemptNumberAsc(e.getId()),
                principal.isApiKey() ? List.of() : actions.findForEventHistory(e.getId(), e.getEventId().toString()));
    }

    private static EventStatus parseStatus(String s) {
        try {
            return EventStatus.valueOf(s.toUpperCase());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_FILTER", "Unknown status: " + s);
        }
    }

    private static java.util.Optional<UUID> parseUuid(String s) {
        try {
            return java.util.Optional.of(UUID.fromString(s));
        } catch (IllegalArgumentException e) {
            return java.util.Optional.empty();
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
