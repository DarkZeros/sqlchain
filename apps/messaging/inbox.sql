-- SQLChain messaging kit v1.1: inbox, for requests (docs/MESSAGING.md §2).
--
-- The way in for accounts that are not in a room with this one yet: contact requests, room
-- invitations. Conversations themselves happen in rooms (rooms.sql, posts.sql). The account that
-- wants to receive requests runs this file once, as an `exec` transaction:
--
--     python -m sqlchaind wallet --key-index 1 exec "$(cat apps/messaging/inbox.sql)"
--
-- It creates, in that account's own schema:
--
--   inbox          the requests received: sender account, block height, time, body
--   contacts       accounts explicitly allowed (or blocked) to write
--   inbox_config   one row: open to everyone or allowed accounts only; size limits
--   send(body)     for everyone: deliver a request. The only way to write to the inbox.
--   inbox_info()   for everyone: version, open or not, maximum body size
--
-- The owner decides who may write: everyone (open, the default) or only the accounts it allowed,
-- and blocks accounts either way. It limits the size of a request, how many a sender may have
-- stored, and how many the inbox stores in all: past that, send() refuses, and the sender still
-- pays its fee. The owner pays the rent of what is stored, so the app deletes requests once it
-- has them.
--
-- Why a function and not `GRANT INSERT ON inbox TO PUBLIC`: a statement on someone else's table
-- fires that table's triggers with the privileges of the account that runs the statement. The
-- sandbox refuses such triggers (docs/ARCHITECTURE.md §5), so the owner could add none. send() is
-- SECURITY DEFINER: it runs as the owner, and so do any triggers. The sender is
-- sqlchain.caller(): the account that signed, when its transaction calls send(), or the account
-- whose function calls it. (Not tx_account(): a function the signer calls could then send
-- requests in the signer's name.)
--
-- Bodies are ciphertext (docs/MESSAGING.md §2): every node operator can read every table.

CREATE TABLE inbox_config (
  one            boolean PRIMARY KEY DEFAULT true CHECK (one),
  open           boolean NOT NULL DEFAULT true,   -- false: only allowed accounts may write
  max_body_bytes int     NOT NULL DEFAULT 4096 CHECK (max_body_bytes > 0),
  max_pending    int     NOT NULL DEFAULT 10 CHECK (max_pending > 0),    -- stored per sender
  max_total      int     NOT NULL DEFAULT 100 CHECK (max_total > 0)      -- stored in all
);
INSERT INTO inbox_config DEFAULT VALUES;

CREATE TABLE contacts (
  acc_id  bigint PRIMARY KEY,
  allowed boolean NOT NULL DEFAULT true           -- false: blocked, even when the inbox is open
);

CREATE TABLE inbox (
  id      bigserial PRIMARY KEY,
  sender  bigint      NOT NULL,                   -- account id that signed the transaction
  height  bigint      NOT NULL,                   -- block the request is in
  sent_at timestamptz NOT NULL,                   -- the transaction's logged time
  body    bytea       NOT NULL
);
CREATE INDEX inbox_sender ON inbox (sender);

CREATE FUNCTION send(p_body bytea) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
  c inbox_config;
  who bigint := sqlchain.caller();
  v_id bigint;
BEGIN
  SELECT * INTO c FROM inbox_config;
  IF who IS NULL THEN
    RAISE EXCEPTION 'send() needs a signed transaction';
  END IF;
  IF p_body IS NULL OR octet_length(p_body) = 0 OR octet_length(p_body) > c.max_body_bytes THEN
    RAISE EXCEPTION 'message body must be 1 to % bytes', c.max_body_bytes;
  END IF;
  IF NOT coalesce((SELECT allowed FROM contacts WHERE acc_id = who), c.open) THEN
    RAISE EXCEPTION 'account % may not write to this inbox', who;
  END IF;
  IF (SELECT count(*) FROM inbox WHERE sender = who) >= c.max_pending THEN
    RAISE EXCEPTION 'too many stored messages from account %', who;
  END IF;
  IF (SELECT count(*) FROM inbox) >= c.max_total THEN
    RAISE EXCEPTION 'this inbox is full';
  END IF;
  INSERT INTO inbox (sender, height, sent_at, body)
  VALUES (who, sqlchain.block_height(), now(), p_body)
  RETURNING id INTO v_id;
  RETURN v_id;
END
$$;

CREATE FUNCTION inbox_info(OUT version text, OUT open boolean, OUT max_body_bytes int)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path FROM CURRENT AS $$
  SELECT '1.1', open, max_body_bytes FROM inbox_config
$$;

-- Tables stay private (no grants); the two functions are public.
REVOKE ALL ON FUNCTION send(bytea), inbox_info() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION send(bytea), inbox_info() TO PUBLIC;
DO $$ BEGIN EXECUTE format('GRANT USAGE ON SCHEMA %I TO PUBLIC', current_schema()); END $$;
