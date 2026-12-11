-- Creates the provisioning ADMIN account application.yml expects
-- (protean.worker.db.admin-username / admin-password). Auto-provision creates one database + account per SCOPE,
-- at the first deploy into that scope, through this account — so it needs CREATE DATABASE/USER + GRANT OPTION.
-- Runs on first boot of a fresh data volume, and its file name (00-…) sorts it before any data init.
-- Live-demo credentials — not for prod.
--
-- ★ WHY *.* AND WHY THAT MEANS "THIS INSTANCE ONLY". protean names each scope database and its account after the
-- scope itself (no prefix) and grants the scope account ALL on it, so the admin must hold every database-level
-- privilege on any database name a scope could take. That makes it able to read and change EVERY schema on the
-- instance. Fine for this throwaway docker database; on a real server use an instance that exists for provisioning only.
-- ★ WHY A LIST AND NOT `ALL`. These are the database-level privileges plus CREATE USER — exactly what protean's
-- six statements need (measured on MySQL 8.4). ALL would add SHUTDOWN, FILE, the SET GLOBAL family and every
-- dynamic privilege, none of which provisioning uses.
-- The password below is the generated throwaway that application.yml carries as the
-- ${WORKER_DB_ADMIN_PASSWORD:...} fallback.
CREATE USER IF NOT EXISTS 'protean_admin'@'%' IDENTIFIED BY 'HfyXLjm9tAffLvBJxiodTYwE';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, REFERENCES, INDEX, ALTER, CREATE TEMPORARY TABLES,
  LOCK TABLES, EXECUTE, CREATE VIEW, SHOW VIEW, CREATE ROUTINE, ALTER ROUTINE, EVENT, TRIGGER, CREATE USER
  ON *.* TO 'protean_admin'@'%' WITH GRANT OPTION;
FLUSH PRIVILEGES;
