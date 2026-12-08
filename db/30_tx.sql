-- SQLChain node schema, part 3: transactions.
--
-- A transaction is JSON:
--   {"kind": "exec" | "query" | "transfer", "acc_id": 7, "nonce": 3, "fee": 1000,
--    "ref_height": 0, "fee_to": "<33-byte hex>", "to_pub": "<33-byte hex>", "amount": 0,
--    "payload": "<SQL>", "signature": "<64-byte hex r||s>"}
-- signed over sqlchain.tx_message(...) (see 20_core.sql and sqlchaind/tx.py).
--
-- * exec:     runs `payload` as role_<acc_id>; changes state. Strict nonce (last + 1).
-- * query:    read-only SQL, run at once by the node named in `fee_to` on its own state
--             (serve_query), which returns the rows. A block then records the receipt, which
--             moves the fee to that node. `nonce` is any unique number; the receipt is valid for
--             `query_window` blocks after `ref_height`.
-- * transfer: moves `amount` to `to_pub`, creating that account if needed. Strict nonce.
-- Exec and transfer transactions wait in the pool until a block includes them; their fees are
-- burned, and the block's coinbase gives `server_fee_share_bp` of them to the node that built
-- the block (40_blocks.sql). A failed exec still pays its fee.

CREATE TYPE sqlchain.tx_in AS (
  kind       sqlchain.tx_kind,
  acc_id     bigint,
  nonce      bigint,
  fee        bigint,
  ref_height bigint,
  fee_to     bytea,
  to_pub     bytea,
  amount     bigint,
  payload    text,
  signature  bytea,
  msg        bytea,
  tx_hash    bytea
);

-- Parse and check the form of a transaction; compute its message and hash.
CREATE FUNCTION sqlchain.parse_tx(p jsonb) RETURNS sqlchain.tx_in
LANGUAGE plpgsql STABLE SET search_path = pg_catalog AS $$
DECLARE
  t sqlchain.tx_in;
  cid bytea;
BEGIN
  IF jsonb_typeof(p) IS DISTINCT FROM 'object' THEN
    RAISE EXCEPTION 'a transaction must be a JSON object' USING ERRCODE = 'SQ001';
  END IF;
  BEGIN
    t.kind := (p ->> 'kind')::sqlchain.tx_kind;
    t.acc_id := (p ->> 'acc_id')::bigint;
    t.nonce := (p ->> 'nonce')::bigint;
    t.fee := (p ->> 'fee')::bigint;
    t.ref_height := coalesce((p ->> 'ref_height')::bigint, 0);
    t.fee_to := coalesce(sqlchain.hex(p ->> 'fee_to'), sqlchain.zero_pub());
    t.to_pub := coalesce(sqlchain.hex(p ->> 'to_pub'), sqlchain.zero_pub());
    t.amount := coalesce((p ->> 'amount')::bigint, 0);
    t.payload := coalesce(p ->> 'payload', '');
    t.signature := sqlchain.hex(p ->> 'signature');
  EXCEPTION WHEN data_exception THEN
    RAISE EXCEPTION 'malformed transaction: %', SQLERRM USING ERRCODE = 'SQ001';
  END;
  IF t.kind IS NULL OR t.kind NOT IN ('exec', 'query', 'transfer') THEN
    RAISE EXCEPTION 'kind must be exec, query or transfer' USING ERRCODE = 'SQ001';
  END IF;
  IF t.acc_id IS NULL OR t.nonce IS NULL OR t.fee IS NULL THEN
    RAISE EXCEPTION 'acc_id, nonce and fee are required' USING ERRCODE = 'SQ001';
  END IF;
  IF t.nonce < 0 OR t.fee < 0 OR t.amount < 0 OR t.ref_height < 0 THEN
    RAISE EXCEPTION 'nonce, fee, amount and ref_height cannot be negative' USING ERRCODE = 'SQ001';
  END IF;
  IF octet_length(t.fee_to) <> 33 OR octet_length(t.to_pub) <> 33 THEN
    RAISE EXCEPTION 'fee_to and to_pub must be 33 bytes' USING ERRCODE = 'SQ001';
  END IF;
  IF t.signature IS NULL OR octet_length(t.signature) <> 64 THEN
    RAISE EXCEPTION 'signature must be 64 bytes (r || s)' USING ERRCODE = 'SQ001';
  END IF;
  IF octet_length(t.payload) > sqlchain.cfg('max_payload_bytes') THEN
    RAISE EXCEPTION 'payload is longer than % bytes', sqlchain.cfg('max_payload_bytes')
      USING ERRCODE = 'SQ001';
  END IF;
  IF t.kind = 'transfer' THEN
    IF t.payload <> '' OR t.amount <= 0 OR NOT sqlchain.valid_pub(t.to_pub) THEN
      RAISE EXCEPTION 'a transfer needs a positive amount, a valid to_pub and no payload'
        USING ERRCODE = 'SQ001';
    END IF;
  ELSIF t.payload = '' OR t.amount <> 0 OR t.to_pub <> sqlchain.zero_pub() THEN
    RAISE EXCEPTION 'exec and query need a payload, and no amount or to_pub' USING ERRCODE = 'SQ001';
  END IF;
  IF t.kind = 'query' AND NOT sqlchain.valid_pub(t.fee_to) THEN
    RAISE EXCEPTION 'a query must name the node that serves it (fee_to)' USING ERRCODE = 'SQ001';
  ELSIF t.kind <> 'query' AND t.fee_to <> sqlchain.zero_pub() THEN
    RAISE EXCEPTION 'fee_to is only for queries' USING ERRCODE = 'SQ001';
  END IF;
  SELECT chain_id INTO cid FROM sqlchain.chain_state;
  IF cid IS NULL THEN
    RAISE EXCEPTION 'this node has no genesis block' USING ERRCODE = 'SQ008';
  END IF;
  t.msg := sqlchain.tx_message(cid, t.kind, t.acc_id, t.nonce, t.fee, t.ref_height, t.fee_to,
                               t.to_pub, t.amount, t.payload);
  t.tx_hash := sha256(t.msg);
  RETURN t;
