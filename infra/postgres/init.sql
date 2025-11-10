-- CodePulse database bootstrap.
--
-- Runs once, as superuser, from the postgres image entrypoint
-- (/docker-entrypoint-initdb.d). Its only job is to install extensions that
-- the unprivileged application role cannot create for itself.
--
-- Tables, indexes and all subsequent schema changes are owned by Flyway:
--   infra/postgres/migrations/V*.sql

CREATE EXTENSION IF NOT EXISTS vector;
