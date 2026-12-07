-- SQLChain node schema, part 0: extensions, schemas, roles, database settings.
--
-- Applied in file-name order by `sqlchain.py` (or the test fixtures) to an empty database, as a
-- superuser, in one transaction. One chain database per PostgreSQL cluster: account roles
-- (`role_<id>`) are cluster-wide objects.
--
-- The cluster must be created with `initdb --no-locale -E UTF8` and every node must run the same
-- PostgreSQL build: collation, encoding and time zone data change query results, and every node
-- must compute the same results (see docs/ARCHITECTURE.md, "Determinism").

CREATE EXTENSION IF NOT EXISTS pg_ecdsa_verify;     -- schema ecdsa_verify: secp256k1 signatures
CREATE EXTENSION IF NOT EXISTS sqlchain_exec;       -- schema sqlchain_exec: sandboxed execution

CREATE SCHEMA sqlchain;   -- consensus state (ledger, log, blocks) and the node's entry points
CREATE SCHEMA node;       -- node-local state (settings, transaction pool, peers): not consensus

DO $$
BEGIN
  -- Read-only role for free reads (direct SQL connections, and `sqlchain.free_read`).
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'anonymous') THEN
    CREATE ROLE anonymous LOGIN;
  END IF;
  -- Role of the node's own daemons (API, network, miner proxy).
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'sqlchain_node') THEN
    CREATE ROLE sqlchain_node LOGIN;
  END IF;
  EXECUTE format('REVOKE ALL ON DATABASE %I FROM PUBLIC', current_database());
  EXECUTE format('GRANT CONNECT ON DATABASE %I TO anonymous, sqlchain_node', current_database());
  -- Defaults for direct connections; account SQL gets fixed settings from sqlchain_exec.run.
  EXECUTE format('ALTER DATABASE %I SET TimeZone = %L', current_database(), 'UTC');
  EXECUTE format('ALTER DATABASE %I SET DateStyle = %L', current_database(), 'ISO, MDY');
  EXECUTE format('ALTER DATABASE %I SET IntervalStyle = %L', current_database(), 'postgres');
  EXECUTE format('ALTER DATABASE %I SET bytea_output = %L', current_database(), 'hex');
END
$$;

ALTER ROLE anonymous SET default_transaction_read_only = on;
ALTER ROLE anonymous SET statement_timeout = '5s';
ALTER ROLE anonymous SET search_path = sqlchain;

REVOKE ALL ON SCHEMA public FROM PUBLIC;