END
$$;

CREATE FUNCTION sqlchain.min_fee(p_kind sqlchain.tx_kind, p_payload text) RETURNS bigint
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT sqlchain.cfg('min_fee_' || p_kind::text)
       + sqlchain.cfg('fee_per_byte') * octet_length(coalesce(p_payload, ''))
$$;

-- Check a parsed transaction against the current state. Returns the sender's ledger row.
-- p_allow_future: accept nonces beyond the next one (pool admission).
CREATE FUNCTION sqlchain.check_tx(t sqlchain.tx_in, p_allow_future boolean) RETURNS sqlchain.ledger
LANGUAGE plpgsql STABLE SET search_path = pg_catalog AS $$
DECLARE
  acc sqlchain.ledger;
  h bigint := sqlchain.block_height();
  need numeric;
  have bigint;
BEGIN
  IF EXISTS (SELECT 1 FROM sqlchain.tx_log WHERE tx_hash = t.tx_hash) THEN
    RAISE EXCEPTION 'transaction % is already in the log', sqlchain.to_hex(t.tx_hash)
      USING ERRCODE = 'SQ009';
  END IF;
  SELECT * INTO acc FROM sqlchain.ledger WHERE id = t.acc_id;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'account % does not exist', t.acc_id USING ERRCODE = 'SQ003';
  END IF;
  IF NOT sqlchain.verify_signature(acc.pub, t.msg, t.signature) THEN
    RAISE EXCEPTION 'invalid signature for account %', t.acc_id USING ERRCODE = 'SQ002';
  END IF;
  IF t.kind = 'query' THEN
    IF t.ref_height > h OR t.ref_height < h - sqlchain.cfg('query_window') THEN
      RAISE EXCEPTION 'query ref_height % is outside [%, %]', t.ref_height,
        h - sqlchain.cfg('query_window'), h USING ERRCODE = 'SQ004';
    END IF;
  ELSIF t.nonce <= acc.nonce THEN
    RAISE EXCEPTION 'nonce % is already used (next is %)', t.nonce, acc.nonce + 1
      USING ERRCODE = 'SQ004';
  ELSIF t.nonce > acc.nonce + 1 AND NOT p_allow_future THEN
    RAISE EXCEPTION 'nonce % is ahead (next is %)', t.nonce, acc.nonce + 1 USING ERRCODE = 'SQ005';
  END IF;
  IF t.fee < sqlchain.min_fee(t.kind, t.payload) THEN
    RAISE EXCEPTION 'fee % is below the minimum %', t.fee, sqlchain.min_fee(t.kind, t.payload)
      USING ERRCODE = 'SQ006';
  END IF;
  IF t.kind = 'transfer' AND t.to_pub = acc.pub THEN
    RAISE EXCEPTION 'cannot transfer to yourself' USING ERRCODE = 'SQ001';
  END IF;
  need := t.fee::numeric + CASE WHEN t.kind = 'transfer' THEN t.amount ELSE 0 END;
  have := sqlchain.spendable(acc, h);
  IF have < need THEN
    RAISE EXCEPTION 'not enough credits: % needed, % available', need, have USING ERRCODE = 'SQ007';
  END IF;
  RETURN acc;
