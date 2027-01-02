-- Runs that a reset or a snapshot restore ended on request. A run that is neither active nor listed
-- here was ended by a recovery: nobody declared its payments finished. Older runs are not guessed.
CREATE TABLE simulation_ended_runs (
    run_id VARCHAR(64) PRIMARY KEY,
    ended_by VARCHAR(32) NOT NULL CHECK (ended_by IN ('RESET', 'SNAPSHOT_RESTORE')),
    ended_at TIMESTAMPTZ NOT NULL
);
