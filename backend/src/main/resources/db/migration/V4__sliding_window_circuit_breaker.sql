-- Rolling count-based outcome window for failure-rate circuit breaking.
-- window_outcomes stores chronological 'S' (success) and 'F' (transient failure) characters.

ALTER TABLE circuit_breaker_states
    ADD COLUMN window_outcomes TEXT NOT NULL DEFAULT '',
    ADD COLUMN window_calls    INT  NOT NULL DEFAULT 0 CHECK (window_calls >= 0),
    ADD COLUMN window_failures INT  NOT NULL DEFAULT 0 CHECK (window_failures >= 0 AND window_failures <= window_calls);

UPDATE circuit_breaker_states
   SET window_outcomes = repeat('F', LEAST(consecutive_failures, 20)),
       window_calls    = LEAST(consecutive_failures, 20),
       window_failures = LEAST(consecutive_failures, 20)
 WHERE state = 'CLOSED' AND consecutive_failures > 0;
