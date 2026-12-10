-- SQLChain node schema, part 9: privileges, determinism, DDL guards.
--
-- Who can do what:
--   superuser (the operator)  everything; owns every chain function (SECURITY DEFINER).
--   sqlchain_node             the node's daemons: entry points, node.* tables, the whole log.
--                             Database copies (checkpoints) are made by the network daemon with
--                             a superuser connection (sqlchaind/checkpoint.py).
--   anonymous                 free reads: read-only; chain tables and whatever accounts grant PUBLIC.
--   role_<id>                 account SQL, run by sqlchain_exec.run: its own schema, what other
--                             accounts grant it, and the public chain tables.

-- Schemas and functions ------------------------------------------------------------------------

REVOKE ALL ON SCHEMA sqlchain, node FROM PUBLIC;
GRANT USAGE ON SCHEMA sqlchain TO PUBLIC;
GRANT USAGE ON SCHEMA node TO sqlchain_node;
REVOKE ALL ON SCHEMA sqlchain_exec FROM PUBLIC;
REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA sqlchain, sqlchain_exec FROM PUBLIC;

-- For account SQL and everyone: pure helpers and the transaction context.
GRANT EXECUTE ON FUNCTION
  sqlchain.block_height(), sqlchain.tx_account(), sqlchain.caller(),
  sqlchain.hex(text), sqlchain.to_hex(bytea), sqlchain.zero_pub(), sqlchain.zero_hash(),
  sqlchain.utf8(text), sqlchain.hash_number(bytea), sqlchain.meets_difficulty(bytea, bigint),
  sqlchain.valid_pub(bytea), sqlchain.verify_signature(bytea, bytea, bytea),
  sqlchain.kind_code(sqlchain.tx_kind),
  sqlchain.tx_message(bytea, sqlchain.tx_kind, bigint, bigint, bigint, bigint, bytea, bytea, bigint, text),
  sqlchain.entry_hash(bigint, bigint, bytea, sqlchain.tx_status, bigint),
  sqlchain.block_hash(bigint, bytea, bytea, bytea, bigint, bigint, bytea, bytea),
  sqlchain.pow_hash(bytea, bigint), sqlchain.seal_message(bytea), sqlchain.block_work(bigint),
  sqlchain.entry_json(sqlchain.tx_log), sqlchain.block_json(sqlchain.blocks),
  sqlchain.cfg(text), sqlchain.spendable(sqlchain.ledger, bigint), sqlchain.min_fee(sqlchain.tx_kind, text)
TO PUBLIC;
GRANT EXECUTE ON FUNCTION sqlchain.status(), sqlchain.genesis_doc() TO sqlchain_node, anonymous;

-- The node's daemons.
GRANT EXECUTE ON FUNCTION
  sqlchain.submit_tx(jsonb), sqlchain.pool_add(jsonb), sqlchain.pool_prune(interval),
  sqlchain.serve_query(jsonb), sqlchain.free_read(text),
  sqlchain.build_block(text, text, int), sqlchain.block_export(bigint),
  sqlchain.import_block(jsonb), sqlchain.prune(bigint)
TO sqlchain_node;

-- Tables ---------------------------------------------------------------------------------------

-- Public chain state. Readable from account SQL too, so it must be the same on every node at
-- every point of the log: every node writes a block's header row whole, after its entries.
GRANT SELECT ON sqlchain.chain_state, sqlchain.ledger, sqlchain.blocks TO PUBLIC;
-- The log can be pruned differently on each node: not for account SQL.
GRANT SELECT ON sqlchain.tx_log TO sqlchain_node, anonymous;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA node TO sqlchain_node;

-- Determinism ----------------------------------------------------------------------------------
-- Account SQL must give the same result on every node. sqlchain_exec fixes the settings and
-- the clock and rejects node-local values (OIDs, xids, system columns, session_user); here,
-- functions and catalogs that differ between nodes are taken away from everyone but the
-- superuser. now(), CURRENT_TIMESTAMP etc. stay: in transactions they return the logged time.

