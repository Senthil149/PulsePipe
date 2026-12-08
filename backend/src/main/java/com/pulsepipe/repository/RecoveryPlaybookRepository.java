package com.pulsepipe.repository;

import com.pulsepipe.entity.RecoveryPlaybook;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RecoveryPlaybookRepository extends JpaRepository<RecoveryPlaybook, String> {
}