END
$$;

-- Apply a transaction to the open block and log it.
-- p_replay NULL: this node builds the entry (executes the SQL and decides the outcome). A
--   transaction that runs out of time is not included (SQ013): its outcome would depend on the
--   node's speed.
-- p_replay = the entry from a block: reach the same outcome; any difference is SQ011.
CREATE FUNCTION sqlchain.apply_tx(t sqlchain.tx_in, p_ts bigint, p_replay jsonb) RETURNS jsonb
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  acc sqlchain.ledger;
  h bigint := sqlchain.block_height();
  fee_acc bigint;
  status sqlchain.tx_status := 'ok';
  err text;
  result jsonb;
  timeout int;
  replay_ok boolean := false;
  e sqlchain.tx_log;
BEGIN
  acc := sqlchain.check_tx(t, false);
  PERFORM sqlchain.settle_rent(acc.id, h - 1);
  UPDATE sqlchain.ledger
     SET credits = credits - t.fee - CASE WHEN t.kind = 'transfer' THEN t.amount ELSE 0 END,
         nonce = CASE WHEN t.kind = 'query' THEN nonce ELSE t.nonce END
   WHERE id = acc.id;
  IF t.kind = 'query' THEN
    IF t.fee > 0 THEN
      fee_acc := sqlchain.credit(t.fee_to, t.fee);      -- paid to the node that served it
    END IF;
  ELSE
    UPDATE sqlchain.chain_state SET block_fees = block_fees + t.fee;   -- shared at the coinbase
  END IF;

  IF t.kind = 'transfer' THEN
    PERFORM sqlchain.credit(t.to_pub, t.amount);

  ELSIF t.kind = 'exec' THEN
    timeout := CASE WHEN p_replay IS NULL THEN sqlchain.cfg('tx_timeout_ms')
                    ELSE sqlchain.node_setting('replay_timeout_ms',
                                               (10 * sqlchain.cfg('tx_timeout_ms'))::text)::int END;
    IF p_replay ->> 'status' = 'error' THEN
      -- It failed where the block was built: it must fail here too. Run it (it may advance
      -- sequences, like it did there) and keep nothing.
      BEGIN
        PERFORM sqlchain_exec.run(('role_' || acc.id)::regrole, acc.id, 'schema_' || acc.id,
                                  t.payload, false, timeout, 0, p_ts);
        replay_ok := true;
        RAISE SQLSTATE 'SQ099';
      EXCEPTION WHEN query_canceled OR others THEN
        NULL;
      END;
      IF replay_ok THEN
        RAISE EXCEPTION 'transaction % failed in the block but succeeds here', sqlchain.to_hex(t.tx_hash)
          USING ERRCODE = 'SQ011';
      END IF;
      status := 'error';
      err := p_replay ->> 'error';
    ELSE
      BEGIN
        result := sqlchain_exec.run(('role_' || acc.id)::regrole, acc.id, 'schema_' || acc.id,
                                    t.payload, false, timeout, sqlchain.cfg('max_result_rows'), p_ts);
      EXCEPTION
        WHEN query_canceled THEN
          IF p_replay IS NULL THEN
            RAISE EXCEPTION 'transaction ran longer than % ms; it is not included', timeout
              USING ERRCODE = 'SQ013';
          END IF;
          status := 'error';
          err := SQLERRM;
        WHEN others THEN
          status := 'error';
          err := SQLERRM;
      END;
      IF p_replay IS NOT NULL AND status = 'error' THEN
        RAISE EXCEPTION 'transaction % succeeded in the block but fails here: %',
          sqlchain.to_hex(t.tx_hash), err USING ERRCODE = 'SQ011';
      END IF;
    END IF;
  END IF;
  -- (A query is a receipt: the node in fee_to ran it when it was sent; nothing runs here.)

  e := sqlchain.log_entry(p_ts, t.kind, acc.id, t.nonce, t.fee, t.ref_height,
                          CASE WHEN t.kind = 'query' THEN t.fee_to END, fee_acc,
                          CASE WHEN t.kind = 'transfer' THEN t.to_pub END,
                          CASE WHEN t.kind = 'transfer' THEN t.amount END,
                          t.payload, t.signature, t.tx_hash, status, err);
  RETURN jsonb_strip_nulls(jsonb_build_object(
    'status', status, 'error', err, 'seq', e.seq, 'height', e.height,
    'tx_hash', sqlchain.to_hex(e.tx_hash), 'result', result));
