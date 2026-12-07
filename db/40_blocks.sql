-- SQLChain node schema, part 4: blocks, mining, follower import, genesis, pruning.
--
-- Block lifecycle (producer):
--   1. Entries accumulate in the open block (chain_state.open_height).
--   2. get_block_template() seals it: expired accounts are deleted, account sizes and content
--      hashes are recomputed, the header is written; new entries go to the next block.
--   3. A miner finds a nonce such that
--        pow_hash = sha256(block_hash || ledger_hash || miner_pub || int8(nonce))
--      has at least `difficulty` leading zero bits, and calls submit_block().
--   4. submit_block() verifies it, stores it and logs the coinbase entries (in the next block).
-- Followers import mined blocks with import_block(): they replay the entries, seal the block
-- themselves with the producer's timestamp and difficulty, and check that every hash matches.

-- Difficulty for block p_height sealed at p_ts: one bit up if recent blocks came faster than
-- 2/3 of block_rate_ms, one bit down if slower than 3/2 of it.
CREATE FUNCTION sqlchain.next_difficulty(p_height bigint, p_ts bigint) RETURNS int
LANGUAGE plpgsql STABLE SET search_path = pg_catalog AS $$
DECLARE
  d int;
  w bigint;
  t0 bigint;
  avg_ms numeric;
  rate bigint := sqlchain.cfg('block_rate_ms');
BEGIN
  IF p_height <= 1 THEN
    RETURN sqlchain.cfg('initial_difficulty');
  END IF;
  SELECT difficulty INTO d FROM sqlchain.blocks WHERE height = p_height - 1;
  w := least(sqlchain.cfg('retarget_window'), p_height - 1);
  SELECT ts INTO t0 FROM sqlchain.blocks WHERE height = p_height - w;
  avg_ms := (p_ts - t0)::numeric / w;
  IF avg_ms * 3 < rate * 2 THEN
    d := d + 1;
  ELSIF avg_ms * 2 > rate * 3 THEN
    d := d - 1;
  END IF;
  RETURN greatest(sqlchain.cfg('min_difficulty'), least(sqlchain.cfg('max_difficulty'), d));
END
$$;

-- Seal the open block. Shared by the producer, followers and genesis, so all compute the same.
CREATE FUNCTION sqlchain.seal_block(p_ts bigint, p_difficulty int) RETURNS sqlchain.blocks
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
  FOR a IN SELECT id, storage_bytes, state_hash FROM sqlchain.ledger ORDER BY id LOOP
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
  SELECT count(*) INTO b.n_entries FROM sqlchain.tx_log WHERE height = b.height;
  b.block_hash := sqlchain.block_hash(b.height, b.prev_hash, b.tx_root, b.ts, b.difficulty);
  INSERT INTO sqlchain.blocks VALUES (b.*);
  UPDATE sqlchain.chain_state
     SET open_height = b.height + 1, block_root = sqlchain.zero_hash(), last_ts = p_ts;
  RETURN b;
END
$$;

-- Coinbase outputs of a mined block: 0 = the miner, 1 = the producer's share.
CREATE FUNCTION sqlchain.coinbase_outputs(p_height bigint)
RETURNS TABLE (idx int, to_pub bytea, amount bigint)
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  WITH r AS (
    SELECT b.miner_pub,
           sqlchain.cfg('block_reward') AS reward,
           sqlchain.cfg('block_reward') * sqlchain.cfg('producer_share_bp') / 10000 AS share,
           sqlchain.hex(s.config ->> 'producer_pub') AS producer
      FROM sqlchain.blocks b, sqlchain.chain_state s
     WHERE b.height = p_height AND b.pow_hash IS NOT NULL
  )
  SELECT 0, miner_pub, reward - share FROM r WHERE reward - share > 0
  UNION ALL
  SELECT 1, producer, share FROM r WHERE share > 0
$$;

CREATE FUNCTION sqlchain.apply_coinbase(p_height bigint, p_idx int, p_ts bigint) RETURNS sqlchain.tx_log
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  o record;
BEGIN
  SELECT * INTO o FROM sqlchain.coinbase_outputs(p_height) WHERE idx = p_idx;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'block % has no coinbase output %', p_height, p_idx USING ERRCODE = 'SQ011';
  END IF;
  PERFORM sqlchain.credit(o.to_pub, o.amount);
  RETURN sqlchain.log_entry(p_ts, 'coinbase', NULL, p_idx, 0, p_height, NULL, NULL, o.to_pub,
                            o.amount, NULL, NULL,
                            sqlchain.unsigned_tx_hash('coinbase', p_height, p_idx, o.to_pub, o.amount, NULL),
                            'ok', NULL);
