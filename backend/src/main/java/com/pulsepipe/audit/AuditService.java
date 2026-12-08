package com.pulsepipe.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.entity.AuditLog;
import com.pulsepipe.repository.AuditLogRepository;
import com.pulsepipe.util.Jsons;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/**
 * Append-only audit trail. Joins the caller's transaction so the audit record commits
 * (or rolls back) together with the change it describes.
 */
@Service
public class AuditService {
    private final AuditLogRepository repository;

    public AuditService(AuditLogRepository repository) {
        this.repository = repository;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void record(String actor, String action, String entityType, Object entityId, Map<String, ?> details) {
        JsonNode node = Jsons.valueToTree(details == null ? Map.of() : details);
        repository.save(new AuditLog(actor, action, entityType, entityId == null ? null : String.valueOf(entityId), node));
    }
}
