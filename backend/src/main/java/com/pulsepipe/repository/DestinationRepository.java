package com.pulsepipe.repository;

import com.pulsepipe.entity.Destination;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface DestinationRepository extends JpaRepository<Destination, String> {
    List<Destination> findAllByOrderByCodeAsc();
}