END
$$;

-- Entry points ---------------------------------------------------------------------------------

-- Any node: accept an exec or transfer transaction, or a query receipt, into the pool. Blocks are
-- built from the pool; the network daemon passes it on to the peers. Returns
-- {"accepted": bool, "tx_hash"}; false if already known.
CREATE FUNCTION sqlchain.pool_add(p_tx jsonb) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  t sqlchain.tx_in;
  n int;
BEGIN
  PERFORM sqlchain.entry_guard();
  t := sqlchain.parse_tx(p_tx);
  PERFORM sqlchain.check_tx(t, true);
  INSERT INTO node.mempool (tx_hash, tx, kind, acc_id, nonce)
  VALUES (t.tx_hash, p_tx, t.kind, t.acc_id, t.nonce)
  ON CONFLICT DO NOTHING;
  GET DIAGNOSTICS n = ROW_COUNT;
  RETURN jsonb_build_object('accepted', n > 0, 'tx_hash', sqlchain.to_hex(t.tx_hash));
END
$$;

-- Run a pooled transaction on this node's state, after the same account's earlier pooled ones,
-- and roll everything back: what the transaction will probably do once in a block. Returns
-- {"status": "ok" | "error" | "rejected", "error", "code", "result"}, or {"status": "skipped",
-- "pending": n} when more than the node's dry_run_max_pending earlier transactions of the
-- account wait in the pool: replaying them all for every new one would cost O(n²) under the
-- chain lock, and stall the node.
CREATE FUNCTION sqlchain.dry_run(t sqlchain.tx_in) RETURNS jsonb
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  seqs jsonb;
  r record;
  res jsonb;
  v_ts bigint;
  pending bigint;
BEGIN
  -- The account's pooled transactions before this one that are not in the log yet.
  SELECT count(*) INTO pending FROM node.mempool m
   WHERE m.acc_id = t.acc_id AND m.kind <> 'query' AND m.nonce < t.nonce
     AND m.nonce > coalesce((SELECT nonce FROM sqlchain.ledger WHERE id = t.acc_id), 0);
  IF pending > sqlchain.node_setting('dry_run_max_pending', '16')::bigint THEN
    RETURN jsonb_build_object('status', 'skipped', 'pending', pending);
  END IF;
  PERFORM sqlchain.chain_lock();
  seqs := sqlchain.sequence_state();
  v_ts := greatest(sqlchain.now_ms(), (SELECT last_ts FROM sqlchain.chain_state));
  BEGIN
    FOR r IN SELECT m.tx FROM node.mempool m
              WHERE m.acc_id = t.acc_id AND m.kind <> 'query' AND m.nonce < t.nonce
                AND m.nonce > coalesce((SELECT nonce FROM sqlchain.ledger WHERE id = t.acc_id), 0)
              ORDER BY m.nonce LOOP
      BEGIN
        PERFORM sqlchain.apply_tx(sqlchain.parse_tx(r.tx), v_ts, NULL);
      EXCEPTION WHEN others THEN
        NULL;
      END;
    END LOOP;
    BEGIN
      res := sqlchain.apply_tx(t, v_ts, NULL) - 'seq' - 'height' - 'tx_hash';
    EXCEPTION WHEN others THEN
      res := jsonb_build_object('status', 'rejected', 'code', SQLSTATE, 'error', SQLERRM);
    END;
    RAISE SQLSTATE 'SQ098';
  EXCEPTION
    WHEN SQLSTATE 'SQ098' THEN
      NULL;
    WHEN others THEN
      PERFORM sqlchain.restore_sequences(seqs);
      RAISE;
  END;
  PERFORM sqlchain.restore_sequences(seqs);
  RETURN res;
END
$$;

-- Any node: a client's exec or transfer transaction. It is checked and pooled (rejected ones
-- raise SQ001…SQ009 and leave no trace) and dry-run. Returns {"status": "pending", "tx_hash",
-- "accepted", "dry_run": {...}}; the transaction is final once a block includes it (GET /tx).
CREATE FUNCTION sqlchain.submit_tx(p_tx jsonb) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  t sqlchain.tx_in;
  added jsonb;
