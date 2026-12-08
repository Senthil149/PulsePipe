-- Reference data: demonstration event types (all routed to SIMULATED destinations) and recovery playbooks.

INSERT INTO event_types (code, description, destination, required_fields, max_retries, default_priority) VALUES
 ('ORDER_CREATED',      'An order was placed (demo)',                 'orders-service',        '["orderId","customerId","items","totalAmount"]', 5, 6),
 ('PAYMENT_COMPLETED',  'A payment was captured (demo)',              'payments-gateway',      '["paymentId","orderId","amount","currency"]',    6, 8),
 ('PAYMENT_FAILED',     'A payment attempt was declined (demo)',      'payments-gateway',      '["paymentId","orderId","reason"]',               6, 7),
 ('INVENTORY_UPDATED',  'Stock level changed for a SKU (demo)',       'inventory-service',     '["sku","quantity"]',                             4, 4),
 ('USER_REGISTERED',    'A new user signed up (demo)',                'notifications-service', '["userId","email"]',                             3, 3),
 ('DELIVERY_ASSIGNED',  'A courier was assigned to a delivery (demo)','logistics-service',     '["deliveryId","orderId","courierId"]',           5, 5);

INSERT INTO circuit_breaker_states (destination) VALUES
 ('orders-service'), ('payments-gateway'), ('inventory-service'), ('notifications-service'), ('logistics-service');

INSERT INTO recovery_playbooks (code, name, description, trigger_condition, failure_category, eligibility_rule, action, mode,
                                max_executions, execution_window_seconds, cooldown_seconds, permission_level) VALUES
 ('NETWORK_TIMEOUT', 'Retry transient failures',
  'Transient failures (timeouts, connection errors, 5xx) are retried with exponential backoff and jitter.',
  'Attempt failed with a TRANSIENT classification', 'TRANSIENT',
  'retry_count < max_retries', 'RETRY_WITH_BACKOFF', 'AUTOMATIC', 50, 3600, 0, 'SYSTEM'),
 ('DESTINATION_UNAVAILABLE', 'Open circuit and pause delivery',
  'When consecutive transient failures for a destination reach the threshold, the circuit opens and delivery to it is paused.',
  'Consecutive transient failures >= circuit failure threshold', 'TRANSIENT',
  'circuit state is CLOSED or HALF_OPEN', 'OPEN_CIRCUIT', 'AUTOMATIC', 1000, 3600, 0, 'SYSTEM'),
 ('INVALID_PAYLOAD', 'Quarantine invalid events',
  'Permanent failures (business validation, unsupported schema, 4xx) are never retried; the event is quarantined and reported.',
  'Attempt failed with a PERMANENT classification', 'PERMANENT',
  'always', 'QUARANTINE', 'AUTOMATIC', 100000, 3600, 0, 'SYSTEM'),
 ('REPEATED_FAILURE', 'Dead-letter and open incident',
  'Events that exhaust their retry budget are moved to the dead letter queue and grouped into an incident.',
  'retry_count >= max_retries after a failed attempt', NULL,
  'retry budget exhausted', 'DEAD_LETTER_AND_INCIDENT', 'AUTOMATIC', 100000, 3600, 0, 'SYSTEM'),
 ('UNKNOWN_FAILURE', 'Bounded retry for unclassified errors',
  'Unclassified errors get a small bounded retry budget, then the event is marked FAILED for investigation.',
  'Attempt failed with an UNKNOWN classification', 'UNKNOWN',
  'retry_count < min(max_retries, unknown retry limit)', 'BOUNDED_RETRY', 'AUTOMATIC', 100000, 3600, 0, 'SYSTEM'),
 ('DESTINATION_RECOVERED', 'Resume paused events',
  'When a circuit closes after a successful half-open probe, events waiting on that destination are released for delivery.',
  'Circuit transitioned HALF_OPEN -> CLOSED', NULL,
  'events in RETRY_SCHEDULED for the destination', 'RESUME_EVENTS', 'AUTOMATIC', 20, 3600, 30, 'SYSTEM'),
 ('DLQ_BULK_REPLAY', 'Bulk replay from dead letter queue',
  'Replays a selected set of dead-lettered events. Can cause repeated downstream side effects, so it always requires administrator approval.',
  'Operator request', NULL,
  'events in DEAD_LETTER, FAILED or QUARANTINED', 'BULK_REPLAY', 'APPROVAL', 50, 3600, 0, 'ADMIN'),
 ('POLICY_CHANGE', 'Change a recovery playbook',
  'Changes to playbook settings alter automated behaviour and therefore require administrator approval.',
  'Operator request', NULL,
  'target playbook exists', 'UPDATE_PLAYBOOK', 'APPROVAL', 100, 3600, 0, 'ADMIN');
