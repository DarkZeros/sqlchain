-- SQLChain node schema, part 2: helpers, encoding, accounts, rent, account state.
--
-- Error codes (SQLSTATE class SQ), mapped to HTTP errors by the API daemon:
--   SQ001 malformed transaction     SQ002 bad signature          SQ003 unknown account
--   SQ004 stale (nonce used, query window passed)                SQ005 nonce ahead (pool it)
--   SQ006 fee too low               SQ007 not enough credits     SQ008 not allowed on this node
--   SQ009 duplicate transaction     SQ010 bad block submission   SQ011 invalid block
--   SQ012 block does not extend this node's chain                 SQ013 timed out (not included)
--   SQ014 block dated too far ahead of this node's clock (not yet)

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

-- A hash as an unsigned big-endian number.
CREATE FUNCTION sqlchain.hash_number(h bytea) RETURNS numeric
LANGUAGE plpgsql IMMUTABLE STRICT SET search_path = pg_catalog AS $$
DECLARE
  n numeric := 0;
BEGIN
  FOR i IN 0 .. length(h) - 1 LOOP
    n := n * 256 + get_byte(h, i);
  END LOOP;
  RETURN n;
END
$$;

-- Proof of work: difficulty is the expected number of hashes per block, and pow_hash must be
-- below 2^256 / difficulty (as a 256-bit big-endian number).
CREATE FUNCTION sqlchain.meets_difficulty(p_pow bytea, p_difficulty bigint) RETURNS boolean
LANGUAGE sql IMMUTABLE STRICT SET search_path = pg_catalog AS $$
  SELECT p_difficulty >= 1 AND length(p_pow) = 32
     AND sqlchain.hash_number(p_pow) * p_difficulty
         < 115792089237316195423570985008687907853269984665640564039457584007913129639936  -- 2^256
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

-- Header hash (D4): every header field but n_entries. ledger_hash is the state hash of the
-- database after the block (balances, nonces, rent and the content hash of every account).
CREATE FUNCTION sqlchain.block_hash(
  p_height bigint, p_prev_hash bytea, p_tx_root bytea, p_ledger_hash bytea, p_ts bigint,
  p_difficulty bigint, p_server_pub bytea, p_miner_pub bytea
) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT sha256(sqlchain.utf8('SQLCHAIN/block/v3') || int8send(p_height) || p_prev_hash || p_tx_root
                || p_ledger_hash || int8send(p_ts) || int8send(p_difficulty) || p_server_pub
                || p_miner_pub)
$$;

-- What the server that built a block signs: it vouches for the entries and the state after them.
CREATE FUNCTION sqlchain.seal_message(p_block_hash bytea) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT sqlchain.utf8('SQLCHAIN/seal/v2') || p_block_hash
$$;

-- The proof of work, as computed by miner.py. It is also the block's id (prev_hash, chain_id).
CREATE FUNCTION sqlchain.pow_hash(p_block_hash bytea, p_nonce bigint) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT sha256(p_block_hash || int8send(p_nonce))
$$;

-- Expected number of hashes to mine a block: what fork choice adds up (heaviest chain wins).
-- That is the difficulty itself.
CREATE FUNCTION sqlchain.block_work(p_difficulty bigint) RETURNS numeric
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT p_difficulty::numeric
$$;

-- Is p_sig (r || s, 64 bytes) a secp256k1 ECDSA signature of sha256(p_msg) by p_pub (33 bytes
-- compressed or 64 uncompressed)? False for a malformed key or signature, and for NULL. Account
-- SQL may call it too (e.g. signed messages between users).
CREATE FUNCTION sqlchain.verify_signature(p_pub bytea, p_msg bytea, p_sig bytea) RETURNS boolean
LANGUAGE sql IMMUTABLE PARALLEL SAFE SECURITY DEFINER SET search_path = pg_catalog AS $$
  SELECT coalesce(sqlchain_exec.verify_secp256k1(p_pub, p_msg, p_sig), false)
$$;

-- Functions for account SQL --------------------------------------------------------------------

-- Height of the block the running transaction belongs to.
CREATE FUNCTION sqlchain.block_height() RETURNS bigint
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT open_height FROM sqlchain.chain_state
$$;