DO $$
DECLARE
  f regprocedure;
  r regclass;
  cols text;
BEGIN
  FOR f IN
    SELECT p.oid::regprocedure FROM pg_proc p
     WHERE p.pronamespace = 'pg_catalog'::regnamespace AND (
           p.proname = ANY (ARRAY[
             'clock_timestamp', 'timeofday', 'random', 'random_normal', 'setseed',
             'gen_random_uuid', 'uuidv4', 'uuidv7',
             'pg_backend_pid', 'inet_client_addr', 'inet_client_port', 'inet_server_addr',
             'inet_server_port', 'version', 'current_setting', 'set_config', 'pg_show_all_settings',
             'pg_settings_get_flags', 'pg_postmaster_start_time', 'pg_conf_load_time',
             'pg_notify', 'pg_listening_channels', 'pg_sleep', 'pg_sleep_for', 'pg_sleep_until',
             'pg_my_temp_schema', 'pg_is_in_recovery', 'pg_jit_available',
             'txid_current', 'txid_current_if_assigned', 'txid_current_snapshot',
             'pg_current_xact_id', 'pg_current_xact_id_if_assigned', 'pg_current_snapshot',
             'pg_xact_status', 'txid_status', 'pg_xact_commit_timestamp',
             'pg_relation_size', 'pg_total_relation_size', 'pg_table_size', 'pg_indexes_size',
             'pg_database_size', 'pg_tablespace_size', 'pg_relation_filenode',
             'pg_relation_filepath', 'pg_filenode_relation', 'pg_size_pretty_relation',
             -- Stored sizes: PostgreSQL compresses large values, and the compressed size of a
             -- value that holds OIDs (an enum array, a row of an account's type) differs too.
             'pg_column_size', 'pg_column_compression',
             -- The versions of the machine's ICU and C libraries.
             'pg_collation_actual_version', 'pg_database_collation_actual_version',
             'icu_unicode_version',
             'lowrite', 'loread'])
           OR p.proname LIKE 'pg\_advisory%' OR p.proname LIKE 'pg\_try\_advisory%'
           OR p.proname LIKE 'lo\_%' OR p.proname LIKE 'pg\_stat\_%'
           OR p.proname LIKE 'pg\_%wal%' OR p.proname LIKE 'pg\_last\_%')
  LOOP
    EXECUTE format('REVOKE EXECUTE ON FUNCTION %s FROM PUBLIC', f);
  END LOOP;

  -- By the C function they run, so that every name of one goes (pow and power, ln and dlog1…).
  FOR f IN
    SELECT p.oid::regprocedure FROM pg_proc p
     WHERE p.pronamespace = 'pg_catalog'::regnamespace
       AND p.prolang = (SELECT oid FROM pg_language WHERE lanname = 'internal')
       AND p.prosrc = ANY (ARRAY[
             -- Floating-point maths from the machine's maths library (libm), whose last bits
             -- differ between libraries, their versions and CPUs: exp, ln, log, power (and ^),
             -- cbrt (||/), trigonometry, erf, gamma; ts_rank and polygon(circle) use it inside.
             -- numeric has exact exp, ln, log, power and sqrt. float8 keeps + - * / and sqrt,
             -- which IEEE 754 makes exact on every machine (sqlchain.py builds PostgreSQL with
             -- -ffp-contract=off, so the compiler does not fuse them into other operations).
             'dexp', 'dlog1', 'dlog10', 'dpow', 'dcbrt', 'dsin', 'dcos', 'dtan', 'dcot',
             'dasin', 'dacos', 'datan', 'datan2', 'dsind', 'dcosd', 'dtand', 'dcotd', 'dasind',
             'dacosd', 'datand', 'datan2d', 'dsinh', 'dcosh', 'dtanh', 'dasinh', 'dacosh',
             'datanh', 'derf', 'derfc', 'dgamma', 'dlgamma', 'circle_poly',
             'ts_rank_tt', 'ts_rank_ttf', 'ts_rank_wtt', 'ts_rank_wttf',
             'ts_rankcd_tt', 'ts_rankcd_ttf', 'ts_rankcd_wtt', 'ts_rankcd_wttf',
             -- Values that hold OIDs: an enum value is the OID of its label, an aclitem holds
             -- role OIDs, and the binary form of arrays and rows names their types' OIDs.
             'hashenum', 'hashenumextended', 'hash_aclitem', 'hash_aclitem_extended',
             'hash_array', 'hash_array_extended', 'hash_record', 'hash_record_extended',
             'hash_range', 'hash_range_extended', 'hash_multirange', 'hash_multirange_extended',
             'array_send', 'anyarray_send', 'record_send'])
  LOOP
    EXECUTE format('REVOKE EXECUTE ON FUNCTION %s FROM PUBLIC', f);
  END LOOP;

  FOR r IN
    SELECT c.oid::regclass FROM pg_class c
     WHERE c.relnamespace = 'pg_catalog'::regnamespace AND c.relkind IN ('r', 'v') AND (
           c.relname = ANY (ARRAY[
             'pg_settings', 'pg_database', 'pg_namespace', 'pg_roles', 'pg_user', 'pg_group',
             'pg_auth_members', 'pg_locks', 'pg_stats', 'pg_stats_ext', 'pg_stats_ext_exprs',
             'pg_prepared_xacts', 'pg_available_extensions', 'pg_available_extension_versions',
             'pg_timezone_names', 'pg_timezone_abbrevs', 'pg_replication_slots',
             'pg_replication_origin_status', 'pg_wait_events', 'pg_aios',
             'pg_largeobject_metadata', 'pg_publication', 'pg_publication_rel',
             'pg_publication_namespace', 'pg_publication_tables', 'pg_extension'])
           OR c.relname LIKE 'pg\_stat%')
  LOOP
    EXECUTE format('REVOKE SELECT ON %s FROM PUBLIC', r);
  END LOOP;

  -- pg_class without its physical statistics (pages, tuples, frozen xids).
  SELECT string_agg(quote_ident(attname), ', ' ORDER BY attnum) INTO cols
    FROM pg_attribute
   WHERE attrelid = 'pg_catalog.pg_class'::regclass AND attnum > 0 AND NOT attisdropped
     AND attname NOT IN ('relpages', 'reltuples', 'relallvisible', 'relallfrozen',
                         'relfrozenxid', 'relminmxid', 'relfilenode');
  REVOKE SELECT ON pg_catalog.pg_class FROM PUBLIC;
  EXECUTE format('GRANT SELECT (%s) ON pg_catalog.pg_class TO PUBLIC', cols);

  -- pg_attribute without attoptions: PostgreSQL 18.7 keeps there each column's version
  -- (pg_attver), a WAL position, which differs from node to node.
  SELECT string_agg(quote_ident(attname), ', ' ORDER BY attnum) INTO cols
    FROM pg_attribute
   WHERE attrelid = 'pg_catalog.pg_attribute'::regclass AND attnum > 0 AND NOT attisdropped
     AND attname <> 'attoptions';
  REVOKE SELECT ON pg_catalog.pg_attribute FROM PUBLIC;
  EXECUTE format('GRANT SELECT (%s) ON pg_catalog.pg_attribute TO PUBLIC', cols);

  -- pg_collation as on every machine. initdb adds a collation for each locale of the machine's
  -- C library and of its ICU, and gives the built-in "unicode" (ICU, which cannot be dropped)
  -- the ICU version: account SQL could read and store them. Accounts cannot use these
  -- collations (sqlchain_exec.portable_collation); C, POSIX and the builtin provider's stay.
  SELECT string_agg(oid::regcollation::text, ', ') INTO cols
    FROM pg_collation
   WHERE collprovider IN ('c', 'i') AND collname NOT IN ('C', 'POSIX', 'unicode')
     AND collencoding IN (-1, pg_char_to_encoding(getdatabaseencoding()));
  IF cols IS NOT NULL THEN
    EXECUTE 'DROP COLLATION ' || cols;
  END IF;
  -- C library locales of other encodings (de_DE: LATIN1) cannot be named in this database.
  -- initdb gives them no comment and no dependency: only their rows go.
  DELETE FROM pg_catalog.pg_collation WHERE collprovider = 'c' AND collname NOT IN ('C', 'POSIX');
  UPDATE pg_catalog.pg_collation SET collversion = NULL WHERE collname = 'unicode';
END
$$;

-- DDL guards -----------------------------------------------------------------------------------

-- Before DDL from account SQL: forbid statements that would break the account model or hide
-- work from the determinism checks (rule actions are not analysed by sqlchain_exec). Accounts
-- cannot make collations: the ones that behave the same on every machine already exist (C,
-- POSIX, and the builtin provider's ucs_basic, pg_c_utf8 and pg_unicode_fast).
CREATE FUNCTION sqlchain.ddl_guard_start() RETURNS event_trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
  IF sqlchain_exec.in_sandbox()
     AND tg_tag IN ('CREATE RULE', 'CREATE SCHEMA', 'ALTER SCHEMA', 'DROP SCHEMA',
                    'CREATE EXTENSION', 'ALTER EXTENSION', 'CREATE PUBLICATION',
                    'ALTER PUBLICATION', 'CREATE SUBSCRIPTION', 'CREATE COLLATION') THEN
    RAISE EXCEPTION '% is not allowed in transactions', tg_tag;
  END IF;
END
$$;

-- After DDL from account SQL: unlogged tables lose their rows in a crash, and sequences with
-- CACHE > 1 hand out numbers per session; both would make nodes diverge. So would columns that
-- store object ids (oid, regclass, …) or transaction ids: the ids differ from node to node, and
-- a regclass prints the name of the table it points to, which can change without its row
-- changing (sealing would not know that the row's account changed). Columns, indexes, domains,
-- ranges and partition keys must use collations that sort the same on every machine
-- (sqlchain_exec.portable_collation): an ICU or C library locale sorts as the library installed
-- on the machine does. Expressions in DDL are checked by sqlchain_exec itself, before they run.
CREATE FUNCTION sqlchain.ddl_guard_end() RETURNS event_trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  r record;
BEGIN
  IF NOT sqlchain_exec.in_sandbox() THEN
    RETURN;
  END IF;
  FOR r IN SELECT * FROM pg_event_trigger_ddl_commands() WHERE classid = 'pg_class'::regclass LOOP
    IF EXISTS (SELECT 1 FROM pg_class WHERE oid = r.objid AND relpersistence = 'u') THEN
      RAISE EXCEPTION 'unlogged tables and sequences are not allowed in transactions';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_sequence WHERE seqrelid = r.objid AND seqcache <> 1) THEN
      RAISE EXCEPTION 'sequences must use CACHE 1 in transactions';
    END IF;
  END LOOP;
  -- MAINTAIN lets another role REFRESH, REINDEX, CLUSTER or ANALYZE a table, which PostgreSQL
  -- runs as the table's owner without calling a function: sqlchain.caller() could not tell who
  -- started the owner's code (the expressions of its views and indexes). No other account has it.
  IF tg_tag IN ('GRANT', 'ALTER DEFAULT PRIVILEGES') AND (
       EXISTS (SELECT 1 FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a
                WHERE c.relnamespace IN (SELECT oid FROM pg_namespace
                                          WHERE nspname = 'schema_' || sqlchain_exec.sandbox_account())
                  AND a.privilege_type = 'MAINTAIN' AND a.grantee <> c.relowner)
    OR EXISTS (SELECT 1 FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
                WHERE d.defaclrole IN (SELECT oid FROM pg_roles
                                        WHERE rolname = 'role_' || sqlchain_exec.sandbox_account())
                  AND a.privilege_type = 'MAINTAIN' AND a.grantee <> d.defaclrole)) THEN
    RAISE EXCEPTION 'MAINTAIN cannot be granted in transactions: name the privileges instead of ALL';
  END IF;
  -- Identity and serial columns create their sequences as part of CREATE/ALTER TABLE.
  IF EXISTS (SELECT 1 FROM pg_event_trigger_ddl_commands() d
               JOIN pg_depend dep ON dep.refobjid = d.objid AND dep.refclassid = 'pg_class'::regclass
               JOIN pg_sequence s ON s.seqrelid = dep.objid
              WHERE d.classid = 'pg_class'::regclass AND s.seqcache <> 1) THEN
    RAISE EXCEPTION 'sequences must use CACHE 1 in transactions';
  END IF;
  -- Columns of tables, materialized views and composite types (CREATE/ALTER TYPE report the type).
  SELECT c.relname, a.attname, format_type(a.atttypid, a.atttypmod) AS typ INTO r
    FROM pg_event_trigger_ddl_commands() d
    JOIN pg_class c ON c.oid = CASE d.classid
                                 WHEN 'pg_class'::regclass THEN d.objid
                                 WHEN 'pg_type'::regclass THEN (SELECT typrelid FROM pg_type WHERE oid = d.objid)
                               END
    JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
   WHERE c.relkind IN ('r', 'p', 'm', 'c', 'f') AND sqlchain_exec.holds_node_local(a.atttypid)
   LIMIT 1;
  IF FOUND THEN
    RAISE EXCEPTION 'column %.% is of type %: its values would differ between nodes', r.relname, r.attname, r.typ;
  END IF;
  -- Collations of what the commands made or changed: columns of relations and of composite
  -- types, the relations' indexes (EXCLUDE and key constraints add some), partition keys,
  -- domains and ranges.
  WITH cmd AS (SELECT classid, objid FROM pg_event_trigger_ddl_commands()),
  rels AS (
    SELECT objid AS rel FROM cmd WHERE classid = 'pg_class'::regclass
    UNION SELECT t.typrelid FROM cmd JOIN pg_type t ON t.oid = cmd.objid
     WHERE cmd.classid = 'pg_type'::regclass AND t.typrelid <> 0
    UNION SELECT i.indexrelid FROM cmd JOIN pg_index i ON i.indrelid = cmd.objid
     WHERE cmd.classid = 'pg_class'::regclass),
  colls AS (
    SELECT format('column %s.%s', a.attrelid::regclass, a.attname) AS what, a.attcollation AS coll
      FROM rels JOIN pg_attribute a ON a.attrelid = rels.rel AND a.attnum > 0 AND NOT a.attisdropped
    UNION ALL
    SELECT format('the partition key of %s', p.partrelid::regclass), unnest(p.partcollation::oid[])
      FROM rels JOIN pg_partitioned_table p ON p.partrelid = rels.rel
    UNION ALL
    SELECT format('type %s', t.oid::regtype), t.typcollation
      FROM cmd JOIN pg_type t ON t.oid = cmd.objid WHERE cmd.classid = 'pg_type'::regclass
    UNION ALL
    SELECT format('range type %s', g.rngtypid::regtype), g.rngcollation
      FROM cmd JOIN pg_range g ON g.rngtypid = cmd.objid WHERE cmd.classid = 'pg_type'::regclass)
  SELECT what, coll::regcollation AS coll INTO r
    FROM colls WHERE coll <> 0 AND NOT sqlchain_exec.portable_collation(coll)
   LIMIT 1;
  IF FOUND THEN
    RAISE EXCEPTION '% uses collation %: its order and case rules depend on the machine', r.what, r.coll;
  END IF;
END
$$;

REVOKE EXECUTE ON FUNCTION sqlchain.ddl_guard_start(), sqlchain.ddl_guard_end() FROM PUBLIC;
CREATE EVENT TRIGGER sqlchain_ddl_guard_start ON ddl_command_start
  EXECUTE FUNCTION sqlchain.ddl_guard_start();
CREATE EVENT TRIGGER sqlchain_ddl_guard_end ON ddl_command_end
  EXECUTE FUNCTION sqlchain.ddl_guard_end();