BEGIN
  PERFORM sqlchain.entry_guard();
  t := sqlchain.parse_tx(p_tx);
  IF t.kind = 'query' THEN
    RAISE EXCEPTION 'queries are served by the node named in fee_to (serve_query)' USING ERRCODE = 'SQ001';
  END IF;
  added := sqlchain.pool_add(p_tx);
  RETURN jsonb_build_object('status', 'pending', 'tx_hash', added -> 'tx_hash',
                            'accepted', added -> 'accepted', 'dry_run', sqlchain.dry_run(t));
END
$$;

-- Any node: forget pooled transactions that are in the log, can no longer apply, or are old.
CREATE FUNCTION sqlchain.pool_prune(p_max_age interval DEFAULT '10 minutes') RETURNS int
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  n int;
BEGIN
  DELETE FROM node.mempool m
   WHERE EXISTS (SELECT 1 FROM sqlchain.tx_log l WHERE l.tx_hash = m.tx_hash)
      OR (m.kind <> 'query'
          AND m.nonce <= coalesce((SELECT nonce FROM sqlchain.ledger WHERE id = m.acc_id), m.nonce))
      OR (m.kind = 'query'
          AND (m.tx ->> 'ref_height')::bigint < sqlchain.block_height() - sqlchain.cfg('query_window'))
      OR m.received_at < now() - p_max_age;
  GET DIAGNOSTICS n = ROW_COUNT;
  RETURN n;
END
$$;

-- Any node: serve a paid query now, on this node's state, and keep its receipt in the pool so a
-- block records it (which moves the fee to this node). fee_to must be this node's key.
CREATE FUNCTION sqlchain.serve_query(p_tx jsonb) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  t sqlchain.tx_in;
  acc sqlchain.ledger;
  me bytea := sqlchain.hex(sqlchain.node_setting('node_pub'));
  pending numeric;
  status sqlchain.tx_status := 'ok';
  err text;
  result jsonb;
BEGIN
  PERFORM sqlchain.entry_guard();
  t := sqlchain.parse_tx(p_tx);
  IF t.kind <> 'query' THEN
    RAISE EXCEPTION 'serve_query only serves queries' USING ERRCODE = 'SQ001';
  END IF;
  IF me IS NULL OR t.fee_to <> me THEN
    RAISE EXCEPTION 'queries served by this node must set fee_to to %', sqlchain.to_hex(me)
      USING ERRCODE = 'SQ008';
  END IF;
  IF EXISTS (SELECT 1 FROM node.mempool WHERE tx_hash = t.tx_hash) THEN
    RAISE EXCEPTION 'query % was already served', sqlchain.to_hex(t.tx_hash) USING ERRCODE = 'SQ009';
  END IF;
  acc := sqlchain.check_tx(t, true);
  -- Credits already promised to pooled transactions of this account.
  SELECT coalesce(sum((tx ->> 'fee')::numeric + coalesce((tx ->> 'amount')::numeric, 0)), 0)
    INTO pending FROM node.mempool WHERE acc_id = acc.id;
  IF sqlchain.spendable(acc, sqlchain.block_height()) < pending + t.fee THEN
    RAISE EXCEPTION 'not enough credits once pending transactions are paid' USING ERRCODE = 'SQ007';
  END IF;
  BEGIN
    result := sqlchain_exec.run(('role_' || acc.id)::regrole, acc.id, 'schema_' || acc.id, t.payload,
                                true, sqlchain.cfg('tx_timeout_ms')::int, sqlchain.cfg('max_result_rows'), 0);
  EXCEPTION WHEN query_canceled OR others THEN
    status := 'error';
    err := SQLERRM;
  END;
  INSERT INTO node.mempool (tx_hash, tx, kind, acc_id, nonce)
  VALUES (t.tx_hash, p_tx, 'query', t.acc_id, t.nonce);
  RETURN jsonb_strip_nulls(jsonb_build_object(
    'status', status, 'error', err, 'tx_hash', sqlchain.to_hex(t.tx_hash), 'result', result,
    'served_by', sqlchain.to_hex(me), 'height', sqlchain.block_height() - 1));
END
$$;

-- Any node, if enabled: run read-only SQL as the role `anonymous`, without signature or fee.
CREATE FUNCTION sqlchain.free_read(p_sql text) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
  PERFORM sqlchain.entry_guard();
  IF sqlchain.node_setting('free_reads', 'off') <> 'on' THEN
    RAISE EXCEPTION 'free reads are disabled on this node' USING ERRCODE = 'SQ008';
  END IF;
  RETURN sqlchain_exec.run('anonymous'::regrole, NULL, 'sqlchain', p_sql, true,
                           sqlchain.node_setting('free_read_timeout_ms', '2000')::int,
                           sqlchain.cfg('max_result_rows'), 0);
END
$$;