-- Account that signed the running transaction (NULL outside transactions). It does not change
-- inside SECURITY DEFINER functions: a function that the signer calls, and every function that
-- one calls, sees the same account. Not for deciding what a caller may do: see caller().
CREATE FUNCTION sqlchain.tx_account() RETURNS bigint
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog AS $$
  SELECT sqlchain_exec.sandbox_account()
$$;

-- Account whose code called the running SECURITY DEFINER function: the signer when the
-- transaction's own SQL (or a function of the signer's) called it, the owner of the calling
-- function when another account's function did. NULL for free reads, when a chain function
-- called, and inside foreign key checks and actions. A function that acts for its caller (an
-- inbox, a room) checks this account: with tx_account(), any account whose function the signer
-- calls could call it again in the signer's name.
CREATE FUNCTION sqlchain.caller() RETURNS bigint
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog AS $$
  SELECT sqlchain_exec.caller()
$$;

-- Accounts -------------------------------------------------------------------------------------

CREATE FUNCTION sqlchain.rent_for(p_bytes bigint) RETURNS bigint
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT (p_bytes * sqlchain.cfg('rent_per_kib_block') + 1023) / 1024
$$;

-- Account of a schema (schema_<id>) or of a role (role_<id>); NULL for any other.
CREATE FUNCTION sqlchain.name_account(p_name name, p_prefix text) RETURNS bigint
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT CASE WHEN p_name ~ ('^' || p_prefix || '_[1-9][0-9]{0,17}$')
              THEN substr(p_name, length(p_prefix) + 2)::bigint END
$$;

-- Logical size and content hash of an account's schema. Every node computes the same values
-- from the same contents: each table's rows are hashed in their text form, with fixed output
-- settings, as a set (the SHA-256 of their sorted SHA-256 digests); with them the definitions
-- that change what later transactions do (privileges, views, indexes, constraints, triggers,
-- sequence positions, functions, types). Physical sizes are not included: the size is that of the
-- rows uncompressed, which every node computes alike.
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
  def text;
  rb bigint;
  rh bytea;
