-- SQLChain node schema, part 3: transactions.
--
-- A transaction is JSON:
--   {"kind": "exec" | "query" | "transfer", "acc_id": 7, "nonce": 3, "fee": 1000,
--    "ref_height": 0, "fee_to": "<33-byte hex>", "to_pub": "<33-byte hex>", "amount": 0,
--    "payload": "<SQL>", "signature": "<64-byte hex r||s>"}
-- signed over sqlchain.tx_message(...) (see 20_core.sql and sqlchaind/tx.py).
--
-- * exec:     runs `payload` as role_<acc_id>; changes state. Strict nonce (last + 1).
-- * query:    runs `payload` read-only and returns rows. `nonce` is any unique number; the
--             transaction is valid for `query_window` blocks after `ref_height`. The fee goes to
--             the node that served it (`fee_to`; zeros = the producer).
-- * transfer: moves `amount` to `to_pub`, creating that account if needed. Strict nonce.
-- Fees of exec and transfer go to the producer. A failed exec still pays its fee.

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
  IF t.fee_to <> sqlchain.zero_pub()
     AND (t.kind <> 'query' OR NOT sqlchain.valid_pub(t.fee_to)) THEN
    RAISE EXCEPTION 'fee_to must be zeros, or a node key for queries' USING ERRCODE = 'SQ001';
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
-- p_replay NULL: this node produces the entry (executes the SQL and decides the outcome).
-- p_replay = the producer's log entry: follow its outcome; any difference is SQ011.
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
  me bytea := sqlchain.hex(sqlchain.node_setting('node_pub'));
  producer bytea := sqlchain.hex((SELECT config ->> 'producer_pub' FROM sqlchain.chain_state));
  e sqlchain.tx_log;
BEGIN
  acc := sqlchain.check_tx(t, false);
  PERFORM sqlchain.settle_rent(acc.id, h - 1);
  UPDATE sqlchain.ledger
     SET credits = credits - t.fee - CASE WHEN t.kind = 'transfer' THEN t.amount ELSE 0 END,
         nonce = CASE WHEN t.kind = 'query' THEN nonce ELSE t.nonce END
   WHERE id = acc.id;
  IF t.fee > 0 THEN
    fee_acc := sqlchain.credit(CASE WHEN t.fee_to = sqlchain.zero_pub() THEN producer ELSE t.fee_to END,
                               t.fee);
  END IF;

  IF t.kind = 'transfer' THEN
    PERFORM sqlchain.credit(t.to_pub, t.amount);

  ELSIF t.kind = 'exec' THEN
    timeout := CASE WHEN p_replay IS NULL THEN sqlchain.cfg('tx_timeout_ms')
                    ELSE sqlchain.node_setting('replay_timeout_ms',
                                               (10 * sqlchain.cfg('tx_timeout_ms'))::text)::int END;
    IF p_replay ->> 'status' = 'error' THEN
      -- It failed on the producer: run it too (it may advance sequences), keep nothing.
      BEGIN
        PERFORM sqlchain_exec.run(('role_' || acc.id)::regrole, acc.id, 'schema_' || acc.id,
                                  t.payload, false, timeout, 0, p_ts);
        RAISE SQLSTATE 'SQ099';
      EXCEPTION WHEN query_canceled OR others THEN
        NULL;
      END;
      status := 'error';
      err := p_replay ->> 'error';
    ELSE
      BEGIN
        result := sqlchain_exec.run(('role_' || acc.id)::regrole, acc.id, 'schema_' || acc.id,
                                    t.payload, false, timeout, sqlchain.cfg('max_result_rows'), p_ts);
      EXCEPTION WHEN query_canceled OR others THEN
        status := 'error';
        err := SQLERRM;
      END;
      IF p_replay IS NOT NULL AND status = 'error' THEN
        RAISE EXCEPTION 'consensus mismatch: transaction % succeeded on the producer but failed here: %',
          sqlchain.to_hex(t.tx_hash), err USING ERRCODE = 'SQ011';
      END IF;
    END IF;

  ELSIF p_replay IS NOT NULL THEN
    -- A query in the producer's log: already served, only the fee moves.
    status := (p_replay ->> 'status')::sqlchain.tx_status;
    err := p_replay ->> 'error';

  ELSIF t.fee_to = sqlchain.zero_pub() OR t.fee_to = me THEN
    -- A query for this node: run it read-only.
    BEGIN
      result := sqlchain_exec.run(('role_' || acc.id)::regrole, acc.id, 'schema_' || acc.id,
                                  t.payload, true, sqlchain.cfg('tx_timeout_ms')::int,
                                  sqlchain.cfg('max_result_rows'), p_ts);
    EXCEPTION WHEN query_canceled OR others THEN
      status := 'error';
      err := SQLERRM;
    END;
  END IF;
  -- (Otherwise: the receipt of a query another node served; nothing to run.)

  e := sqlchain.log_entry(p_ts, t.kind, acc.id, t.nonce, t.fee, t.ref_height, t.fee_to, fee_acc,
                          CASE WHEN t.kind = 'transfer' THEN t.to_pub END,
                          CASE WHEN t.kind = 'transfer' THEN t.amount END,
                          t.payload, t.signature, t.tx_hash, status, err);
  RETURN jsonb_strip_nulls(jsonb_build_object(
    'status', status, 'error', err, 'seq', e.seq, 'height', e.height,
    'tx_hash', sqlchain.to_hex(e.tx_hash), 'result', result));
