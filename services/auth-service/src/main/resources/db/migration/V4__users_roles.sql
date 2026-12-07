-- P2.C5 (ADR-027). Global roles (RBAC level 1; conversation roles P3, workspace roles P25).
-- Existing rows become USER via the default. ADMIN is granted by SQL only (no grant API yet).
ALTER TABLE users ADD COLUMN roles text[] NOT NULL DEFAULT '{USER}';
ALTER TABLE users ADD CONSTRAINT users_roles_known CHECK (roles <@ ARRAY['USER', 'ADMIN']::text[] AND cardinality(roles) >= 1);