END
$$;

-- Producer entry points ------------------------------------------------------------------------

-- The block to mine: the sealed, unmined block, sealing the open block first if needed.
CREATE FUNCTION sqlchain.get_block_template() RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  b sqlchain.blocks;
  st sqlchain.chain_state;
  v_ts bigint;
BEGIN
  PERFORM sqlchain.entry_guard('producer');
  PERFORM sqlchain.chain_lock();
  SELECT * INTO b FROM sqlchain.blocks WHERE pow_hash IS NULL;
  IF NOT FOUND THEN
    SELECT * INTO st FROM sqlchain.chain_state;
    IF st.chain_id IS NULL THEN
      RAISE EXCEPTION 'this node has no genesis block' USING ERRCODE = 'SQ008';
    END IF;
    v_ts := greatest(sqlchain.now_ms(), st.last_ts,
                   (SELECT ts + 1 FROM sqlchain.blocks WHERE height = st.open_height - 1));
    b := sqlchain.seal_block(v_ts, sqlchain.next_difficulty(st.open_height, v_ts));
  END IF;
  RETURN sqlchain.block_json(b);
END
$$;

-- Producer: store the producer's signature of the sealed block (the API daemon holds the key and
-- signs before handing the template to miners). Returns the template, now signed.
CREATE FUNCTION sqlchain.sign_block(p_height bigint, p_sig text) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  b sqlchain.blocks;
  sig bytea;
BEGIN
  PERFORM sqlchain.entry_guard('producer');
  PERFORM sqlchain.chain_lock();
  SELECT * INTO b FROM sqlchain.blocks WHERE height = p_height AND height > 0 FOR UPDATE;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'block % is not sealed', p_height USING ERRCODE = 'SQ010';
  END IF;
  IF b.producer_sig IS NOT NULL THEN
    RETURN sqlchain.block_json(b);
  END IF;
  BEGIN
    sig := sqlchain.hex(p_sig);
  EXCEPTION WHEN data_exception THEN
    sig := NULL;
  END;
  IF sig IS NULL OR NOT sqlchain.verify_signature(sqlchain.producer_pub(),
                                                  sqlchain.seal_message(b.block_hash, b.ledger_hash), sig) THEN
    RAISE EXCEPTION 'not a signature of block % by the producer key %', p_height,
      sqlchain.to_hex(sqlchain.producer_pub()) USING ERRCODE = 'SQ010';
  END IF;
  UPDATE sqlchain.blocks SET producer_sig = sig WHERE height = p_height RETURNING * INTO b;
  RETURN sqlchain.block_json(b);
END
$$;

-- Submit a proof of work for the sealed (and signed) block.
CREATE FUNCTION sqlchain.submit_block(p_height bigint, p_miner_pub text, p_nonce bigint) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  b sqlchain.blocks;
  pub bytea;
  pow bytea;
  o record;
  v_ts bigint;
BEGIN
  PERFORM sqlchain.entry_guard('producer');
  PERFORM sqlchain.chain_lock();
  BEGIN
    pub := sqlchain.hex(p_miner_pub);
  EXCEPTION WHEN data_exception THEN
    pub := NULL;
  END;
  IF NOT sqlchain.valid_pub(pub) THEN
    RAISE EXCEPTION 'miner_pub must be a 33-byte compressed public key' USING ERRCODE = 'SQ010';
  END IF;
  SELECT * INTO b FROM sqlchain.blocks WHERE height = p_height FOR UPDATE;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'block % is not sealed', p_height USING ERRCODE = 'SQ010';
  END IF;
  IF b.pow_hash IS NOT NULL THEN
    RAISE EXCEPTION 'block % is already mined', p_height USING ERRCODE = 'SQ010';
  END IF;
  IF b.producer_sig IS NULL THEN
    RAISE EXCEPTION 'block % is not signed by the producer yet', p_height USING ERRCODE = 'SQ010';
  END IF;
  pow := sqlchain.pow_hash(b.block_hash, b.ledger_hash, pub, p_nonce);
  IF sqlchain.leading_zero_bits(pow) < b.difficulty THEN
    RAISE EXCEPTION 'proof of work has % leading zero bits, % needed',
      sqlchain.leading_zero_bits(pow), b.difficulty USING ERRCODE = 'SQ010';
  END IF;
  UPDATE sqlchain.blocks SET miner_pub = pub, nonce = p_nonce, pow_hash = pow WHERE height = p_height;
  v_ts := greatest(sqlchain.now_ms(), (SELECT last_ts FROM sqlchain.chain_state));
  FOR o IN SELECT idx FROM sqlchain.coinbase_outputs(p_height) ORDER BY idx LOOP
    PERFORM sqlchain.apply_coinbase(p_height, o.idx, v_ts);
  END LOOP;
  RETURN jsonb_build_object('accepted', true, 'height', p_height, 'pow_hash', sqlchain.to_hex(pow));
