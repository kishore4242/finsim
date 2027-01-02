-- A restore brings a rule back with its ID, and can give it the same creation time and position too.
-- This value tells the new row from the old one. It is not part of a snapshot.
ALTER TABLE fault_rules ADD COLUMN instance_id UUID NOT NULL DEFAULT gen_random_uuid();
