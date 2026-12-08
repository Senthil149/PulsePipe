package com.pulsepipe.repository;

import com.pulsepipe.entity.ApiKey;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ApiKeyRepository extends JpaRepository<ApiKey, Long> {
    Optional<ApiKey> findByKeyPrefix(String keyPrefix);
    List<ApiKey> findAllByOrderByCreatedAtDesc();
}