END
$$;

-- Producer: parse, check and apply a client transaction now. Caller holds the chain lock.
CREATE FUNCTION sqlchain.produce_tx(p_tx jsonb) RETURNS jsonb
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  t sqlchain.tx_in := sqlchain.parse_tx(p_tx);
BEGIN
  RETURN sqlchain.apply_tx(t, greatest(sqlchain.now_ms(),
                                       (SELECT last_ts FROM sqlchain.chain_state)), NULL);
END
$$;

-- Entry points ---------------------------------------------------------------------------------

-- Producer: execute a transaction and log it. Rejected transactions raise SQ001…SQ009 and
-- leave no trace; executed ones return {"status": "ok"|"error", "seq", "height", "tx_hash",
-- "result": {"columns", "rows", "rows_affected", "truncated"}, "error"}.
CREATE FUNCTION sqlchain.submit_tx(p_tx jsonb) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
  PERFORM sqlchain.entry_guard('producer');
  PERFORM sqlchain.chain_lock();
  RETURN sqlchain.produce_tx(p_tx);
END
$$;

-- Any node: accept a transaction into the pool, to be forwarded (followers) or executed when its
-- nonce comes up (producer). Returns {"accepted": bool, "tx_hash"}; false if already known.
CREATE FUNCTION sqlchain.pool_add(p_tx jsonb) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  t sqlchain.tx_in;
  n int;
BEGIN
  PERFORM sqlchain.entry_guard(NULL);
  t := sqlchain.parse_tx(p_tx);
  IF t.kind = 'query' AND t.fee_to = sqlchain.zero_pub() THEN
    RAISE EXCEPTION 'a query in the pool must name the node that served it (fee_to)'
      USING ERRCODE = 'SQ001';
  END IF;
  PERFORM sqlchain.check_tx(t, true);
  INSERT INTO node.mempool (tx_hash, tx, kind, acc_id, nonce)
  VALUES (t.tx_hash, p_tx, t.kind, t.acc_id, t.nonce)
  ON CONFLICT DO NOTHING;
  GET DIAGNOSTICS n = ROW_COUNT;
  RETURN jsonb_build_object('accepted', n > 0, 'tx_hash', sqlchain.to_hex(t.tx_hash));
END
$$;

-- Producer: execute pooled transactions whose turn has come. Transactions with a future nonce
-- stay; invalid ones are dropped.
CREATE FUNCTION sqlchain.process_pool(p_limit int DEFAULT 500) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
  r record;
  n_done int := 0;
  n_wait int := 0;
  n_drop int := 0;
BEGIN
  PERFORM sqlchain.entry_guard('producer');
  PERFORM sqlchain.chain_lock();
  FOR r IN SELECT tx_hash, tx FROM node.mempool ORDER BY acc_id, nonce, received_at LIMIT p_limit LOOP
    BEGIN
      PERFORM sqlchain.produce_tx(r.tx);
      DELETE FROM node.mempool WHERE tx_hash = r.tx_hash;
      n_done := n_done + 1;
    EXCEPTION
      WHEN SQLSTATE 'SQ005' THEN
        UPDATE node.mempool SET last_error = SQLERRM WHERE tx_hash = r.tx_hash;
        n_wait := n_wait + 1;
      WHEN others THEN
        DELETE FROM node.mempool WHERE tx_hash = r.tx_hash;
        n_drop := n_drop + 1;
    END;
  END LOOP;
  RETURN jsonb_build_object('executed', n_done, 'waiting', n_wait, 'dropped', n_drop);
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
      OR m.received_at < now() - p_max_age;
  GET DIAGNOSTICS n = ROW_COUNT;
  RETURN n;
END
$$;

-- Follower: serve a paid query now, on this node's state, and keep its receipt in the pool so
-- the producer logs it (which moves the fee to this node). fee_to must be this node's key.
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
  PERFORM sqlchain.entry_guard('follower');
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
    'served_by', sqlchain.to_hex(me)));
END
$$;

-- Any node, if enabled: run read-only SQL as the role `anonymous`, without signature or fee.
CREATE FUNCTION sqlchain.free_read(p_sql text) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
  PERFORM sqlchain.entry_guard(NULL);
  IF sqlchain.node_setting('free_reads', 'off') <> 'on' THEN
    RAISE EXCEPTION 'free reads are disabled on this node' USING ERRCODE = 'SQ008';
  END IF;
  RETURN sqlchain_exec.run('anonymous'::regrole, NULL, 'sqlchain', p_sql, true,
                           sqlchain.node_setting('free_read_timeout_ms', '2000')::int,
                           sqlchain.cfg('max_result_rows'), 0);
END
$$;
