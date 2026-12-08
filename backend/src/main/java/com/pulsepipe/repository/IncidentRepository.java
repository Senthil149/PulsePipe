package com.pulsepipe.repository;

import com.pulsepipe.entity.Incident;
import com.pulsepipe.entity.IncidentStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.Optional;

public interface IncidentRepository extends JpaRepository<Incident, Long> {
    Page<Incident> findByStatusInOrderByLastSeenAtDesc(Collection<IncidentStatus> statuses, Pageable pageable);

    Optional<Incident> findFirstByFingerprintAndStatusNot(String fingerprint, IncidentStatus status);

    long countByStatusNot(IncidentStatus status);
}
