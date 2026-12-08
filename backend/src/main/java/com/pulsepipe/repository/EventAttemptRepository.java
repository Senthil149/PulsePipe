package com.pulsepipe.repository;

import com.pulsepipe.entity.EventAttempt;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface EventAttemptRepository extends JpaRepository<EventAttempt, Long> {
    List<EventAttempt> findByEventDbIdOrderByAttemptNumberAsc(Long eventDbId);

    Page<EventAttempt> findAllByOrderByIdDesc(Pageable pageable);
}
