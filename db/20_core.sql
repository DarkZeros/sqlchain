-- SQLChain node schema, part 2: helpers, encoding, accounts, rent, account state.
--
-- Error codes (SQLSTATE class SQ), mapped to HTTP errors by the API daemon:
--   SQ001 malformed transaction     SQ002 bad signature          SQ003 unknown account
--   SQ004 stale (nonce used, query window passed)                SQ005 nonce ahead (pool it)
--   SQ006 fee too low               SQ007 not enough credits     SQ008 not allowed on this node
--   SQ009 duplicate transaction     SQ010 bad block submission   SQ011 consensus mismatch

-- Settings -------------------------------------------------------------------------------------

CREATE FUNCTION sqlchain.cfg(p_key text) RETURNS bigint
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT (config ->> p_key)::bigint FROM sqlchain.chain_state
$$;

CREATE FUNCTION sqlchain.node_setting(p_key text, p_default text DEFAULT NULL) RETURNS text
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT coalesce((SELECT value FROM node.settings WHERE key = p_key), p_default)
$$;

-- Byte helpers ---------------------------------------------------------------------------------

-- Hex text (optionally prefixed with 0x or \x) to bytea; NULL and '' give NULL.
CREATE FUNCTION sqlchain.hex(p text) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT CASE WHEN p IS NULL OR p = '' THEN NULL
              ELSE decode(regexp_replace(p, '^(0x|\\x)', ''), 'hex') END
$$;

CREATE FUNCTION sqlchain.to_hex(p bytea) RETURNS text
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT encode(p, 'hex')
$$;

CREATE FUNCTION sqlchain.zero_pub() RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT decode(repeat('00', 33), 'hex')
$$;

CREATE FUNCTION sqlchain.zero_hash() RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT decode(repeat('00', 32), 'hex')
$$;

CREATE FUNCTION sqlchain.utf8(p text) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT convert_to(p, 'UTF8')
$$;

CREATE FUNCTION sqlchain.now_ms() RETURNS bigint
LANGUAGE sql VOLATILE SET search_path = pg_catalog AS $$
  SELECT floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint
$$;

CREATE FUNCTION sqlchain.leading_zero_bits(h bytea) RETURNS int
LANGUAGE plpgsql IMMUTABLE STRICT SET search_path = pg_catalog AS $$
DECLARE
  n int := 0;
  b int;
BEGIN
  FOR i IN 0 .. length(h) - 1 LOOP
    b := get_byte(h, i);
    IF b <> 0 THEN
      WHILE b < 128 LOOP
        n := n + 1;
        b := b * 2;
      END LOOP;
      RETURN n;
    END IF;
    n := n + 8;
  END LOOP;
  RETURN n;
END
$$;

CREATE FUNCTION sqlchain.valid_pub(p bytea) RETURNS boolean
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT p IS NOT NULL AND octet_length(p) = 33 AND get_byte(p, 0) IN (2, 3)
$$;

-- Canonical encodings (must match sqlchaind/tx.py byte for byte) ------------------------------

CREATE FUNCTION sqlchain.kind_code(k sqlchain.tx_kind) RETURNS int
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT CASE k WHEN 'exec' THEN 1 WHEN 'query' THEN 2 WHEN 'transfer' THEN 3 END
$$;

-- The message a client signs (ECDSA secp256k1 over sha256(message)).
CREATE FUNCTION sqlchain.tx_message(
  p_chain_id bytea, p_kind sqlchain.tx_kind, p_acc_id bigint, p_nonce bigint, p_fee bigint,
  p_ref_height bigint, p_fee_to bytea, p_to_pub bytea, p_amount bigint, p_payload text
) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT sqlchain.utf8('SQLCHAIN/tx/v1') || p_chain_id
      || set_byte('\x00'::bytea, 0, sqlchain.kind_code(p_kind))
      || int8send(p_acc_id) || int8send(p_nonce) || int8send(p_fee) || int8send(p_ref_height)
      || p_fee_to || p_to_pub || int8send(p_amount) || sha256(sqlchain.utf8(p_payload))
