-- Additive multi-instance coordination fields and indexes (V1-V5 remain unchanged).
-- Track which PROCESSING event holds a HALF_OPEN circuit probe slot so lease recovery
-- and circuit maintenance reconcile probe capacity safely across instances.
ALTER TABLE events
    ADD COLUMN circuit_probe BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX idx_events_active_circuit_probe
    ON events (destination)
    WHERE status = 'PROCESSING' AND circuit_probe = TRUE;

-- Optimistic version guard on destinations to complement pessimistic FOR UPDATE locking
-- across concurrent updates and signing-secret rotations.
ALTER TABLE destinations
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
