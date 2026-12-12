package com.pulsepipe.repository;

import com.pulsepipe.entity.Event;
import com.pulsepipe.entity.EventStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EventRepository extends JpaRepository<Event, Long>, JpaSpecificationExecutor<Event> {
    Optional<Event> findByEventId(UUID eventId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from Event e where e.eventId = :eventId")
    Optional<Event> findByEventIdForUpdate(@Param("eventId") UUID eventId);

    Optional<Event> findByTenantIdAndIdempotencyKey(String tenantId, String idempotencyKey);

    long countByStatus(EventStatus status);

    List<Event> findByEventIdIn(Collection<UUID> eventIds);

    @Query("select e.eventId from Event e where e.status in :statuses order by e.updatedAt desc limit :limit")
    List<UUID> findEventIdsByStatusIn(Collection<EventStatus> statuses, int limit);
}
