package com.pulsepipe.repository;

import com.pulsepipe.entity.RecoveryApproval;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import jakarta.persistence.LockModeType;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RecoveryApprovalRepository extends JpaRepository<RecoveryApproval, Long> {
    List<RecoveryApproval> findByDecisionIsNullOrderByRequestedAtDesc();

    Page<RecoveryApproval> findAllByOrderByRequestedAtDesc(Pageable pageable);

    List<RecoveryApproval> findByDecisionIsNullAndExpiresAtBefore(Instant now);

    @Query(value = "SELECT * FROM recovery_approvals WHERE decision IS NULL AND expires_at < :now ORDER BY expires_at LIMIT 200 FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    List<RecoveryApproval> findOverdueForUpdateSkipLocked(@Param("now") Instant now);

    long countByDecisionIsNull();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from RecoveryApproval a where a.id = :id")
    Optional<RecoveryApproval> findByIdForUpdate(Long id);
}
