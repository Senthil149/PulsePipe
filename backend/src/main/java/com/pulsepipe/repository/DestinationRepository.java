package com.pulsepipe.repository;

import com.pulsepipe.entity.Destination;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface DestinationRepository extends JpaRepository<Destination, String> {
    List<Destination> findAllByOrderByCodeAsc();

    /** Acquires a row-level PostgreSQL FOR UPDATE lock to serialize cross-instance config updates and secret rotations. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from Destination d where d.code = :code")
    Optional<Destination> findByCodeForUpdate(@Param("code") String code);
}