BEGIN
  bytes := sqlchain.cfg('account_overhead_bytes');
  SELECT oid INTO ns FROM pg_namespace WHERE nspname = sch;
  IF ns IS NULL THEN
    hash := sha256(''::bytea);
    RETURN;
  END IF;
  h := sqlchain.utf8(coalesce((SELECT nspacl::text FROM pg_namespace WHERE oid = ns), ''));
  FOR r IN
    SELECT c.oid, c.relname, c.relkind, c.relispopulated, coalesce(c.relacl::text, '') AS acl
      FROM pg_class c
     WHERE c.relnamespace = ns ORDER BY c.relname COLLATE "C"
  LOOP
    bytes := bytes + ovh;
    def := CASE r.relkind
             WHEN 'v' THEN pg_get_viewdef(r.oid)
             WHEN 'm' THEN pg_get_viewdef(r.oid)
             WHEN 'i' THEN pg_get_indexdef(r.oid)
             ELSE '' END;
    IF r.relkind = 'S' THEN
      EXECUTE format('SELECT last_value || '':'' || is_called FROM %I.%I', sch, r.relname) INTO def;
    END IF;
    def := def
      || coalesce((SELECT string_agg(conname || ' ' || pg_get_constraintdef(oid), E'\n' ORDER BY conname COLLATE "C")
                     FROM pg_constraint WHERE conrelid = r.oid), '')
      || coalesce((SELECT string_agg(tgname || ' ' || pg_get_triggerdef(oid) || ' ' || tgenabled::text, E'\n'
                                     ORDER BY tgname COLLATE "C")
                     FROM pg_trigger WHERE tgrelid = r.oid AND NOT tgisinternal), '');
    IF r.relkind IN ('r', 'm') AND r.relispopulated THEN
      SELECT string_agg(quote_ident(attname) || ' ' || format_type(atttypid, atttypmod)
                        || CASE WHEN attnotnull THEN ' not null' ELSE '' END, ', ' ORDER BY attnum)
        INTO cols FROM pg_attribute WHERE attrelid = r.oid AND attnum > 0 AND NOT attisdropped;
      -- The rows, in any order (sqlchain_exec.set_hash), and their size with nothing compressed
      -- (sqlchain_exec.row_bytes): compressed sizes differ between nodes. ONLY: a child table's
      -- rows are its own.
      EXECUTE format(
        'SELECT coalesce(sum(sqlchain_exec.row_bytes(t.*)), 0)::bigint,
                sqlchain_exec.set_hash((t.*)::text)
           FROM ONLY %I.%I t', sch, r.relname) INTO rb, rh;
      bytes := bytes + rb;
      h := sha256(h || sqlchain.utf8(r.relname || '(' || coalesce(cols, '') || ')' || r.acl || def) || rh);
    ELSE
      h := sha256(h || sqlchain.utf8(r.relname || ':' || r.relkind::text || r.acl || def));
    END IF;
  END LOOP;
  FOR r IN
    SELECT p.proname, pg_get_function_identity_arguments(p.oid) AS args, p.prosrc,
           pg_get_function_result(p.oid) AS result, p.prosecdef, p.provolatile,
           coalesce(p.proacl::text, '') AS acl
    FROM pg_proc p WHERE p.pronamespace = ns
    ORDER BY p.proname COLLATE "C", pg_get_function_identity_arguments(p.oid) COLLATE "C"
  LOOP
    bytes := bytes + ovh + octet_length(r.prosrc);
    h := sha256(h || sqlchain.utf8(r.proname || '(' || r.args || ')' || coalesce(r.result, '')
                                   || r.prosecdef::text || r.provolatile::text || r.acl || r.prosrc));
  END LOOP;
  -- Types that are not a table's row type (enums, domains, ranges, composite types).
  FOR r IN
    SELECT t.typname, t.typtype, format_type(t.typbasetype, t.typtypmod) AS base,
           coalesce(t.typacl::text, '') AS acl,
           (SELECT string_agg(enumlabel, ',' ORDER BY enumsortorder) FROM pg_enum WHERE enumtypid = t.oid) AS labels
      FROM pg_type t
     WHERE t.typnamespace = ns AND t.typtype IN ('c', 'd', 'e', 'r', 'm')
       AND (t.typrelid = 0 OR (SELECT relkind FROM pg_class WHERE oid = t.typrelid) = 'c')
     ORDER BY t.typname COLLATE "C"
  LOOP
    h := sha256(h || sqlchain.utf8('type ' || r.typname || ':' || r.typtype::text || coalesce(r.base, '')
                                   || r.acl || coalesce(r.labels, '')));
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
  -- Roles are shared by every database of the cluster (the live database and its checkpoint
  -- copies), and never dropped: another copy may have created this one already.
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'role_' || (st.next_account_id - 1)) THEN
    BEGIN
      EXECUTE format('CREATE ROLE %I NOLOGIN', 'role_' || (st.next_account_id - 1));
    EXCEPTION WHEN duplicate_object OR unique_violation THEN
      NULL;                                -- created meanwhile in another copy
    END;
  END IF;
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

-- Delete an account and everything it owns in this database. Objects of other accounts that
-- depend on them (views, foreign keys) are dropped too. The role stays (see create_account);
-- account ids are never reused.
CREATE FUNCTION sqlchain.delete_account(p_id bigint) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
  EXECUTE format('DROP OWNED BY %I CASCADE', 'role_' || p_id);
  DELETE FROM sqlchain.ledger WHERE id = p_id;
  DELETE FROM sqlchain.account_marks WHERE acc_id = p_id;
END
$$;

-- Ledger commitment, the state hash of the database: every account row (with the content hash
-- of its schema, account_state), in id order.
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
  e.signature := p_signature;
  e.tx_hash := p_tx_hash;
  e.status := p_status;
  e.error := p_error;
  INSERT INTO sqlchain.tx_log VALUES (e.*);
  UPDATE sqlchain.chain_state
     SET last_seq = e.seq, last_ts = e.ts,
         block_root = sha256(block_root || sqlchain.entry_hash(e.seq, e.ts, e.tx_hash, e.status, e.fee_acc));
  RETURN e;
END
$$;

