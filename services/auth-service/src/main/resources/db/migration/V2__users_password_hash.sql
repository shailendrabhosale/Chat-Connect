-- P2.C2 (ADR-026). users is empty everywhere at this point (no prod data before P6), so the column
-- goes in NOT NULL directly; with data this would be expand -> backfill -> contract.
ALTER TABLE users ADD COLUMN password_hash text NOT NULL;
-- DelegatingPasswordEncoder format: "{id}hash", e.g. {bcrypt}$2a$12$...
ALTER TABLE users ADD CONSTRAINT users_password_hash_format CHECK (password_hash ~ '^\{[a-z0-9]+\}.+$');
