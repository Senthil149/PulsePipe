-- Phase 3A: Configurable webhook destination metadata and encrypted signing secrets.
-- Existing destinations default to SIMULATED to preserve all existing behavior.

CREATE TABLE destinations (
    code                        VARCHAR(64)  PRIMARY KEY,
    name                        VARCHAR(100) NOT NULL,
    mode                        VARCHAR(16)  NOT NULL DEFAULT 'SIMULATED' CHECK (mode IN ('SIMULATED', 'WEBHOOK')),
    endpoint_url                TEXT,
    timeout_ms                  INT          NOT NULL DEFAULT 5000 CHECK (timeout_ms BETWEEN 500 AND 15000),
    custom_headers              JSONB        NOT NULL DEFAULT '{}'::jsonb,
    enabled                     BOOLEAN      NOT NULL DEFAULT TRUE,
    signing_secret_enc          TEXT,
    secret_prefix               VARCHAR(16),
    previous_secret_enc         TEXT,
    previous_secret_expires_at  TIMESTAMPTZ,
    created_at                  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at                  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by                  VARCHAR(64),
    CONSTRAINT chk_destinations_webhook_url CHECK (mode <> 'WEBHOOK' OR endpoint_url IS NOT NULL)
);

INSERT INTO destinations (code, name, mode) VALUES
 ('orders-service',        'Orders Service',        'SIMULATED'),
 ('payments-gateway',      'Payments Gateway',      'SIMULATED'),
 ('inventory-service',     'Inventory Service',     'SIMULATED'),
 ('notifications-service', 'Notifications Service', 'SIMULATED'),
 ('logistics-service',     'Logistics Service',     'SIMULATED')
ON CONFLICT (code) DO NOTHING;