$$;

-- Hash of one log entry, as chained into the block's tx_root.
CREATE FUNCTION sqlchain.entry_hash(
  p_seq bigint, p_ts bigint, p_tx_hash bytea, p_status sqlchain.tx_status, p_fee_acc bigint
) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT sha256(sqlchain.utf8('SQLCHAIN/entry/v1') || int8send(p_seq) || int8send(p_ts) || p_tx_hash
                || set_byte('\x00'::bytea, 0, CASE p_status WHEN 'ok' THEN 1 ELSE 0 END)
                || int8send(coalesce(p_fee_acc, 0)))
$$;

CREATE FUNCTION sqlchain.unsigned_tx_hash(
  p_kind sqlchain.tx_kind, p_ref_height bigint, p_index bigint, p_to_pub bytea, p_amount bigint,
  p_payload text
) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT sha256(sqlchain.utf8('SQLCHAIN/' || p_kind::text || '/v1') || int8send(p_ref_height)
                || int8send(p_index) || p_to_pub || int8send(p_amount)
                || sha256(sqlchain.utf8(coalesce(p_payload, ''))))
$$;

CREATE FUNCTION sqlchain.block_hash(
  p_height bigint, p_prev_hash bytea, p_tx_root bytea, p_ts bigint, p_difficulty int
) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT sha256(sqlchain.utf8('SQLCHAIN/block/v1') || int8send(p_height) || p_prev_hash || p_tx_root
                || int8send(p_ts) || int4send(p_difficulty))
$$;

-- The key that signs blocks and receives the fees of exec and transfer transactions (genesis).
CREATE FUNCTION sqlchain.producer_pub() RETURNS bytea
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT sqlchain.hex(config ->> 'producer_pub') FROM sqlchain.chain_state
$$;

-- What the producer signs once a block is sealed (D4): the header and the ledger after it.
-- Followers accept a block only with this signature by the genesis producer_pub, so nobody else
-- can produce blocks, whatever proof of work they bring.
CREATE FUNCTION sqlchain.seal_message(p_block_hash bytea, p_ledger_hash bytea) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT sqlchain.utf8('SQLCHAIN/seal/v1') || p_block_hash || p_ledger_hash
$$;

-- The proof of work, as computed by miner.py.
CREATE FUNCTION sqlchain.pow_hash(
  p_block_hash bytea, p_ledger_hash bytea, p_miner_pub bytea, p_nonce bigint
) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT sha256(p_block_hash || p_ledger_hash || p_miner_pub || int8send(p_nonce))
$$;

CREATE FUNCTION sqlchain.verify_signature(p_pub bytea, p_msg bytea, p_sig bytea) RETURNS boolean
LANGUAGE plpgsql STABLE SET search_path = pg_catalog AS $$
BEGIN
  RETURN coalesce(ecdsa_verify.ecdsa_verify(p_pub, p_msg, p_sig, 'sha256', 'secp256k1'), false);
EXCEPTION WHEN others THEN
  RETURN false;   -- malformed key or signature
END
$$;

-- Functions for account SQL --------------------------------------------------------------------

-- Height of the block the running transaction belongs to.
CREATE FUNCTION sqlchain.block_height() RETURNS bigint
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT open_height FROM sqlchain.chain_state
$$;

-- Account that signed the running transaction (NULL outside transactions). Unlike current_user,
-- it does not change inside SECURITY DEFINER functions, so an account can expose a function
-- that knows who called it (e.g. a message inbox).
CREATE FUNCTION sqlchain.tx_account() RETURNS bigint
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog AS $$
  SELECT sqlchain_exec.sandbox_account()
$$;

-- Accounts -------------------------------------------------------------------------------------

CREATE FUNCTION sqlchain.rent_for(p_bytes bigint) RETURNS bigint
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT (p_bytes * sqlchain.cfg('rent_per_kib_block') + 1023) / 1024
$$;

