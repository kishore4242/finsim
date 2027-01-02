-- When a snapshot was retired on request. Its clock image is gone then, and the row stays as history.
ALTER TABLE simulation_snapshots ADD COLUMN retired_at TIMESTAMPTZ;
