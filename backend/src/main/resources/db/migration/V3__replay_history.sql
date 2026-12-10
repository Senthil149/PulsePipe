-- Add replay tracking columns to events so every replay records when and by whom it was triggered.

ALTER TABLE events
    ADD COLUMN last_replayed_at TIMESTAMPTZ,
    ADD COLUMN last_replayed_by VARCHAR(64);
