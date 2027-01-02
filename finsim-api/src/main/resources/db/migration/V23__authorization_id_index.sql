-- An authorization of an ended run is read by its ID alone. The primary key starts with the run.
CREATE INDEX idx_authorizations_id ON authorizations (id);
