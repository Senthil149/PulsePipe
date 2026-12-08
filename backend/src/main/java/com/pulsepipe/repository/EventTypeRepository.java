package com.pulsepipe.repository;

import com.pulsepipe.entity.EventType;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface EventTypeRepository extends JpaRepository<EventType, String> {
    List<EventType> findAllByOrderByCodeAsc();
}