END
$$;

-- Export and import ----------------------------------------------------------------------------

-- A mined block with all its entries: {"header": {...}, "entries": [...]}.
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

CREATE FUNCTION sqlchain.replay_entry(e jsonb) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  st sqlchain.chain_state;
  k sqlchain.tx_kind;
  got bytea;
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
      PERFORM sqlchain.apply_coinbase((e ->> 'ref_height')::bigint, (e ->> 'nonce')::int,
                                      (e ->> 'ts')::bigint);
    ELSE
      RAISE EXCEPTION 'unexpected % entry', k USING ERRCODE = 'SQ011';
    END IF;
  EXCEPTION WHEN others THEN
    RAISE EXCEPTION 'entry % (%) rejected: %', e ->> 'seq', k, SQLERRM USING ERRCODE = 'SQ011';
  END;
  SELECT entry_hash INTO got FROM sqlchain.tx_log WHERE seq = st.last_seq + 1;
  IF got IS DISTINCT FROM sqlchain.hex(e ->> 'entry_hash') THEN
    RAISE EXCEPTION 'entry % differs: hash % here, % on the producer', e ->> 'seq',
      sqlchain.to_hex(got), e ->> 'entry_hash' USING ERRCODE = 'SQ011';
  END IF;
END
$$;

-- Follower: import the next mined block from the producer (the output of block_export).
-- Everything is checked; on any difference nothing is applied and SQ011 is raised.
CREATE FUNCTION sqlchain.import_block(p_block jsonb) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  hd jsonb := p_block -> 'header';
  h bigint;
  e jsonb;
  b sqlchain.blocks;
  v_ts bigint := (hd ->> 'ts')::bigint;
  d int := (hd ->> 'difficulty')::int;
  pub bytea := sqlchain.hex(hd ->> 'miner_pub');
  v_nonce bigint := (hd ->> 'nonce')::bigint;
  sig bytea := sqlchain.hex(hd ->> 'producer_sig');
  pow bytea;
BEGIN
  PERFORM sqlchain.entry_guard('follower');
  PERFORM sqlchain.chain_lock();
  h := sqlchain.block_height();
  IF (hd ->> 'height')::bigint IS DISTINCT FROM h THEN
    RAISE EXCEPTION 'expected block %, got %', h, hd ->> 'height' USING ERRCODE = 'SQ010';
  END IF;
  FOR e IN SELECT value FROM jsonb_array_elements(p_block -> 'entries') ORDER BY (value ->> 'seq')::bigint
  LOOP
    PERFORM sqlchain.replay_entry(e);
  END LOOP;
  IF d IS DISTINCT FROM sqlchain.next_difficulty(h, v_ts) THEN
    RAISE EXCEPTION 'block %: difficulty % should be %', h, d, sqlchain.next_difficulty(h, v_ts)
      USING ERRCODE = 'SQ011';
  END IF;
  b := sqlchain.seal_block(v_ts, d);
  IF b.n_entries IS DISTINCT FROM (hd ->> 'n_entries')::int
     OR b.tx_root IS DISTINCT FROM sqlchain.hex(hd ->> 'tx_root') THEN
    RAISE EXCEPTION 'block %: entries differ (tx_root % here, % on the producer)', h,
      sqlchain.to_hex(b.tx_root), hd ->> 'tx_root' USING ERRCODE = 'SQ011';
  END IF;
  IF b.ledger_hash IS DISTINCT FROM sqlchain.hex(hd ->> 'ledger_hash') THEN
    RAISE EXCEPTION 'block %: ledger differs (ledger_hash % here, % on the producer)', h,
      sqlchain.to_hex(b.ledger_hash), hd ->> 'ledger_hash' USING ERRCODE = 'SQ011';
  END IF;
  IF b.block_hash IS DISTINCT FROM sqlchain.hex(hd ->> 'block_hash') THEN
    RAISE EXCEPTION 'block %: header differs (block_hash % here, % on the producer)', h,
      sqlchain.to_hex(b.block_hash), hd ->> 'block_hash' USING ERRCODE = 'SQ011';
  END IF;
  IF sig IS NULL OR NOT sqlchain.verify_signature(sqlchain.producer_pub(),
                                                  sqlchain.seal_message(b.block_hash, b.ledger_hash), sig) THEN
    RAISE EXCEPTION 'block %: not signed by the producer', h USING ERRCODE = 'SQ011';
  END IF;
  IF NOT sqlchain.valid_pub(pub) OR v_nonce IS NULL THEN
    RAISE EXCEPTION 'block % is not mined', h USING ERRCODE = 'SQ011';
  END IF;
  pow := sqlchain.pow_hash(b.block_hash, b.ledger_hash, pub, v_nonce);
  IF pow IS DISTINCT FROM sqlchain.hex(hd ->> 'pow_hash') OR sqlchain.leading_zero_bits(pow) < d THEN
    RAISE EXCEPTION 'block %: invalid proof of work', h USING ERRCODE = 'SQ011';
  END IF;
  UPDATE sqlchain.blocks SET producer_sig = sig, miner_pub = pub, nonce = v_nonce, pow_hash = pow
   WHERE height = h;
  PERFORM sqlchain.pool_prune();
  RETURN jsonb_build_object('height', h, 'entries', b.n_entries,
                            'ledger_hash', sqlchain.to_hex(b.ledger_hash),
                            'pow_hash', sqlchain.to_hex(pow));