-- Logical size and content hash of an account's schema. Every node computes the same values
-- from the same contents: rows are hashed in their text form, sorted bytewise, with fixed
-- output settings. Sequences and physical sizes are not included.
CREATE FUNCTION sqlchain.account_state(p_id bigint, OUT bytes bigint, OUT hash bytea)
LANGUAGE plpgsql STABLE
SET search_path = pg_catalog
SET TimeZone = 'UTC' SET DateStyle = 'ISO, MDY' SET IntervalStyle = 'postgres'
SET extra_float_digits = 1 SET bytea_output = 'hex' SET lc_monetary = 'C' SET lc_numeric = 'C'
SET synchronize_seqscans = off
AS $$
DECLARE
  ns oid;
  sch text := 'schema_' || p_id;
  ovh bigint := sqlchain.cfg('object_overhead_bytes');
  h bytea := ''::bytea;
  r record;
  cols text;
  rb bigint;
  rh bytea;
BEGIN
  bytes := sqlchain.cfg('account_overhead_bytes');
  SELECT oid INTO ns FROM pg_namespace WHERE nspname = sch;
  IF ns IS NULL THEN
    hash := sha256(''::bytea);
    RETURN;
  END IF;
  FOR r IN
    SELECT c.oid, c.relname, c.relkind, c.relispopulated FROM pg_class c
    WHERE c.relnamespace = ns ORDER BY c.relname COLLATE "C"
  LOOP
    bytes := bytes + ovh;
    IF r.relkind IN ('r', 'm') AND r.relispopulated THEN
      SELECT string_agg(quote_ident(attname) || ' ' || format_type(atttypid, atttypmod), ', '
                        ORDER BY attnum)
        INTO cols FROM pg_attribute WHERE attrelid = r.oid AND attnum > 0 AND NOT attisdropped;
      EXECUTE format(
        'SELECT coalesce(sum(pg_column_size(t.*)), 0)::bigint,
                sha256(convert_to(coalesce(string_agg((t.*)::text, E''\n'' ORDER BY (t.*)::text COLLATE "C"), ''''), ''UTF8''))
           FROM %I.%I t', sch, r.relname) INTO rb, rh;
      bytes := bytes + rb;
      h := sha256(h || sqlchain.utf8(r.relname || '(' || coalesce(cols, '') || ')') || rh);
    ELSE
      h := sha256(h || sqlchain.utf8(r.relname || ':' || r.relkind::text));
    END IF;
  END LOOP;
  FOR r IN
    SELECT p.proname, pg_get_function_identity_arguments(p.oid) AS args, p.prosrc
    FROM pg_proc p WHERE p.pronamespace = ns
    ORDER BY p.proname COLLATE "C", pg_get_function_identity_arguments(p.oid) COLLATE "C"
  LOOP
    bytes := bytes + ovh + octet_length(r.prosrc);
    h := sha256(h || sqlchain.utf8(r.proname || '(' || r.args || ')' || r.prosrc));
  END LOOP;
  hash := sha256(h);
END
$$;

-- Create an account (role, schema, ledger row) in the open block.
CREATE FUNCTION sqlchain.create_account(p_pub bytea, p_credits bigint) RETURNS bigint
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  st sqlchain.chain_state;
  s record;
BEGIN
  IF NOT sqlchain.valid_pub(p_pub) THEN
    RAISE EXCEPTION 'invalid public key %', sqlchain.to_hex(p_pub) USING ERRCODE = 'SQ001';
  END IF;
  UPDATE sqlchain.chain_state SET next_account_id = next_account_id + 1 RETURNING * INTO st;
  EXECUTE format('CREATE ROLE %I NOLOGIN', 'role_' || (st.next_account_id - 1));
  EXECUTE format('CREATE SCHEMA %I AUTHORIZATION %I',
                 'schema_' || (st.next_account_id - 1), 'role_' || (st.next_account_id - 1));
  s := sqlchain.account_state(st.next_account_id - 1);
  INSERT INTO sqlchain.ledger (id, pub, credits, nonce, storage_bytes, rent_per_block,
                               rent_paid_height, state_hash, created_height)
  VALUES (st.next_account_id - 1, p_pub, p_credits, 0, s.bytes, sqlchain.rent_for(s.bytes),
          st.open_height - 1, s.hash, st.open_height);
  RETURN st.next_account_id - 1;
END
$$;

-- Add credits to the account of p_pub, creating it if needed. Returns the account id.
CREATE FUNCTION sqlchain.credit(p_pub bytea, p_amount bigint) RETURNS bigint
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  v_id bigint;
BEGIN
  UPDATE sqlchain.ledger SET credits = credits + p_amount WHERE pub = p_pub RETURNING id INTO v_id;
  IF v_id IS NULL THEN
    v_id := sqlchain.create_account(p_pub, p_amount);
  END IF;
  RETURN v_id;
END
$$;

-- Charge the rent due up to and including block p_height. Callers make sure it is affordable
-- (accounts that cannot pay are deleted when a block is sealed).
CREATE FUNCTION sqlchain.settle_rent(p_id bigint, p_height bigint) RETURNS void
LANGUAGE sql SET search_path = pg_catalog AS $$
  UPDATE sqlchain.ledger
     SET credits = credits - least(credits, (p_height - rent_paid_height) * rent_per_block),
         rent_paid_height = p_height
   WHERE id = p_id AND rent_paid_height < p_height
$$;

-- Credits an account can spend in the open block (rent through the last sealed block deducted).
CREATE FUNCTION sqlchain.spendable(l sqlchain.ledger, p_open_height bigint) RETURNS bigint
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT greatest(0, l.credits - greatest(0, p_open_height - 1 - l.rent_paid_height) * l.rent_per_block)
$$;

-- Delete an account and everything it owns. Objects of other accounts that depend on them
-- (views, foreign keys) are dropped too.
CREATE FUNCTION sqlchain.delete_account(p_id bigint) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
  EXECUTE format('DROP OWNED BY %I CASCADE', 'role_' || p_id);
  EXECUTE format('DROP ROLE %I', 'role_' || p_id);
  DELETE FROM sqlchain.ledger WHERE id = p_id;
END
$$;

-- Ledger commitment: every account row, in id order.
CREATE FUNCTION sqlchain.ledger_hash() RETURNS bytea
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT sha256(coalesce(string_agg(
           sha256(int8send(id) || pub || int8send(credits) || int8send(nonce)
                  || int8send(storage_bytes) || int8send(rent_per_block)
                  || int8send(rent_paid_height) || state_hash),
           ''::bytea ORDER BY id), ''::bytea))
    FROM sqlchain.ledger
$$;

-- Append one entry to the log of the open block.
CREATE FUNCTION sqlchain.log_entry(
  p_ts bigint, p_kind sqlchain.tx_kind, p_acc_id bigint, p_nonce bigint, p_fee bigint,
  p_ref_height bigint, p_fee_to bytea, p_fee_acc bigint, p_to_pub bytea, p_amount bigint,
  p_payload text, p_signature bytea, p_tx_hash bytea, p_status sqlchain.tx_status, p_error text
) RETURNS sqlchain.tx_log
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
  st sqlchain.chain_state;
  e sqlchain.tx_log;
BEGIN
  SELECT * INTO st FROM sqlchain.chain_state FOR UPDATE;
  IF p_ts < st.last_ts THEN
    RAISE EXCEPTION 'entry timestamp % is before the previous one (%)', p_ts, st.last_ts
      USING ERRCODE = 'SQ011';
  END IF;
  e.seq := st.last_seq + 1;
  e.height := st.open_height;
  e.ts := p_ts;
  e.kind := p_kind;
  e.acc_id := p_acc_id;
  e.nonce := p_nonce;
  e.fee := coalesce(p_fee, 0);
  e.ref_height := p_ref_height;
  e.fee_to := p_fee_to;
  e.fee_acc := p_fee_acc;
  e.to_pub := p_to_pub;
  e.amount := p_amount;
  e.payload := p_payload;
  e.payload_hash := CASE WHEN p_payload IS NOT NULL THEN sha256(sqlchain.utf8(p_payload)) END;
  e.signature := p_signature;
  e.tx_hash := p_tx_hash;
  e.status := p_status;
  e.error := p_error;
  e.entry_hash := sqlchain.entry_hash(e.seq, e.ts, e.tx_hash, e.status, e.fee_acc);
  INSERT INTO sqlchain.tx_log VALUES (e.*);
  UPDATE sqlchain.chain_state
     SET last_seq = e.seq, last_ts = e.ts, block_root = sha256(block_root || e.entry_hash);
  RETURN e;
END
$$;

-- A log entry as JSON (bytea as hex), the format of /log and of follower import.
CREATE FUNCTION sqlchain.entry_json(e sqlchain.tx_log) RETURNS jsonb
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT jsonb_strip_nulls(jsonb_build_object(
    'seq', e.seq, 'height', e.height, 'ts', e.ts, 'kind', e.kind, 'acc_id', e.acc_id,
    'nonce', e.nonce, 'fee', e.fee, 'ref_height', e.ref_height,
    'fee_to', sqlchain.to_hex(e.fee_to), 'fee_acc', e.fee_acc, 'to_pub', sqlchain.to_hex(e.to_pub),
    'amount', e.amount, 'payload', e.payload, 'payload_hash', sqlchain.to_hex(e.payload_hash),
    'signature', sqlchain.to_hex(e.signature), 'tx_hash', sqlchain.to_hex(e.tx_hash),
    'status', e.status, 'error', e.error, 'entry_hash', sqlchain.to_hex(e.entry_hash)))
$$;

CREATE FUNCTION sqlchain.block_json(b sqlchain.blocks) RETURNS jsonb
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT jsonb_strip_nulls(jsonb_build_object(
    'height', b.height, 'prev_hash', sqlchain.to_hex(b.prev_hash),
    'tx_root', sqlchain.to_hex(b.tx_root), 'ledger_hash', sqlchain.to_hex(b.ledger_hash),
    'ts', b.ts, 'difficulty', b.difficulty, 'n_entries', b.n_entries,
    'block_hash', sqlchain.to_hex(b.block_hash), 'producer_sig', sqlchain.to_hex(b.producer_sig),
    'miner_pub', sqlchain.to_hex(b.miner_pub),
    'nonce', b.nonce, 'pow_hash', sqlchain.to_hex(b.pow_hash)))
$$;

-- Common checks of every entry point: not from account SQL; READ COMMITTED (each statement must
-- see the transactions committed before the chain lock was taken); right node role.
CREATE FUNCTION sqlchain.entry_guard(p_role text) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
  IF sqlchain_exec.in_sandbox() THEN
    RAISE EXCEPTION 'chain functions cannot be called from transaction SQL' USING ERRCODE = 'SQ008';
  END IF;
  IF current_setting('transaction_isolation') <> 'read committed' THEN
    RAISE EXCEPTION 'chain functions need READ COMMITTED isolation' USING ERRCODE = 'SQ008';
  END IF;
  IF p_role IS NOT NULL AND sqlchain.node_setting('role', 'producer') <> p_role THEN
    RAISE EXCEPTION 'only a % node can do this; this node is a %', p_role,
      sqlchain.node_setting('role', 'producer') USING ERRCODE = 'SQ008';
  END IF;
END
$$;

-- Serialises everything that appends to the log or seals blocks. Held until commit.
CREATE FUNCTION sqlchain.chain_lock() RETURNS void
LANGUAGE sql SET search_path = pg_catalog AS $$
  SELECT pg_advisory_xact_lock(5391290245161926000)
$$;