-- A log entry as JSON (bytea as hex), the format of /log and of block import. payload_hash and
-- entry_hash are not stored: they are computed here (payload_hash only while the payload is kept).
CREATE FUNCTION sqlchain.entry_json(e sqlchain.tx_log) RETURNS jsonb
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT jsonb_strip_nulls(jsonb_build_object(
    'seq', e.seq, 'height', e.height, 'ts', e.ts, 'kind', e.kind, 'acc_id', e.acc_id,
    'nonce', e.nonce, 'fee', e.fee, 'ref_height', e.ref_height,
    'fee_to', sqlchain.to_hex(e.fee_to), 'fee_acc', e.fee_acc, 'to_pub', sqlchain.to_hex(e.to_pub),
    'amount', e.amount, 'payload', e.payload,
    'payload_hash', sqlchain.to_hex(sha256(sqlchain.utf8(e.payload))),
    'signature', sqlchain.to_hex(e.signature), 'tx_hash', sqlchain.to_hex(e.tx_hash),
    'status', e.status, 'error', e.error,
    'entry_hash', sqlchain.to_hex(sqlchain.entry_hash(e.seq, e.ts, e.tx_hash, e.status, e.fee_acc))))
$$;

CREATE FUNCTION sqlchain.block_json(b sqlchain.blocks) RETURNS jsonb
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
  SELECT jsonb_strip_nulls(jsonb_build_object(
    'height', b.height, 'prev_hash', sqlchain.to_hex(b.prev_hash),
    'tx_root', sqlchain.to_hex(b.tx_root), 'ledger_hash', sqlchain.to_hex(b.ledger_hash),
    'ts', b.ts, 'difficulty', b.difficulty, 'n_entries', b.n_entries,
    'server_pub', sqlchain.to_hex(b.server_pub), 'miner_pub', sqlchain.to_hex(b.miner_pub),
    'block_hash', sqlchain.to_hex(b.block_hash), 'chain_work', b.chain_work,
    'server_sig', sqlchain.to_hex(b.server_sig), 'nonce', b.nonce,
    'pow_hash', sqlchain.to_hex(b.pow_hash)))
$$;

-- Common checks of every entry point: not from account SQL; READ COMMITTED (each statement must
-- see the transactions committed before the chain lock was taken).
CREATE FUNCTION sqlchain.entry_guard() RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
  IF sqlchain_exec.in_sandbox() THEN
    RAISE EXCEPTION 'chain functions cannot be called from transaction SQL' USING ERRCODE = 'SQ008';
  END IF;
  IF current_setting('transaction_isolation') <> 'read committed' THEN
    RAISE EXCEPTION 'chain functions need READ COMMITTED isolation' USING ERRCODE = 'SQ008';
  END IF;
END
$$;

-- Serialises everything that appends to the log or seals blocks. Held until commit.
CREATE FUNCTION sqlchain.chain_lock() RETURNS void
LANGUAGE sql SET search_path = pg_catalog AS $$
  SELECT pg_advisory_xact_lock(5391290245161926000)
$$;


-- Sequences and trial runs ---------------------------------------------------------------------
-- Templates and dry runs execute transactions in a subtransaction that is rolled back. nextval()
-- is not transactional, so the positions of the accounts' sequences are saved before and put
-- back after: otherwise this node's next blocks would number rows differently from the others.
-- Callers hold the chain lock, so no block import runs in between.

CREATE FUNCTION sqlchain.sequence_state() RETURNS jsonb
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
  SELECT coalesce(jsonb_object_agg(c.oid::text, jsonb_build_array(s.last_value, s.is_called)), '{}')
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace,
         pg_get_sequence_data(c.oid) s
   WHERE c.relkind = 'S' AND n.nspname LIKE 'schema\_%'
$$;

CREATE FUNCTION sqlchain.restore_sequences(p_state jsonb) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
  -- Sequences dropped since are skipped (the join); only those that moved are set.
  PERFORM setval(c.oid::regclass, (j.value ->> 0)::bigint, (j.value ->> 1)::boolean)
     FROM jsonb_each(p_state) j
     JOIN pg_class c ON c.oid = j.key::oid AND c.relkind = 'S',
          pg_get_sequence_data(c.oid) s
    WHERE s.last_value IS DISTINCT FROM (j.value ->> 0)::bigint
       OR s.is_called IS DISTINCT FROM (j.value ->> 1)::boolean;
END
$$;