END
$$;

-- Pruning (D8): drop the SQL and signatures of entries more than p_keep_blocks blocks old.
-- Headers and entry hashes stay, so the chain can still be verified; a pruned node cannot
-- serve those blocks to followers that sync from scratch.
CREATE FUNCTION sqlchain.prune(p_keep_blocks bigint) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  n bigint;
BEGIN
  PERFORM sqlchain.entry_guard(NULL);
  UPDATE sqlchain.tx_log SET payload = NULL, signature = NULL
   WHERE height < sqlchain.block_height() - p_keep_blocks
     AND kind IN ('exec', 'query', 'transfer') AND signature IS NOT NULL;
  GET DIAGNOSTICS n = ROW_COUNT;
  RETURN n;
END
$$;

-- Status ---------------------------------------------------------------------------------------

CREATE FUNCTION sqlchain.status() RETURNS jsonb
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog AS $$
  SELECT jsonb_build_object(
    'chain_id', sqlchain.to_hex(s.chain_id),
    'role', sqlchain.node_setting('role', 'producer'),
    'node_pub', sqlchain.node_setting('node_pub'),
    'free_reads', sqlchain.node_setting('free_reads', 'off') = 'on',
    'open_height', s.open_height,
    'mined_height', (SELECT max(height) FROM sqlchain.blocks WHERE pow_hash IS NOT NULL),
    'last_seq', s.last_seq,
    'accounts', (SELECT count(*) FROM sqlchain.ledger),
    'pool', (SELECT count(*) FROM node.mempool),
    'config', s.config)
  FROM sqlchain.chain_state s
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
BEGIN
  IF EXISTS (SELECT 1 FROM sqlchain.chain_state) THEN
    RAISE EXCEPTION 'genesis was already applied';
  END IF;
  FOREACH k IN ARRAY ARRAY[
    'block_reward', 'producer_share_bp', 'block_rate_ms', 'initial_difficulty', 'min_difficulty',
    'max_difficulty', 'retarget_window', 'min_fee_exec', 'min_fee_query', 'min_fee_transfer',
    'fee_per_byte', 'rent_per_kib_block', 'account_overhead_bytes', 'object_overhead_bytes',
    'tx_timeout_ms', 'max_payload_bytes', 'max_result_rows', 'query_window']
  LOOP
    IF jsonb_typeof(c -> k) IS DISTINCT FROM 'number' OR (c ->> k)::numeric < 0 THEN
      RAISE EXCEPTION 'genesis config: % must be a non-negative number', k;
    END IF;
  END LOOP;
  IF NOT sqlchain.valid_pub(sqlchain.hex(c ->> 'producer_pub')) THEN
    RAISE EXCEPTION 'genesis config: producer_pub must be a compressed public key (hex)';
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
  b := sqlchain.seal_block(ts, 0);
  pow := sqlchain.pow_hash(b.block_hash, b.ledger_hash, sqlchain.zero_pub(), 0);
  UPDATE sqlchain.blocks SET miner_pub = sqlchain.zero_pub(), nonce = 0, pow_hash = pow WHERE height = 0;
  UPDATE sqlchain.chain_state SET chain_id = pow;
  RETURN sqlchain.to_hex(pow);
END
$$;

-- Node settings (role, node_pub, free_reads, …), applied by the setup tool.
CREATE FUNCTION sqlchain.configure_node(p_settings jsonb) RETURNS void
LANGUAGE sql SET search_path = pg_catalog AS $$
  INSERT INTO node.settings (key, value)
  SELECT key, value FROM jsonb_each_text(p_settings)
  ON CONFLICT (key) DO UPDATE SET value = excluded.value
$$;
