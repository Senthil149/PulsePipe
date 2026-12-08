package com.pulsepipe.repository;

import com.pulsepipe.entity.RecoveryAction;
import com.pulsepipe.entity.RecoveryActionStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface RecoveryActionRepository extends JpaRepository<RecoveryAction, Long> {
    Page<RecoveryAction> findAllByOrderByCreatedAtDesc(Pageable pageable);

    Page<RecoveryAction> findByPlaybookCodeOrderByCreatedAtDesc(String playbookCode, Pageable pageable);

    List<RecoveryAction> findByEventDbIdOrderByCreatedAtAsc(Long eventDbId);

    @Query("""
            select count(a) from RecoveryAction a
            where a.playbookCode = :playbook and (:scope is null or a.scopeKey = :scope)
              and a.createdAt >= :since and a.status in :statuses
            """)
    long countExecutions(String playbook, String scope, Instant since, Collection<RecoveryActionStatus> statuses);

    Optional<RecoveryAction> findFirstByPlaybookCodeAndScopeKeyAndStatusOrderByCreatedAtDesc(
            String playbookCode, String scopeKey, RecoveryActionStatus status);
}
