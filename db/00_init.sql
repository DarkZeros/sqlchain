-- SQLChain node schema, part 0: extensions, schemas, roles, database settings.
--
-- Applied in file-name order by `sqlchain.py` (or the test fixtures) to an empty database, as a
-- superuser, in one transaction. Account roles (`role_<id>`) are cluster-wide objects, shared by
-- the node's live database and its checkpoint copies (see docs/NETWORK.md, "Checkpoints"); one
-- chain per PostgreSQL cluster.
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
END
$$;

-- Database-level privileges and defaults. CREATE DATABASE … TEMPLATE does not copy them, so the
-- node applies them again to every copy it makes of the database (checkpoint restores,
-- sqlchaind/checkpoint.py).
CREATE FUNCTION sqlchain.apply_database_settings() RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
  -- Every node runs the PostgreSQL release in the postgres submodule: the same SQL can give
  -- other results in another release, a minor one too (time zone data, case mapping, bug fixes).
  -- Change this together with the submodule.
  IF current_setting('server_version_num')::int <> 180007 THEN
    RAISE EXCEPTION 'this node runs PostgreSQL %, the chain runs on 18.7: rebuild it (./sqlchain.py build)',
      current_setting('server_version');
  END IF;
  -- The default collation sorts and changes case the same on every machine only if it is C or
  -- POSIX (or the builtin provider's, which also keeps LC_COLLATE and LC_CTYPE at C), and
  -- hashes cover UTF-8 bytes.
  IF NOT EXISTS (SELECT 1 FROM pg_database
                  WHERE datname = current_database() AND datlocprovider IN ('c', 'b')
                    AND datcollate IN ('C', 'POSIX') AND datctype IN ('C', 'POSIX')
                    AND pg_encoding_to_char(encoding) = 'UTF8') THEN
    RAISE EXCEPTION 'database % must use the C locale and UTF8 (initdb --no-locale -E UTF8)', current_database();
  END IF;
  EXECUTE format('REVOKE ALL ON DATABASE %I FROM PUBLIC', current_database());
  EXECUTE format('GRANT CONNECT ON DATABASE %I TO anonymous, sqlchain_node', current_database());
  -- Defaults for direct connections; account SQL gets fixed settings from sqlchain_exec.run.
  EXECUTE format('ALTER DATABASE %I SET TimeZone = %L', current_database(), 'UTC');
  EXECUTE format('ALTER DATABASE %I SET DateStyle = %L', current_database(), 'ISO, MDY');
  EXECUTE format('ALTER DATABASE %I SET IntervalStyle = %L', current_database(), 'postgres');
  EXECUTE format('ALTER DATABASE %I SET bytea_output = %L', current_database(), 'hex');
  -- Sealing finds the accounts a block changed from the row counters (sqlchain.changed_accounts).
  EXECUTE format('ALTER DATABASE %I SET track_counts = on', current_database());
END
$$;
SELECT sqlchain.apply_database_settings();

ALTER ROLE anonymous SET default_transaction_read_only = on;
ALTER ROLE anonymous SET statement_timeout = '5s';
ALTER ROLE anonymous SET search_path = sqlchain;

REVOKE ALL ON SCHEMA public FROM PUBLIC;
