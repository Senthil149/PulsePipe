package com.pulsepipe.repository;

import com.pulsepipe.entity.CircuitBreakerStateEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface CircuitBreakerStateRepository extends JpaRepository<CircuitBreakerStateEntity, String> {
    List<CircuitBreakerStateEntity> findAllByOrderByDestinationAsc();
}
