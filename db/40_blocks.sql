-- SQLChain node schema, part 4: blocks, mining, import, genesis, pruning.
--
-- Open proof of work (D4, docs/NETWORK.md): any node builds blocks and any miner mines them;
-- every node follows the chain with the most work it knows.
--
--   1. A node builds a template from its pool (build_block): the transactions it can apply on
--      top of its chain, then the coinbase (the block reward to the miner, server_fee_share_bp
--      of the block's fees to the node; the rest of the fees is burned). It seals the block:
--      expired accounts are deleted, account sizes and content hashes are recomputed, and the
--      header commits to the state hash of the database after the block (ledger_hash). All of it
--      is rolled back: the node signs the header (the API daemon holds the key) and keeps the
--      template for miners.
--   2. A miner finds a nonce such that pow_hash = sha256(block_hash || int8(nonce)) is below
--      2^256 / difficulty: `difficulty` is the expected number of hashes. It is retargeted every
--      retarget_blocks blocks (next_difficulty).
--   3. Every node, the builder included, applies the mined block with import_block(): it
--      replays the entries, seals the block itself and checks that every hash, the signature and
--      the proof of work match. The network daemon decides which blocks to import (fork choice,
--      sqlchaind/consensus.py).

-- Difficulty of block p_height (Bitcoin-style retargeting). It stays the same for
-- retarget_blocks blocks. At every multiple of retarget_blocks it is scaled by how long the last
-- retarget_blocks blocks took against block_rate_ms each:
--   new = old × expected / span,   span = ts(h−1) − ts(h−1−N),   expected = N × block_rate_ms
-- at most 4× up or down, within [min_difficulty, max_difficulty]. Block 0 (whose timestamp is
-- the genesis document's) is left out of the first span. Integer arithmetic only: every node
-- gets the same number.
CREATE FUNCTION sqlchain.next_difficulty(p_height bigint) RETURNS bigint
LANGUAGE plpgsql STABLE SET search_path = pg_catalog AS $$
DECLARE
  n bigint := sqlchain.cfg('retarget_blocks');
  d bigint;
  first bigint;
  span numeric;
  expected numeric;
  nd numeric;
BEGIN
  IF p_height <= 1 THEN
    RETURN sqlchain.cfg('initial_difficulty');
  END IF;
  SELECT difficulty INTO d FROM sqlchain.blocks WHERE height = p_height - 1;
  IF p_height % n <> 0 THEN
    RETURN d;
  END IF;
  first := greatest(1, p_height - 1 - n);
  IF first >= p_height - 1 THEN
    RETURN d;
  END IF;
  span := (SELECT ts FROM sqlchain.blocks WHERE height = p_height - 1)
        - (SELECT ts FROM sqlchain.blocks WHERE height = first);
  expected := (p_height - 1 - first) * sqlchain.cfg('block_rate_ms');
  IF span * 4 < expected THEN
    nd := d::numeric * 4;
  ELSIF span > expected * 4 THEN
    nd := div(d::numeric, 4);
  ELSE
    nd := div(d::numeric * expected, span);
  END IF;
  RETURN greatest(sqlchain.cfg('min_difficulty'), least(sqlchain.cfg('max_difficulty'), nd))::bigint;
END
$$;

-- Coinbase of the open block, its last entries: 0 = the block reward to the miner, 1 = the
-- server's share of the block's exec and transfer fees. Outputs of zero are left out.
CREATE FUNCTION sqlchain.coinbase_outputs(p_miner_pub bytea, p_server_pub bytea)
RETURNS TABLE (idx int, to_pub bytea, amount bigint)
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT 0, p_miner_pub, sqlchain.cfg('block_reward') WHERE sqlchain.cfg('block_reward') > 0
  UNION ALL
  SELECT 1, p_server_pub, share
    FROM (SELECT block_fees * sqlchain.cfg('server_fee_share_bp') / 10000 AS share
            FROM sqlchain.chain_state) f
   WHERE share > 0
  ORDER BY 1
$$;

CREATE FUNCTION sqlchain.apply_coinbase(p_idx int, p_miner_pub bytea, p_server_pub bytea, p_ts bigint)
RETURNS sqlchain.tx_log
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  o record;
  h bigint := sqlchain.block_height();
BEGIN
  SELECT * INTO o FROM sqlchain.coinbase_outputs(p_miner_pub, p_server_pub) WHERE idx = p_idx;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'block % has no coinbase output %', h, p_idx USING ERRCODE = 'SQ011';
  END IF;
  PERFORM sqlchain.credit(o.to_pub, o.amount);
  RETURN sqlchain.log_entry(p_ts, 'coinbase', NULL, p_idx, 0, h, NULL, NULL, o.to_pub, o.amount,
                            NULL, NULL,
                            sqlchain.unsigned_tx_hash('coinbase', h, p_idx, o.to_pub, o.amount, NULL),
                            'ok', NULL);
END
$$;

-- Rows written so far in this session, per account table and per catalog, as PostgreSQL counts
-- them (pg_stat_get_xact_tuples_*: inserted, updated and deleted, also in subtransactions that
-- were rolled back). The counters keep the writes of transactions that ended in the last second
-- or so until they are reported, and those differ from node to node: a block takes this at its
-- start and sealing only counts what was written after (sqlchain.changed_accounts).
CREATE FUNCTION sqlchain.write_counts() RETURNS jsonb
LANGUAGE sql VOLATILE SET search_path = pg_catalog AS $$
  SELECT coalesce(jsonb_object_agg(c.oid::text, w.n), '{}')
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace,
         LATERAL (SELECT pg_stat_get_xact_tuples_inserted(c.oid) + pg_stat_get_xact_tuples_updated(c.oid)
                         + pg_stat_get_xact_tuples_deleted(c.oid) AS n) w
   WHERE c.relkind IN ('r', 'm') AND (n.nspname LIKE 'schema\_%' OR n.nspname = 'pg_catalog')
     AND w.n > 0
$$;

-- Node-local, for GET /events: the account tables written since p_counts (write_counts() at the
-- start of block p_height), as 'schema_<id>.<table>'. Not part of consensus.
CREATE FUNCTION sqlchain.note_block_tables(p_height bigint, p_pow_hash bytea, p_counts jsonb) RETURNS void
LANGUAGE sql SET search_path = pg_catalog AS $$
  INSERT INTO node.block_tables (height, pow_hash, tables)
  SELECT p_height, p_pow_hash, coalesce(array_agg(n.nspname || '.' || c.relname ORDER BY n.nspname, c.relname), '{}')
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
   WHERE c.relkind IN ('r', 'm') AND n.nspname LIKE 'schema\_%'
     AND pg_stat_get_xact_tuples_inserted(c.oid) + pg_stat_get_xact_tuples_updated(c.oid)
         + pg_stat_get_xact_tuples_deleted(c.oid) <> coalesce((p_counts ->> c.oid::text)::bigint, 0)
  ON CONFLICT (height) DO UPDATE SET pow_hash = excluded.pow_hash, tables = excluded.tables, noted_at = now();
  DELETE FROM node.block_tables WHERE height < p_height - 1000;
$$;

-- Accounts whose schema may have changed since a block was last sealed: those seal_block hashes
-- again, the others keep their storage_bytes and state_hash. p_counts is write_counts() at the
-- start of the block. PostgreSQL records what the block changed, whoever changed it:
--  * rows: the tables whose row counters moved since the block started;
--  * definitions and privileges: the rows the block wrote to any catalog (their xmin), and the
--    objects of other accounts that depend on them (pg_depend): their definitions print the
--    names (of tables, columns, functions, operators, collations, …), their rows the values
--    (enum labels, composite types). Rows hold no other reference to an object: columns of
--    oid, regclass and the like are refused (sqlchain.ddl_guard_end);
-- and sealing keeps the rest in sqlchain.account_marks:
--  * objects dropped or moved to another schema leave no catalog row behind, but lower the
--    number of objects in the schema (a new object in their place has a new row);
--  * nextval() and setval() write no row: sequence positions are compared with the last seal's.
-- Every input is the same on every node that runs the block, so every node lists the same
-- accounts. Listing one that did not change only costs its hash; missing one would leave a
-- state hash that no longer matches the contents (the same on every node) until the account
-- changes again. Every block also hashes 1/1024 of the accounts in turn, so that would not last.
CREATE FUNCTION sqlchain.changed_accounts(p_height bigint, p_counts jsonb) RETURNS SETOF bigint
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  written oid[];                            -- catalogs the block wrote to
  seeds text;
BEGIN
  IF NOT current_setting('track_counts')::boolean THEN
    RETURN QUERY SELECT id FROM sqlchain.ledger;       -- no counters: every account
    RETURN;
  END IF;

  -- Rows.
  RETURN QUERY
    SELECT sqlchain.name_account(n.nspname, 'schema')
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE c.relkind IN ('r', 'm') AND n.nspname LIKE 'schema\_%'
       AND pg_stat_get_xact_tuples_inserted(c.oid) + pg_stat_get_xact_tuples_updated(c.oid)
           + pg_stat_get_xact_tuples_deleted(c.oid) <> coalesce((p_counts ->> c.oid::text)::bigint, 0);

  SELECT coalesce(array_agg(c.oid), '{}') INTO written
    FROM pg_class c
   WHERE c.relnamespace = 'pg_catalog'::regnamespace AND c.relkind = 'r'
     AND pg_stat_get_xact_tuples_inserted(c.oid) + pg_stat_get_xact_tuples_updated(c.oid)
         + pg_stat_get_xact_tuples_deleted(c.oid) <> coalesce((p_counts ->> c.oid::text)::bigint, 0);

  -- Definitions and privileges: the objects whose catalog rows the block wrote, then whatever
  -- depends on them. A catalog row stands for its object: its oid, or for the catalogs that
  -- describe part of an object, the object (an attribute its table, an enum label its type…).
  -- Shared catalogs (roles, databases) hold nothing of a schema; pg_namespace is seen below.
  SELECT string_agg(format('SELECT %L::regclass::oid, %I FROM pg_catalog.%I WHERE age(xmin) <= 0',
                           coalesce(m.class, c.relname), coalesce(m.col, 'oid'), c.relname), ' UNION ')
    INTO seeds
    FROM pg_class c
    LEFT JOIN (VALUES ('pg_attribute', 'pg_class', 'attrelid'), ('pg_trigger', 'pg_class', 'tgrelid'),
                      ('pg_rewrite', 'pg_class', 'ev_class'), ('pg_attrdef', 'pg_class', 'adrelid'),
                      ('pg_policy', 'pg_class', 'polrelid'), ('pg_index', 'pg_class', 'indexrelid'),
                      ('pg_inherits', 'pg_class', 'inhrelid'), ('pg_sequence', 'pg_class', 'seqrelid'),
                      ('pg_partitioned_table', 'pg_class', 'partrelid'), ('pg_foreign_table', 'pg_class', 'ftrelid'),
                      ('pg_enum', 'pg_type', 'enumtypid'), ('pg_range', 'pg_type', 'rngtypid'),
                      ('pg_aggregate', 'pg_proc', 'aggfnoid'), ('pg_ts_config_map', 'pg_ts_config', 'mapcfg'),
                      ('pg_statistic_ext_data', 'pg_statistic_ext', 'stxoid'))
           AS m(cat, class, col) ON m.cat = c.relname
   WHERE c.oid = ANY (written) AND NOT c.relisshared AND c.relname <> 'pg_namespace'
     AND (m.cat IS NOT NULL
          OR EXISTS (SELECT FROM pg_attribute a WHERE a.attrelid = c.oid AND a.attname = 'oid'));
  IF seeds IS NOT NULL THEN
    RETURN QUERY EXECUTE format($q$
      WITH RECURSIVE objs(classid, objid) AS (
          %s
        UNION
        SELECT x.classid, x.objid
          FROM objs o, LATERAL (
                 SELECT d.classid, d.objid FROM pg_depend d
                  WHERE d.refclassid = o.classid AND d.refobjid = o.objid
                 UNION ALL           -- a table's row type, which columns of other tables use
                 SELECT 'pg_type'::regclass::oid, c.reltype FROM pg_class c
                  WHERE o.classid = 'pg_class'::regclass AND c.oid = o.objid AND c.reltype <> 0) x
      )
      SELECT sqlchain.name_account(n.nspname, 'schema')
        FROM objs o
        JOIN pg_namespace n ON n.oid = CASE o.classid
          WHEN 'pg_class'::regclass THEN (SELECT relnamespace FROM pg_class WHERE oid = o.objid)
          WHEN 'pg_type'::regclass THEN (SELECT typnamespace FROM pg_type WHERE oid = o.objid)
          WHEN 'pg_proc'::regclass THEN (SELECT pronamespace FROM pg_proc WHERE oid = o.objid)
          WHEN 'pg_constraint'::regclass THEN (SELECT connamespace FROM pg_constraint WHERE oid = o.objid)
          WHEN 'pg_operator'::regclass THEN (SELECT oprnamespace FROM pg_operator WHERE oid = o.objid)
          WHEN 'pg_collation'::regclass THEN (SELECT collnamespace FROM pg_collation WHERE oid = o.objid)
          WHEN 'pg_conversion'::regclass THEN (SELECT connamespace FROM pg_conversion WHERE oid = o.objid)
          WHEN 'pg_opclass'::regclass THEN (SELECT opcnamespace FROM pg_opclass WHERE oid = o.objid)
          WHEN 'pg_opfamily'::regclass THEN (SELECT opfnamespace FROM pg_opfamily WHERE oid = o.objid)
          WHEN 'pg_statistic_ext'::regclass THEN (SELECT stxnamespace FROM pg_statistic_ext WHERE oid = o.objid)
          WHEN 'pg_ts_config'::regclass THEN (SELECT cfgnamespace FROM pg_ts_config WHERE oid = o.objid)
          WHEN 'pg_ts_dict'::regclass THEN (SELECT dictnamespace FROM pg_ts_dict WHERE oid = o.objid)
          WHEN 'pg_ts_parser'::regclass THEN (SELECT prsnamespace FROM pg_ts_parser WHERE oid = o.objid)
          WHEN 'pg_ts_template'::regclass THEN (SELECT tmplnamespace FROM pg_ts_template WHERE oid = o.objid)
          WHEN 'pg_rewrite'::regclass THEN
            (SELECT c.relnamespace FROM pg_rewrite r JOIN pg_class c ON c.oid = r.ev_class WHERE r.oid = o.objid)
          WHEN 'pg_trigger'::regclass THEN
            (SELECT c.relnamespace FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid WHERE t.oid = o.objid)
          WHEN 'pg_attrdef'::regclass THEN
            (SELECT c.relnamespace FROM pg_attrdef a JOIN pg_class c ON c.oid = a.adrelid WHERE a.oid = o.objid)
          WHEN 'pg_policy'::regclass THEN
            (SELECT c.relnamespace FROM pg_policy p JOIN pg_class c ON c.oid = p.polrelid WHERE p.oid = o.objid)
          END                        -- objects outside schemas (casts, languages, …): none
       WHERE n.nspname LIKE 'schema\_%%'
    $q$, seeds);
  END IF;
  -- Schema privileges, and new accounts.
  IF 'pg_namespace'::regclass = ANY (written) THEN
    RETURN QUERY
      SELECT sqlchain.name_account(nspname, 'schema') FROM pg_namespace
       WHERE age(xmin) <= 0 AND nspname LIKE 'schema\_%';
  END IF;

  -- Objects dropped or moved away: the number of objects in each schema.
  IF written && '{pg_class, pg_constraint, pg_trigger, pg_proc, pg_type}'::regclass[]::oid[] THEN
    RETURN QUERY
      WITH counted AS (
        SELECT sqlchain.name_account(n.nspname, 'schema') AS acc_id, count(*) AS objects
          FROM (SELECT relnamespace AS ns FROM pg_class
                UNION ALL SELECT connamespace FROM pg_constraint
                UNION ALL SELECT c.relnamespace FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid
                UNION ALL SELECT pronamespace FROM pg_proc
                UNION ALL SELECT typnamespace FROM pg_type) o
          JOIN pg_namespace n ON n.oid = o.ns
         WHERE n.nspname LIKE 'schema\_%'
         GROUP BY 1
      ), changed AS (
        SELECT coalesce(c.acc_id, m.acc_id) AS acc_id, coalesce(c.objects, 0) AS objects
          FROM counted c FULL JOIN sqlchain.account_marks m ON m.acc_id = c.acc_id
         WHERE coalesce(c.objects, 0) <> coalesce(m.objects, 0)
      ), noted AS (
        INSERT INTO sqlchain.account_marks AS m (acc_id, objects) SELECT acc_id, objects FROM changed
        ON CONFLICT (acc_id) DO UPDATE SET objects = excluded.objects
      )
      SELECT acc_id FROM changed;
  END IF;

  -- Sequence positions.
  RETURN QUERY
    WITH now AS (
      SELECT sqlchain.name_account(n.nspname, 'schema') AS acc_id,
             sha256(convert_to(string_agg(c.relname || ' ' || s.last_value || ' ' || s.is_called, ','
                                          ORDER BY c.relname COLLATE "C"), 'UTF8')) AS sequences
        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace,
             pg_get_sequence_data(c.oid) s
       WHERE c.relkind = 'S' AND n.nspname LIKE 'schema\_%'
       GROUP BY 1
    ), changed AS (
      SELECT coalesce(w.acc_id, m.acc_id) AS acc_id, w.sequences
        FROM now w FULL JOIN (SELECT * FROM sqlchain.account_marks WHERE sequences IS NOT NULL) m
          ON m.acc_id = w.acc_id
       WHERE w.sequences IS DISTINCT FROM m.sequences
    ), noted AS (
      INSERT INTO sqlchain.account_marks AS m (acc_id, sequences) SELECT acc_id, sequences FROM changed
      ON CONFLICT (acc_id) DO UPDATE SET sequences = excluded.sequences
    )
    SELECT acc_id FROM changed;

  -- And 1/1024 of the accounts, in turn.
  RETURN QUERY SELECT id FROM sqlchain.ledger WHERE id % 1024 = p_height % 1024;
END
$$;

-- Seal the open block. Shared by templates, imports and genesis, so all compute the same.
-- p_counts: sqlchain.write_counts() when the block started.
CREATE FUNCTION sqlchain.seal_block(p_ts bigint, p_difficulty bigint, p_server_pub bytea, p_miner_pub bytea,
                                    p_counts jsonb)
RETURNS sqlchain.blocks
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  st sqlchain.chain_state;
  prev sqlchain.blocks;
  b sqlchain.blocks;
  a record;
  s record;
BEGIN
  SELECT * INTO st FROM sqlchain.chain_state FOR UPDATE;
  b.height := st.open_height;
  IF b.height = 0 THEN
    b.prev_hash := sqlchain.zero_hash();
    b.chain_work := 0;
  ELSE
    SELECT * INTO prev FROM sqlchain.blocks WHERE height = b.height - 1;
    IF prev.pow_hash IS NULL THEN
      RAISE EXCEPTION 'block % is not mined yet', b.height - 1 USING ERRCODE = 'SQ010';
    END IF;
    IF p_ts <= prev.ts THEN
      RAISE EXCEPTION 'block % timestamp % is not after the previous block (%)', b.height, p_ts, prev.ts
        USING ERRCODE = 'SQ011';
    END IF;
    b.prev_hash := prev.pow_hash;
    b.chain_work := prev.chain_work;
  END IF;
  IF p_ts < st.last_ts THEN
    RAISE EXCEPTION 'block % timestamp % is before its last entry (%)', b.height, p_ts, st.last_ts
      USING ERRCODE = 'SQ011';
  END IF;

  -- Accounts that cannot pay the rent for this block are deleted, with everything they own.
  FOR a IN SELECT id FROM sqlchain.ledger WHERE expires_at < b.height ORDER BY id LOOP
    PERFORM sqlchain.delete_account(a.id);
  END LOOP;
  -- Account sizes and contents: where they changed, rent up to this block is charged at the old
  -- rate and the new rate applies from the next block.
  FOR a IN SELECT id, storage_bytes, state_hash FROM sqlchain.ledger
            WHERE id IN (SELECT sqlchain.changed_accounts(b.height, p_counts)) ORDER BY id LOOP
    s := sqlchain.account_state(a.id);
    IF s.bytes <> a.storage_bytes OR s.hash <> a.state_hash THEN
      PERFORM sqlchain.settle_rent(a.id, b.height);
      UPDATE sqlchain.ledger
         SET storage_bytes = s.bytes, rent_per_block = sqlchain.rent_for(s.bytes), state_hash = s.hash
       WHERE id = a.id;
    END IF;
  END LOOP;

  b.tx_root := st.block_root;
  b.ledger_hash := sqlchain.ledger_hash();
  b.ts := p_ts;
  b.difficulty := p_difficulty;
  b.server_pub := p_server_pub;
  b.miner_pub := p_miner_pub;
  b.chain_work := b.chain_work + sqlchain.block_work(p_difficulty);
  SELECT count(*) INTO b.n_entries FROM sqlchain.tx_log WHERE height = b.height;
  b.block_hash := sqlchain.block_hash(b.height, b.prev_hash, b.tx_root, b.ledger_hash, b.ts,
                                      b.difficulty, b.server_pub, b.miner_pub);
  INSERT INTO sqlchain.blocks VALUES (b.*);
  UPDATE sqlchain.chain_state
     SET open_height = b.height + 1, block_root = sqlchain.zero_hash(), last_ts = p_ts, block_fees = 0;
  RETURN b;
END
$$;

CREATE FUNCTION sqlchain.tip() RETURNS sqlchain.blocks
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT b.* FROM sqlchain.blocks b, sqlchain.chain_state s WHERE b.height = s.open_height - 1
$$;

-- Building blocks ------------------------------------------------------------------------------

-- Build the next block on this node's chain from its pool, for p_miner_pub, signed later by
-- p_server_pub (this node's key). Nothing is kept: returns
--   {"header": {...without server_sig, nonce, pow_hash}, "entries": [...],
--    "results": {tx_hash: {"status", "error", "result"}}, "dropped": n}
-- Pooled transactions that can never apply are dropped from the pool; those that may apply
-- later (an earlier nonce or the account itself still missing, not enough credits yet) stay.
CREATE FUNCTION sqlchain.build_block(p_server_pub text, p_miner_pub text, p_max_entries int DEFAULT 500)
RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  server bytea;
  miner bytea;
  st sqlchain.chain_state;
  seqs jsonb;
  counts jsonb;
  v_ts bigint;
  r record;
  o record;
  res jsonb;
  results jsonb := '{}';
  done bytea[] := '{}';
  dropped bytea[] := '{}';
  n int := 0;
  progress boolean;
  b sqlchain.blocks;
  out jsonb;
BEGIN
  PERFORM sqlchain.entry_guard();
  BEGIN
    server := sqlchain.hex(p_server_pub);
    miner := sqlchain.hex(p_miner_pub);
  EXCEPTION WHEN data_exception THEN
    NULL;
  END;
  IF NOT sqlchain.valid_pub(server) OR NOT sqlchain.valid_pub(miner) THEN
    RAISE EXCEPTION 'server and miner keys must be 33-byte compressed public keys (hex)'
      USING ERRCODE = 'SQ010';
  END IF;
  PERFORM sqlchain.chain_lock();
  SELECT * INTO st FROM sqlchain.chain_state;
  IF st.chain_id IS NULL THEN
    RAISE EXCEPTION 'this node has no genesis block' USING ERRCODE = 'SQ008';
  END IF;
  v_ts := greatest(sqlchain.now_ms(), st.last_ts, (sqlchain.tip()).ts + 1);
  counts := sqlchain.write_counts();
  seqs := sqlchain.sequence_state();
  BEGIN
    -- Several passes: a transaction can make another one valid (a transfer creates the account
    -- that sends the next one).
    LOOP
      progress := false;
      FOR r IN SELECT tx_hash, tx FROM node.mempool
                WHERE NOT tx_hash = ANY (done) AND NOT tx_hash = ANY (dropped)
                ORDER BY acc_id, kind = 'query', nonce, received_at
      LOOP
        EXIT WHEN n >= p_max_entries;
        BEGIN
          res := sqlchain.apply_tx(sqlchain.parse_tx(r.tx), v_ts, NULL);
          results := results || jsonb_build_object(sqlchain.to_hex(r.tx_hash),
                                                   res - 'seq' - 'height' - 'tx_hash');
          done := done || r.tx_hash;
          n := n + 1;
          progress := true;
        EXCEPTION
          WHEN SQLSTATE 'SQ003' OR SQLSTATE 'SQ005' OR SQLSTATE 'SQ007' THEN
            NULL;                                   -- not yet
          WHEN others THEN
            dropped := dropped || r.tx_hash;        -- never: stale, bad, timed out
        END;
      END LOOP;
      EXIT WHEN NOT progress OR n >= p_max_entries;
    END LOOP;
    FOR o IN SELECT idx FROM sqlchain.coinbase_outputs(miner, server) LOOP
      PERFORM sqlchain.apply_coinbase(o.idx, miner, server, v_ts);
    END LOOP;
    b := sqlchain.seal_block(v_ts, sqlchain.next_difficulty(st.open_height), server, miner, counts);
    out := jsonb_build_object(
      'header', sqlchain.block_json(b),
      'entries', coalesce((SELECT jsonb_agg(sqlchain.entry_json(l) ORDER BY l.seq)
                             FROM sqlchain.tx_log l WHERE l.height = b.height), '[]'::jsonb),
      'results', results);
    RAISE SQLSTATE 'SQ098';
  EXCEPTION
    WHEN SQLSTATE 'SQ098' THEN
      NULL;                                         -- rolled back: only `out` remains
    WHEN others THEN
      PERFORM sqlchain.restore_sequences(seqs);
      RAISE;
  END;
  PERFORM sqlchain.restore_sequences(seqs);
  DELETE FROM node.mempool WHERE tx_hash = ANY (dropped);
  RETURN out || jsonb_build_object('dropped', cardinality(dropped));
END
$$;

-- Export and import ----------------------------------------------------------------------------

-- A block of this node's chain with all its entries: {"header": {...}, "entries": [...]}.
CREATE FUNCTION sqlchain.block_export(p_height bigint) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  b sqlchain.blocks;
BEGIN
  SELECT * INTO b FROM sqlchain.blocks WHERE height = p_height AND pow_hash IS NOT NULL;
  IF NOT FOUND THEN
    RETURN NULL;
  END IF;
  IF EXISTS (SELECT 1 FROM sqlchain.tx_log WHERE height = p_height
                AND kind IN ('exec', 'query', 'transfer') AND signature IS NULL) THEN
    RAISE EXCEPTION 'block % is pruned on this node', p_height USING ERRCODE = 'SQ008';
  END IF;
  RETURN jsonb_build_object(
    'header', sqlchain.block_json(b),
    'entries', coalesce((SELECT jsonb_agg(sqlchain.entry_json(l) ORDER BY l.seq)
                           FROM sqlchain.tx_log l WHERE l.height = p_height), '[]'::jsonb));
END
$$;

CREATE FUNCTION sqlchain.replay_entry(e jsonb, p_miner_pub bytea, p_server_pub bytea) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  st sqlchain.chain_state;
  k sqlchain.tx_kind;
  got sqlchain.tx_log;
BEGIN
  SELECT * INTO st FROM sqlchain.chain_state;
  IF (e ->> 'seq')::bigint IS DISTINCT FROM st.last_seq + 1
     OR (e ->> 'height')::bigint IS DISTINCT FROM st.open_height THEN
    RAISE EXCEPTION 'expected entry % of block %, got entry % of block %', st.last_seq + 1,
      st.open_height, e ->> 'seq', e ->> 'height' USING ERRCODE = 'SQ011';
  END IF;
  k := (e ->> 'kind')::sqlchain.tx_kind;
  BEGIN
    IF k IN ('exec', 'query', 'transfer') THEN
      PERFORM sqlchain.apply_tx(sqlchain.parse_tx(e), (e ->> 'ts')::bigint, e);
    ELSIF k = 'coinbase' THEN
      PERFORM sqlchain.apply_coinbase((e ->> 'nonce')::int, p_miner_pub, p_server_pub,
                                      (e ->> 'ts')::bigint);
    ELSE
      RAISE EXCEPTION 'unexpected % entry', k USING ERRCODE = 'SQ011';
    END IF;
  EXCEPTION WHEN others THEN
    RAISE EXCEPTION 'entry % (%) rejected: %', e ->> 'seq', k, SQLERRM USING ERRCODE = 'SQ011';
  END;
  -- The whole entry as logged here, not only its hash: a block says nothing it did not do.
  SELECT * INTO got FROM sqlchain.tx_log WHERE seq = st.last_seq + 1;
  IF sqlchain.entry_json(got) IS DISTINCT FROM e THEN
    RAISE EXCEPTION 'entry % differs: % here, % in the block', e ->> 'seq',
      sqlchain.entry_json(got), e USING ERRCODE = 'SQ011';
  END IF;
END
$$;

-- Any node: apply a mined block (the output of block_export) on top of this node's chain.
-- Everything is checked; on any difference nothing is applied and SQ011 is raised. A block
-- that does not extend this node's tip raises SQ012 (fork choice handles those). A block dated
-- more than max_future_ms ahead of this node's clock raises SQ014: not invalid, only too early
-- (a builder could otherwise date blocks in the future to lower the next difficulty).
CREATE FUNCTION sqlchain.import_block(p_block jsonb) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  hd jsonb := p_block -> 'header';
  h bigint;
  tip sqlchain.blocks;
  e jsonb;
  b sqlchain.blocks;
  v_ts bigint;
  d bigint;
  server bytea;
  miner bytea;
  v_nonce bigint;
  sig bytea;
  pow bytea;
  cb int[] := '{}';
  seqs jsonb;
  counts jsonb;
BEGIN
  PERFORM sqlchain.entry_guard();
  PERFORM sqlchain.chain_lock();
  BEGIN
    v_ts := (hd ->> 'ts')::bigint;
    d := (hd ->> 'difficulty')::bigint;
    v_nonce := (hd ->> 'nonce')::bigint;
    server := sqlchain.hex(hd ->> 'server_pub');
    miner := sqlchain.hex(hd ->> 'miner_pub');
    sig := sqlchain.hex(hd ->> 'server_sig');
  EXCEPTION WHEN data_exception THEN
    RAISE EXCEPTION 'malformed block header: %', SQLERRM USING ERRCODE = 'SQ011';
  END;
  h := sqlchain.block_height();
  tip := sqlchain.tip();
  IF (hd ->> 'height')::bigint IS DISTINCT FROM h
     OR sqlchain.hex(hd ->> 'prev_hash') IS DISTINCT FROM tip.pow_hash THEN
    RAISE EXCEPTION 'block % (on %) does not extend this node''s tip %:%', hd ->> 'height',
      hd ->> 'prev_hash', h - 1, sqlchain.to_hex(tip.pow_hash) USING ERRCODE = 'SQ012';
  END IF;
  IF NOT sqlchain.valid_pub(server) OR NOT sqlchain.valid_pub(miner) OR v_ts IS NULL OR d IS NULL
     OR v_nonce IS NULL THEN
    RAISE EXCEPTION 'block %: incomplete header', h USING ERRCODE = 'SQ011';
  END IF;
  -- Cheap checks first: the header's hash, its proof of work and its signature.
  IF sqlchain.block_hash(h, tip.pow_hash, sqlchain.hex(hd ->> 'tx_root'), sqlchain.hex(hd ->> 'ledger_hash'),
                         v_ts, d, server, miner) IS DISTINCT FROM sqlchain.hex(hd ->> 'block_hash') THEN
    RAISE EXCEPTION 'block %: block_hash does not match the header', h USING ERRCODE = 'SQ011';
  END IF;
  pow := sqlchain.pow_hash(sqlchain.hex(hd ->> 'block_hash'), v_nonce);
  IF pow IS DISTINCT FROM sqlchain.hex(hd ->> 'pow_hash') OR NOT sqlchain.meets_difficulty(pow, d) THEN
    RAISE EXCEPTION 'block %: invalid proof of work', h USING ERRCODE = 'SQ011';
  END IF;
  IF sig IS NULL OR NOT sqlchain.verify_signature(server,
                                                  sqlchain.seal_message(sqlchain.hex(hd ->> 'block_hash')), sig) THEN
    RAISE EXCEPTION 'block %: not signed by its server %', h, hd ->> 'server_pub' USING ERRCODE = 'SQ011';
  END IF;
  IF d IS DISTINCT FROM sqlchain.next_difficulty(h) THEN
    RAISE EXCEPTION 'block %: difficulty % should be %', h, d, sqlchain.next_difficulty(h)
      USING ERRCODE = 'SQ011';
  END IF;
  IF v_ts <= tip.ts THEN
    RAISE EXCEPTION 'block %: timestamp % is not after the previous block (%)', h, v_ts, tip.ts
      USING ERRCODE = 'SQ011';
  END IF;
  IF v_ts > sqlchain.now_ms() + sqlchain.cfg('max_future_ms') THEN
    RAISE EXCEPTION 'block %: dated % s ahead of this node''s clock (at most % s)', h,
      round((v_ts - sqlchain.now_ms()) / 1000.0, 1), sqlchain.cfg('max_future_ms') / 1000.0
      USING ERRCODE = 'SQ014';
  END IF;

  -- A rejected block is rolled back, but sequence positions are not: they are put back, or this
  -- node would number rows differently from the others in the next blocks.
  counts := sqlchain.write_counts();
  seqs := sqlchain.sequence_state();
  BEGIN
    FOR e IN SELECT value FROM jsonb_array_elements(p_block -> 'entries') ORDER BY (value ->> 'seq')::bigint
    LOOP
      IF e ->> 'kind' = 'coinbase' THEN
        cb := cb || (e ->> 'nonce')::int;
      ELSIF cardinality(cb) > 0 THEN
        RAISE EXCEPTION 'block %: transactions after the coinbase', h USING ERRCODE = 'SQ011';
      END IF;
      PERFORM sqlchain.replay_entry(e, miner, server);
    END LOOP;
    IF cb IS DISTINCT FROM ARRAY(SELECT idx FROM sqlchain.coinbase_outputs(miner, server)) THEN
      RAISE EXCEPTION 'block %: the coinbase must be outputs % (has %)', h,
        ARRAY(SELECT idx FROM sqlchain.coinbase_outputs(miner, server)), cb USING ERRCODE = 'SQ011';
    END IF;
    b := sqlchain.seal_block(v_ts, d, server, miner, counts);
    IF b.n_entries IS DISTINCT FROM (hd ->> 'n_entries')::int
       OR b.tx_root IS DISTINCT FROM sqlchain.hex(hd ->> 'tx_root') THEN
      RAISE EXCEPTION 'block %: entries differ (tx_root % here, % in the block)', h,
        sqlchain.to_hex(b.tx_root), hd ->> 'tx_root' USING ERRCODE = 'SQ011';
    END IF;
    IF b.ledger_hash IS DISTINCT FROM sqlchain.hex(hd ->> 'ledger_hash') THEN
      RAISE EXCEPTION 'block %: state differs (ledger_hash % here, % in the block)', h,
        sqlchain.to_hex(b.ledger_hash), hd ->> 'ledger_hash' USING ERRCODE = 'SQ011';
    END IF;
    IF b.block_hash IS DISTINCT FROM sqlchain.hex(hd ->> 'block_hash') THEN
      RAISE EXCEPTION 'block %: header differs (block_hash % here, % in the block)', h,
        sqlchain.to_hex(b.block_hash), hd ->> 'block_hash' USING ERRCODE = 'SQ011';
    END IF;
    UPDATE sqlchain.blocks SET server_sig = sig, nonce = v_nonce, pow_hash = pow WHERE height = h
    RETURNING * INTO b;
    IF sqlchain.block_json(b) IS DISTINCT FROM hd THEN
      RAISE EXCEPTION 'block %: header differs: % here, % in the block', h, sqlchain.block_json(b), hd
        USING ERRCODE = 'SQ011';
    END IF;
    PERFORM sqlchain.note_block_tables(h, pow, counts);
  EXCEPTION WHEN others THEN
    PERFORM sqlchain.restore_sequences(seqs);
    RAISE;
  END;
  PERFORM sqlchain.pool_prune();
  RETURN jsonb_build_object('height', h, 'entries', b.n_entries,
                            'ledger_hash', sqlchain.to_hex(b.ledger_hash),
                            'pow_hash', sqlchain.to_hex(pow), 'chain_work', b.chain_work);
END
$$;

-- Pruning (D8): drop the SQL and signatures of entries more than p_keep_blocks blocks old.
-- Headers and entry hashes stay, so the chain can still be verified; a pruned node cannot
-- serve those blocks to nodes that sync from scratch. Blocks after the final checkpoint
-- (final_height) and the last confirmations + 1 blocks are always kept: a checkpoint restore
-- replays them. The node setting pruned_below remembers where the last call stopped, so a call
-- only visits the blocks that became old enough since (the network daemon calls it every 10 s).
-- A reorganisation swaps in a copy of the unpruned checkpoint and clears it (checkpoint.py).
CREATE FUNCTION sqlchain.prune(p_keep_blocks bigint) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  n bigint;
  keep bigint := greatest(p_keep_blocks, sqlchain.cfg('confirmations') + 1,
                          sqlchain.block_height() - sqlchain.node_setting('final_height')::bigint);
  below bigint := sqlchain.block_height() - keep;
  done bigint := coalesce(sqlchain.node_setting('pruned_below')::bigint, 0);
BEGIN
  PERFORM sqlchain.entry_guard();
  IF below <= done THEN
    RETURN 0;
  END IF;
  UPDATE sqlchain.tx_log SET payload = NULL, signature = NULL
   WHERE height >= done AND height < below
     AND kind IN ('exec', 'query', 'transfer') AND signature IS NOT NULL;
  GET DIAGNOSTICS n = ROW_COUNT;
  PERFORM sqlchain.configure_node(jsonb_build_object('pruned_below', below::text));
  RETURN n;
END
$$;

-- Status ---------------------------------------------------------------------------------------

CREATE FUNCTION sqlchain.status() RETURNS jsonb
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog AS $$
  SELECT jsonb_build_object(
    'chain_id', sqlchain.to_hex(s.chain_id),
    'node_pub', sqlchain.node_setting('node_pub'),
    'free_reads', sqlchain.node_setting('free_reads', 'off') = 'on',
    'height', t.height,
    'mined_height', t.height,
    'tip_hash', sqlchain.to_hex(t.pow_hash),
    'chain_work', t.chain_work,
    'difficulty', t.difficulty,
    'next_retarget', (s.open_height + (s.config ->> 'retarget_blocks')::bigint - 1)
                     / (s.config ->> 'retarget_blocks')::bigint * (s.config ->> 'retarget_blocks')::bigint,
    'final_height', sqlchain.node_setting('final_height')::bigint,
    'open_height', s.open_height,
    'last_seq', s.last_seq,
    'accounts', (SELECT count(*) FROM sqlchain.ledger),
    'pool', (SELECT count(*) FROM node.mempool),
    'config', s.config)
  FROM sqlchain.chain_state s LEFT JOIN sqlchain.blocks t ON t.height = s.open_height - 1
$$;

-- Genesis --------------------------------------------------------------------------------------

-- Create block 0 from a genesis document:
--   {"timestamp": <ms>, "config": {...consensus parameters...},
--    "allocations": [{"pub": "<hex>", "credits": <n>}, ...]}
-- Every node of a chain applies the same document and gets the same chain_id.
CREATE FUNCTION sqlchain.init_genesis(p_genesis jsonb) RETURNS text
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  c jsonb := p_genesis -> 'config';
  ts bigint := (p_genesis ->> 'timestamp')::bigint;
  k text;
  a jsonb;
  i int := 0;
  pub bytea;
  amt bigint;
  b sqlchain.blocks;
  pow bytea;
  counts jsonb := sqlchain.write_counts();
BEGIN
  IF EXISTS (SELECT 1 FROM sqlchain.chain_state) THEN
    RAISE EXCEPTION 'genesis was already applied';
  END IF;
  FOREACH k IN ARRAY ARRAY[
    'block_reward', 'server_fee_share_bp', 'confirmations', 'block_rate_ms', 'initial_difficulty',
    'min_difficulty', 'max_difficulty', 'retarget_blocks', 'max_future_ms', 'min_fee_exec', 'min_fee_query',
    'min_fee_transfer', 'fee_per_byte', 'rent_per_kib_block', 'account_overhead_bytes',
    'object_overhead_bytes', 'tx_timeout_ms', 'max_payload_bytes', 'max_result_rows', 'query_window']
  LOOP
    IF jsonb_typeof(c -> k) IS DISTINCT FROM 'number' OR (c ->> k)::numeric < 0 THEN
      RAISE EXCEPTION 'genesis config: % must be a non-negative number', k;
    END IF;
  END LOOP;
  IF (c ->> 'server_fee_share_bp')::numeric > 10000 THEN
    RAISE EXCEPTION 'genesis config: server_fee_share_bp is in basis points (at most 10000)';
  END IF;
  IF NOT ((c ->> 'min_difficulty')::numeric BETWEEN 1 AND (c ->> 'initial_difficulty')::numeric
          AND (c ->> 'initial_difficulty')::numeric <= (c ->> 'max_difficulty')::numeric
          AND (c ->> 'max_difficulty')::numeric < 2::numeric ^ 62) THEN
    RAISE EXCEPTION 'genesis config: difficulties (expected hashes per block) must satisfy '
                    '1 <= min_difficulty <= initial_difficulty <= max_difficulty < 2^62';
  END IF;
  IF (c ->> 'retarget_blocks')::numeric < 1 OR (c ->> 'block_rate_ms')::numeric < 1 THEN
    RAISE EXCEPTION 'genesis config: retarget_blocks and block_rate_ms must be at least 1';
  END IF;
  IF ts IS NULL THEN
    RAISE EXCEPTION 'genesis: timestamp (Unix ms) is required';
  END IF;

  INSERT INTO sqlchain.chain_state (config, open_height, last_seq, last_ts, block_root, next_account_id)
  VALUES (c, 0, 0, ts, sqlchain.zero_hash(), 1);
  PERFORM sqlchain.log_entry(ts, 'genesis', NULL, 0, 0, 0, NULL, NULL, NULL, NULL, c::text, NULL,
                             sqlchain.unsigned_tx_hash('genesis', 0, 0, sqlchain.zero_pub(), 0, c::text),
                             'ok', NULL);
  FOR a IN SELECT value FROM jsonb_array_elements(coalesce(p_genesis -> 'allocations', '[]')) LOOP
    i := i + 1;
    pub := sqlchain.hex(a ->> 'pub');
    amt := (a ->> 'credits')::bigint;
    PERFORM sqlchain.credit(pub, amt);
    PERFORM sqlchain.log_entry(ts, 'genesis', NULL, i, 0, 0, NULL, NULL, pub, amt, NULL, NULL,
                               sqlchain.unsigned_tx_hash('genesis', 0, i, pub, amt, NULL), 'ok', NULL);
  END LOOP;
  b := sqlchain.seal_block(ts, 0, sqlchain.zero_pub(), sqlchain.zero_pub(), counts);
  pow := sqlchain.pow_hash(b.block_hash, 0);
  UPDATE sqlchain.blocks SET nonce = 0, pow_hash = pow WHERE height = 0;
  UPDATE sqlchain.chain_state SET chain_id = pow;
  RETURN sqlchain.to_hex(pow);
END
$$;

-- The genesis document of this chain, rebuilt from block 0: for nodes that join, and for the
-- node's own checkpoint databases.
CREATE FUNCTION sqlchain.genesis_doc() RETURNS jsonb
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog AS $$
  SELECT jsonb_build_object(
    'timestamp', (SELECT ts FROM sqlchain.blocks WHERE height = 0),
    'config', (SELECT config FROM sqlchain.chain_state),
    'allocations', coalesce((SELECT jsonb_agg(jsonb_build_object('pub', sqlchain.to_hex(to_pub),
                                                                 'credits', amount) ORDER BY nonce)
                               FROM sqlchain.tx_log WHERE height = 0 AND kind = 'genesis' AND nonce > 0),
                            '[]'::jsonb))
$$;

-- Node settings (node_pub, free_reads, …), applied by the setup tool.
CREATE FUNCTION sqlchain.configure_node(p_settings jsonb) RETURNS void
LANGUAGE sql SET search_path = pg_catalog AS $$
  INSERT INTO node.settings (key, value)
  SELECT key, value FROM jsonb_each_text(p_settings)
  ON CONFLICT (key) DO UPDATE SET value = excluded.value
$$;
