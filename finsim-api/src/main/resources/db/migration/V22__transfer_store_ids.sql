-- The store IDs that both banks sent before the debit; a missing leg proves nothing in another store.
ALTER TABLE transfers ADD COLUMN source_store_id VARCHAR(64);
ALTER TABLE transfers ADD COLUMN destination_store_id VARCHAR(64);
