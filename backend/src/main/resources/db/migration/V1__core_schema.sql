-- PulsePipe core schema. All timestamps are TIMESTAMPTZ and written in UTC.

CREATE TABLE users (
    id              BIGSERIAL PRIMARY KEY,
    username        VARCHAR(64)  NOT NULL UNIQUE,
    password_hash   VARCHAR(100) NOT NULL,
    role            VARCHAR(16)  NOT NULL CHECK (role IN ('ADMIN', 'OPERATOR', 'VIEWER')),
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_login_at   TIMESTAMPTZ
);

CREATE TABLE api_keys (
    id              BIGSERIAL PRIMARY KEY,
    name            VARCHAR(100) NOT NULL,
    key_prefix      VARCHAR(16)  NOT NULL UNIQUE,
    key_hash        VARCHAR(64)  NOT NULL,
    tenant_id       VARCHAR(64)  NOT NULL,
    created_by      BIGINT       REFERENCES users (id),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_used_at    TIMESTAMPTZ,
    revoked_at      TIMESTAMPTZ
);

CREATE TABLE event_types (
    code            VARCHAR(64)  PRIMARY KEY,
    description     VARCHAR(255) NOT NULL,
    destination     VARCHAR(64)  NOT NULL,
    required_fields JSONB        NOT NULL DEFAULT '[]'::jsonb,
    max_retries     INT          NOT NULL DEFAULT 5 CHECK (max_retries >= 0 AND max_retries <= 50),
    default_priority INT         NOT NULL DEFAULT 5 CHECK (default_priority BETWEEN 0 AND 9),
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE events (
    id                     BIGSERIAL PRIMARY KEY,
    event_id               UUID         NOT NULL UNIQUE,
    tenant_id              VARCHAR(64)  NOT NULL,
    event_type             VARCHAR(64)  NOT NULL REFERENCES event_types (code),
    payload                JSONB        NOT NULL,
    payload_hash           VARCHAR(64)  NOT NULL,
    status                 VARCHAR(20)  NOT NULL CHECK (status IN ('RECEIVED','PENDING','PROCESSING','RETRY_SCHEDULED',
                                                                   'PROCESSED','FAILED','DEAD_LETTER','QUARANTINED')),
    idempotency_key        VARCHAR(128),
    retry_count            INT          NOT NULL DEFAULT 0,
    max_retries            INT          NOT NULL,
    attempt_count          INT          NOT NULL DEFAULT 0,
    replay_count           INT          NOT NULL DEFAULT 0,
    priority               INT          NOT NULL DEFAULT 5,
    destination            VARCHAR(64)  NOT NULL,
    source                 VARCHAR(16)  NOT NULL DEFAULT 'API',
    next_attempt_type      VARCHAR(20)  NOT NULL DEFAULT 'INITIAL',
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    processing_started_at  TIMESTAMPTZ,
    processed_at           TIMESTAMPTZ,
    next_retry_at          TIMESTAMPTZ,
    lease_expires_at       TIMESTAMPTZ,
    locked_by              VARCHAR(64),
    last_error             TEXT,
    failure_category       VARCHAR(16),
    failure_code           VARCHAR(40),
    CONSTRAINT uq_events_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX idx_events_status          ON events (status);
CREATE INDEX idx_events_event_type      ON events (event_type);
CREATE INDEX idx_events_created_at      ON events (created_at DESC);
CREATE INDEX idx_events_tenant          ON events (tenant_id, created_at DESC);
CREATE INDEX idx_events_destination     ON events (destination, status);
-- Partial indexes that keep the worker claim query cheap regardless of table size.
CREATE INDEX idx_events_claim_pending   ON events (priority DESC, created_at) WHERE status = 'PENDING';
CREATE INDEX idx_events_next_retry      ON events (next_retry_at) WHERE status = 'RETRY_SCHEDULED';
CREATE INDEX idx_events_lease           ON events (lease_expires_at) WHERE status = 'PROCESSING';
CREATE INDEX idx_events_processed_at    ON events (processed_at) WHERE processed_at IS NOT NULL;

CREATE TABLE event_attempts (
    id                     BIGSERIAL PRIMARY KEY,
    event_id               BIGINT       NOT NULL REFERENCES events (id) ON DELETE CASCADE,
    attempt_number         INT          NOT NULL,
    attempt_type           VARCHAR(20)  NOT NULL CHECK (attempt_type IN ('INITIAL','AUTO_RETRY','MANUAL_RETRY','REPLAY','BULK_REPLAY')),
    worker_id              VARCHAR(64)  NOT NULL,
    started_at             TIMESTAMPTZ  NOT NULL,
    finished_at            TIMESTAMPTZ,
    duration_ms            BIGINT,
    outcome                VARCHAR(20)  NOT NULL CHECK (outcome IN ('SUCCESS','FAILURE','LEASE_EXPIRED')),
    failure_category       VARCHAR(16),
    failure_code           VARCHAR(40),
    error_message          TEXT,
    classification_reason  TEXT,
    recovery_decision      TEXT,
    CONSTRAINT uq_attempt_number UNIQUE (event_id, attempt_number)
);
CREATE INDEX idx_attempts_finished ON event_attempts (finished_at DESC);
CREATE INDEX idx_attempts_failures ON event_attempts (finished_at DESC) WHERE outcome = 'FAILURE';

CREATE TABLE circuit_breaker_states (
    destination            VARCHAR(64)  PRIMARY KEY,
    state                  VARCHAR(16)  NOT NULL DEFAULT 'CLOSED' CHECK (state IN ('CLOSED','OPEN','HALF_OPEN')),
    consecutive_failures   INT          NOT NULL DEFAULT 0,
    half_open_successes    INT          NOT NULL DEFAULT 0,
    half_open_in_flight    INT          NOT NULL DEFAULT 0,
    opened_at              TIMESTAMPTZ,
    last_failure_at        TIMESTAMPTZ,
    last_transition_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_transition_reason TEXT,
    open_count             INT          NOT NULL DEFAULT 0
);

CREATE TABLE incidents (
    id              BIGSERIAL PRIMARY KEY,
    fingerprint     VARCHAR(64)  NOT NULL,
    title           VARCHAR(255) NOT NULL,
    status          VARCHAR(16)  NOT NULL CHECK (status IN ('OPEN','ACKNOWLEDGED','RESOLVED')),
    severity        VARCHAR(16)  NOT NULL CHECK (severity IN ('LOW','MEDIUM','HIGH','CRITICAL')),
    destination     VARCHAR(64),
    event_type      VARCHAR(64),
    failure_code    VARCHAR(40),
    summary         TEXT         NOT NULL,
    occurrences     INT          NOT NULL DEFAULT 1,
    first_seen_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_seen_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    acknowledged_by VARCHAR(64),
    resolved_at     TIMESTAMPTZ,
    resolution_note TEXT
);
-- Only one non-resolved incident may exist per fingerprint (deduplication).
CREATE UNIQUE INDEX uq_incident_open_fingerprint ON incidents (fingerprint) WHERE status <> 'RESOLVED';
CREATE INDEX idx_incidents_status ON incidents (status, last_seen_at DESC);

CREATE TABLE recovery_playbooks (
    code                    VARCHAR(40)  PRIMARY KEY,
    name                    VARCHAR(100) NOT NULL,
    description             TEXT         NOT NULL,
    trigger_condition       VARCHAR(255) NOT NULL,
    failure_category        VARCHAR(16),
    eligibility_rule        VARCHAR(255) NOT NULL,
    action                  VARCHAR(40)  NOT NULL,
    mode                    VARCHAR(16)  NOT NULL CHECK (mode IN ('AUTOMATIC','APPROVAL')),
    max_executions          INT          NOT NULL,
    execution_window_seconds INT         NOT NULL DEFAULT 3600,
    cooldown_seconds        INT          NOT NULL DEFAULT 0,
    permission_level        VARCHAR(16)  NOT NULL CHECK (permission_level IN ('SYSTEM','OPERATOR','ADMIN')),
    enabled                 BOOLEAN      NOT NULL DEFAULT TRUE,
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE recovery_actions (
    id              BIGSERIAL PRIMARY KEY,
    playbook_code   VARCHAR(40)  REFERENCES recovery_playbooks (code),
    action_type     VARCHAR(40)  NOT NULL,
    mode            VARCHAR(16)  NOT NULL CHECK (mode IN ('AUTOMATIC','APPROVAL','MANUAL')),
    status          VARCHAR(20)  NOT NULL CHECK (status IN ('PENDING_APPROVAL','APPROVED','REJECTED','EXPIRED',
                                                            'EXECUTING','COMPLETED','FAILED','SKIPPED')),
    scope_key       VARCHAR(128),
    event_id        BIGINT       REFERENCES events (id) ON DELETE SET NULL,
    incident_id     BIGINT       REFERENCES incidents (id) ON DELETE SET NULL,
    destination     VARCHAR(64),
    parameters      JSONB        NOT NULL DEFAULT '{}'::jsonb,
    reason          TEXT         NOT NULL,
    result          TEXT,
    affected_count  INT          NOT NULL DEFAULT 0,
    triggered_by    VARCHAR(64)  NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    executed_at     TIMESTAMPTZ
);
CREATE INDEX idx_recovery_actions_created ON recovery_actions (created_at DESC);
CREATE INDEX idx_recovery_actions_playbook_scope ON recovery_actions (playbook_code, scope_key, created_at DESC);
CREATE INDEX idx_recovery_actions_event ON recovery_actions (event_id);

CREATE TABLE recovery_approvals (
    id                  BIGSERIAL PRIMARY KEY,
    recovery_action_id  BIGINT       NOT NULL UNIQUE REFERENCES recovery_actions (id) ON DELETE CASCADE,
    requested_by        VARCHAR(64)  NOT NULL,
    requested_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at          TIMESTAMPTZ  NOT NULL,
    decision            VARCHAR(16)  CHECK (decision IN ('APPROVED','REJECTED','EXPIRED')),
    decided_by          VARCHAR(64),
    decided_at          TIMESTAMPTZ,
    comment             TEXT
);
CREATE INDEX idx_approvals_pending ON recovery_approvals (expires_at) WHERE decision IS NULL;

CREATE TABLE audit_logs (
    id           BIGSERIAL PRIMARY KEY,
    actor        VARCHAR(64)  NOT NULL,
    action       VARCHAR(64)  NOT NULL,
    entity_type  VARCHAR(40)  NOT NULL,
    entity_id    VARCHAR(64),
    details      JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_audit_created ON audit_logs (created_at DESC);
CREATE INDEX idx_audit_entity ON audit_logs (entity_type, entity_id);
