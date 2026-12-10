-- SQLChain messaging kit v1.1: rooms (docs/MESSAGING.md §3).
--
-- An account that creates chats (direct or group) runs this file once, as an `exec` transaction.
-- The messages themselves stay in their writers' posts tables (posts.sql). It creates, in its
-- own schema:
--
--   rooms       the rooms this account created (it owns them), with members, keys and a log:
--   members     who is in each room, and their role: owner, admin or member
--   room_keys   each member's copy of each room key, encrypted to the member's account key
--   room_log    the room's history: pointers (author, post) to messages in the authors' posts
--
-- A room is (owner account, room id). Its history points to messages that stay in their
-- authors' tables: a message whose author deleted it, or whose author's account is gone, reads
-- as deleted. Nothing here is shared ownership: every table has one owner, who pays its rent.
-- Other accounts change the room tables only through the SECURITY DEFINER functions below, which
-- run as the owner and know who calls from sqlchain.caller(): the account that signed, when its
-- transaction calls them, or the account whose function calls them. (Not tx_account(): a
-- function the signer calls could then call these in the signer's name.) They never read other
-- accounts' tables, whose views and expressions would run with them as their caller: the
-- members read the posts themselves (free reads of the authors' posts tables).
--
--   everyone   my_rooms()                         rooms here that the caller is a member of
--   members    room_state(room)                   kind, settings, members, the caller's keys
--              room_read(room, after, limit)      history after a position: (author, post) pointers
--              room_post(room, post)              add a pointer to the caller's post
--              room_leave(room)                   (not the owner)
--   admins     room_add / room_remove / room_rekey / room_set
--   owner      room_create / room_role / room_delete, and everything else: the tables are its own
--
-- Every change of members gives the room a new key (a new epoch), encrypted for the members it
-- then has: a member who left cannot read what follows, one who joined cannot read what came
-- before (room_read starts at the position where it joined). When a member leaves, nobody posts
-- until an admin gives the room a new key (the apps of admins do it when they see rekey_needed).
-- Only admins make keys: a member could give the others copies that do not open, and nothing on
-- the chain can tell (only each member can decrypt its own copy).
--
-- Deleting a room deletes its pointers, keys and members here. The posts stay in their writers'
-- tables, which only their writers can change: each writer's client deletes its posts of a room
-- that is gone (posts.sql). Nothing else could do it safely: a room's owner deleting rows of its
-- members' tables would need their privileges, or run their code in its transaction.

CREATE TABLE rooms (
  id           bigint PRIMARY KEY CHECK (id > 0),  -- chosen by the owner, bound into keys and posts
  kind         text   NOT NULL CHECK (kind IN ('direct', 'group', 'doc')),
  epoch        int    NOT NULL DEFAULT 0 CHECK (epoch >= 0),   -- 0 only while room_create runs
  rekey_needed boolean NOT NULL DEFAULT false,   -- someone left: a new key before the next post
  last_seq     bigint NOT NULL DEFAULT 0,        -- the last position of the room's log
  keep_blocks  bigint CHECK (keep_blocks > 0),   -- pointers older than this are deleted; NULL: kept
  max_posts    int    NOT NULL DEFAULT 1000 CHECK (max_posts > 0),        -- stored per member
  max_members  int    NOT NULL DEFAULT 256 CHECK (max_members BETWEEN 2 AND 1000),
  meta         bytea  CHECK (octet_length(meta) <= 4096),   -- name etc., encrypted with the room key
  created      bigint NOT NULL DEFAULT sqlchain.block_height()
);

CREATE TABLE members (
  room  bigint NOT NULL REFERENCES rooms ON DELETE CASCADE,
  acc   bigint NOT NULL,
  role  text   NOT NULL CHECK (role IN ('owner', 'admin', 'member')),
  since bigint NOT NULL,                         -- log position when it joined: it reads after it
  PRIMARY KEY (room, acc)
);

CREATE TABLE room_keys (
  room    bigint NOT NULL REFERENCES rooms ON DELETE CASCADE,
  epoch   int    NOT NULL,
  acc     bigint NOT NULL,
  wrapped bytea  NOT NULL,
  PRIMARY KEY (room, epoch, acc)
);

CREATE TABLE room_log (
  room   bigint      NOT NULL REFERENCES rooms ON DELETE CASCADE,
  seq    bigint      NOT NULL,
  author bigint      NOT NULL,                   -- the account that signed the post
  post   bigint      NOT NULL,                   -- posts.id in the author's schema
  height bigint      NOT NULL,
  at     timestamptz NOT NULL,
  PRIMARY KEY (room, seq)
);
CREATE INDEX room_log_author ON room_log (room, author);
CREATE INDEX room_log_height ON room_log (room, height);

-- The role of account p_acc in room p_room, or NULL.
CREATE FUNCTION room_role_of(p_room bigint, p_acc bigint) RETURNS text
LANGUAGE sql STABLE SET search_path FROM CURRENT AS $$
  SELECT role FROM members WHERE room = p_room AND acc = p_acc
$$;

-- Members whose account no longer exists (rent ran out) leave their rooms: nobody can encrypt
-- a key for them. Account ids are never reused.
CREATE FUNCTION room_drop_gone(p_room bigint) RETURNS void
LANGUAGE sql SET search_path FROM CURRENT AS $$
  DELETE FROM room_keys k WHERE k.room = p_room
     AND NOT EXISTS (SELECT FROM sqlchain.ledger l WHERE l.id = k.acc);
  DELETE FROM members m WHERE m.room = p_room AND m.role <> 'owner'
     AND NOT EXISTS (SELECT FROM sqlchain.ledger l WHERE l.id = m.acc);
$$;

-- A new key for room p_room: epoch p_epoch (the next one), one copy for each member, in p_accs
-- order. The copies must be for exactly the room's members: the function cannot check what they
-- hold (only the members can decrypt them), but it makes sure nobody is left out or added.
CREATE FUNCTION room_put_keys(p_room bigint, p_epoch int, p_accs bigint[], p_wraps bytea[], p_meta bytea)
RETURNS void LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
DECLARE
  r rooms;
BEGIN
  SELECT * INTO r FROM rooms WHERE id = p_room FOR UPDATE;
  IF p_epoch IS DISTINCT FROM r.epoch + 1 THEN
    RAISE EXCEPTION 'the next key of room % is epoch %', p_room, r.epoch + 1;
  END IF;
  IF p_accs IS NULL OR p_wraps IS NULL OR cardinality(p_accs) <> cardinality(p_wraps)
     OR array_position(p_wraps, NULL) IS NOT NULL
     OR EXISTS (SELECT FROM unnest(p_wraps) w WHERE octet_length(w) NOT BETWEEN 1 AND 256)
     OR ARRAY(SELECT DISTINCT a FROM unnest(p_accs) a ORDER BY a)
        IS DISTINCT FROM ARRAY(SELECT acc FROM members WHERE room = p_room ORDER BY acc)
     OR cardinality(p_accs) <> (SELECT count(*) FROM members WHERE room = p_room) THEN
    RAISE EXCEPTION 'room % needs one key copy for each of its members', p_room;
  END IF;
  INSERT INTO room_keys (room, epoch, acc, wrapped)
  SELECT p_room, p_epoch, a, w FROM unnest(p_accs, p_wraps) AS x(a, w);
  UPDATE rooms SET epoch = p_epoch, rekey_needed = false, meta = coalesce(p_meta, meta)
   WHERE id = p_room;
END
$$;

-- Everyone ----------------------------------------------------------------------------------

CREATE FUNCTION my_rooms() RETURNS TABLE (room bigint, kind text, role text, epoch int, last_seq bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path FROM CURRENT AS $$
  SELECT r.id, r.kind, m.role, r.epoch, r.last_seq
    FROM rooms r JOIN members m ON m.room = r.id
   WHERE m.acc = sqlchain.caller()
   ORDER BY r.id
$$;

-- Members -----------------------------------------------------------------------------------

-- The room as the caller may see it: settings, members (with their keys from the ledger) and
-- the caller's own copies of the room keys.
CREATE FUNCTION room_state(p_room bigint) RETURNS jsonb
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
  who bigint := sqlchain.caller();
  m members;
  r rooms;
BEGIN
  SELECT * INTO m FROM members WHERE room = p_room AND acc = who;
  IF m.acc IS NULL THEN
    RAISE EXCEPTION 'account % is not a member of room %', who, p_room;
  END IF;
  SELECT * INTO r FROM rooms WHERE id = p_room;
  RETURN jsonb_build_object(
    'room', r.id, 'kind', r.kind, 'epoch', r.epoch, 'rekey_needed', r.rekey_needed,
    'last_seq', r.last_seq, 'keep_blocks', r.keep_blocks, 'max_posts', r.max_posts,
    'max_members', r.max_members, 'created', r.created,
    'meta', CASE WHEN r.meta IS NULL THEN NULL ELSE encode(r.meta, 'hex') END,
    'role', m.role, 'since', m.since,
    'members', (SELECT jsonb_agg(jsonb_build_object(
                  'acc', x.acc, 'role', x.role, 'since', x.since,
                  'pub', (SELECT encode(l.pub, 'hex') FROM sqlchain.ledger l WHERE l.id = x.acc))
                  ORDER BY x.acc) FROM members x WHERE x.room = p_room),
    'keys', (SELECT coalesce(jsonb_agg(jsonb_build_object('epoch', k.epoch, 'wrapped', encode(k.wrapped, 'hex'))
                    ORDER BY k.epoch), '[]') FROM room_keys k WHERE k.room = p_room AND k.acc = who));
END
$$;

-- The room's history after position p_after (and after the caller joined), oldest first: where
-- each message is (author, post). The members read the bodies from the authors' posts tables; a
-- post that is not there was deleted.
CREATE FUNCTION room_read(p_room bigint, p_after bigint DEFAULT 0, p_limit int DEFAULT 200)
RETURNS TABLE (seq bigint, author bigint, post bigint, height bigint, at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
  who bigint := sqlchain.caller();
  since bigint;
BEGIN
  SELECT m.since INTO since FROM members m WHERE m.room = p_room AND m.acc = who;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'account % is not a member of room %', who, p_room;
  END IF;
  RETURN QUERY SELECT l.seq, l.author, l.post, l.height, l.at FROM room_log l
                WHERE l.room = p_room AND l.seq > greatest(coalesce(p_after, 0), since)
                ORDER BY l.seq LIMIT least(greatest(coalesce(p_limit, 200), 1), 1000);
END
$$;

-- Add the caller's post p_post to the room's history. The caller writes the post in its own
-- table in the same transaction (posts.sql). Whether it did is not checked here: reading the
-- caller's table would run its expressions with this function as their caller. A pointer to
-- nothing reads as a deleted message, and counts in the caller's max_posts.
CREATE FUNCTION room_post(p_room bigint, p_post bigint) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
  who bigint := sqlchain.caller();
  r rooms;
BEGIN
  IF who IS NULL THEN
    RAISE EXCEPTION 'room_post() needs a signed transaction';
  END IF;
  IF room_role_of(p_room, who) IS NULL THEN
    RAISE EXCEPTION 'account % is not a member of room %', who, p_room;
  END IF;
  IF p_post IS NULL THEN
    RAISE EXCEPTION 'which post?';
  END IF;
  SELECT * INTO r FROM rooms WHERE id = p_room FOR UPDATE;
  IF r.rekey_needed THEN
    RAISE EXCEPTION 'room % needs a new key first (someone left)', p_room;
  END IF;
  IF r.keep_blocks IS NOT NULL THEN
    DELETE FROM room_log WHERE room = p_room AND height < sqlchain.block_height() - r.keep_blocks;
  END IF;
  IF (SELECT count(*) FROM room_log WHERE room = p_room AND author = who) >= r.max_posts THEN
    RAISE EXCEPTION 'account % has % stored posts in room %: the most', who, r.max_posts, p_room;
  END IF;
  UPDATE rooms SET last_seq = last_seq + 1 WHERE id = p_room RETURNING last_seq INTO r.last_seq;
  INSERT INTO room_log (room, seq, author, post, height, at)
  VALUES (p_room, r.last_seq, who, p_post, sqlchain.block_height(), now());
  RETURN r.last_seq;
END
$$;

CREATE FUNCTION room_leave(p_room bigint) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
  who bigint := sqlchain.caller();
  mine text := room_role_of(p_room, who);
BEGIN
  IF mine IS NULL THEN
    RAISE EXCEPTION 'account % is not a member of room %', who, p_room;
  ELSIF mine = 'owner' THEN
    RAISE EXCEPTION 'the owner does not leave its room: it deletes it';
  END IF;
  DELETE FROM members WHERE room = p_room AND acc = who;
  DELETE FROM room_keys WHERE room = p_room AND acc = who;
  UPDATE rooms SET rekey_needed = true WHERE id = p_room;
END
$$;

-- Admins (and the owner) --------------------------------------------------------------------

-- Add account p_acc as p_role ('member'; 'admin' only by the owner) with a new key for all.
CREATE FUNCTION room_add(p_room bigint, p_acc bigint, p_role text, p_epoch int, p_accs bigint[],
                         p_wraps bytea[], p_meta bytea DEFAULT NULL) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
  who bigint := sqlchain.caller();
  mine text := room_role_of(p_room, who);
  r rooms;
BEGIN
  IF mine IS NULL OR mine = 'member' THEN
    RAISE EXCEPTION 'only admins of room % add members', p_room;
  END IF;
  IF p_role IS DISTINCT FROM 'member' AND NOT (p_role = 'admin' AND mine = 'owner') THEN
    RAISE EXCEPTION 'role % cannot be given by %', p_role, mine;
  END IF;
  SELECT * INTO r FROM rooms WHERE id = p_room FOR UPDATE;
  IF r.kind = 'direct' THEN
    RAISE EXCEPTION 'a direct room has its two members only';
  END IF;
  IF NOT EXISTS (SELECT FROM sqlchain.ledger WHERE id = p_acc) THEN
    RAISE EXCEPTION 'account % does not exist', p_acc;
  END IF;
  IF room_role_of(p_room, p_acc) IS NOT NULL THEN
    RAISE EXCEPTION 'account % is already in room %', p_acc, p_room;
  END IF;
  PERFORM room_drop_gone(p_room);
  IF (SELECT count(*) FROM members WHERE room = p_room) >= r.max_members THEN
    RAISE EXCEPTION 'room % has % members: the most', p_room, r.max_members;
  END IF;
  INSERT INTO members (room, acc, role, since) VALUES (p_room, p_acc, p_role, r.last_seq);
  PERFORM room_put_keys(p_room, p_epoch, p_accs, p_wraps, p_meta);
END
$$;

-- Remove account p_acc (admins remove members; the owner anyone but itself), with a new key
-- for those who stay.
CREATE FUNCTION room_remove(p_room bigint, p_acc bigint, p_epoch int, p_accs bigint[],
                            p_wraps bytea[], p_meta bytea DEFAULT NULL) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
  who bigint := sqlchain.caller();
  mine text := room_role_of(p_room, who);
  theirs text := room_role_of(p_room, p_acc);
BEGIN
  IF mine IS NULL OR mine = 'member' THEN
    RAISE EXCEPTION 'only admins of room % remove members', p_room;
  END IF;
  IF theirs IS NULL THEN
    RAISE EXCEPTION 'account % is not in room %', p_acc, p_room;
  END IF;
  IF theirs = 'owner' OR (theirs = 'admin' AND mine <> 'owner') THEN
    RAISE EXCEPTION 'a % cannot remove the %', mine, theirs;
  END IF;
  PERFORM 1 FROM rooms WHERE id = p_room FOR UPDATE;
  DELETE FROM members WHERE room = p_room AND acc = p_acc;
  DELETE FROM room_keys WHERE room = p_room AND acc = p_acc;
  PERFORM room_drop_gone(p_room);
  PERFORM room_put_keys(p_room, p_epoch, p_accs, p_wraps, p_meta);
END
$$;

-- A new key for the room's members (after someone left, or at any time).
CREATE FUNCTION room_rekey(p_room bigint, p_epoch int, p_accs bigint[], p_wraps bytea[],
                           p_meta bytea DEFAULT NULL) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
  mine text := room_role_of(p_room, sqlchain.caller());
BEGIN
  IF mine IS NULL OR mine = 'member' THEN
    RAISE EXCEPTION 'only admins of room % change its key', p_room;
  END IF;
  PERFORM room_drop_gone(p_room);
  PERFORM room_put_keys(p_room, p_epoch, p_accs, p_wraps, p_meta);
END
$$;

-- Settings: how long pointers are kept (NULL: always), stored posts per member, the name.
CREATE FUNCTION room_set(p_room bigint, p_keep_blocks bigint, p_max_posts int, p_meta bytea)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
  mine text := room_role_of(p_room, sqlchain.caller());
BEGIN
  IF mine IS NULL OR mine = 'member' THEN
    RAISE EXCEPTION 'only admins of room % change its settings', p_room;
  END IF;
  UPDATE rooms SET keep_blocks = p_keep_blocks, max_posts = coalesce(p_max_posts, max_posts),
                   meta = coalesce(p_meta, meta)
   WHERE id = p_room;
  IF p_keep_blocks IS NOT NULL THEN
    DELETE FROM room_log WHERE room = p_room AND height < sqlchain.block_height() - p_keep_blocks;
  END IF;
END
$$;

-- The owner -----------------------------------------------------------------------------------

-- Room p_room (an id the owner chose, at random) with its first members (p_accs, the owner
-- included) and their copies of key epoch 1. A direct room has the owner and one other account,
-- for good.
CREATE FUNCTION room_create(p_room bigint, p_kind text, p_accs bigint[], p_wraps bytea[],
                            p_meta bytea DEFAULT NULL, p_keep_blocks bigint DEFAULT NULL) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
  me bigint := substr(current_user, 6)::bigint;
  v_id bigint;
BEGIN
  IF sqlchain.caller() IS DISTINCT FROM me THEN
    RAISE EXCEPTION 'only account % creates rooms here', me;
  END IF;
  IF NOT (me = ANY (coalesce(p_accs, '{}'))) THEN
    RAISE EXCEPTION 'the owner is a member of its rooms';
  END IF;
  IF EXISTS (SELECT FROM unnest(p_accs) a WHERE NOT EXISTS (SELECT FROM sqlchain.ledger WHERE id = a)) THEN
    RAISE EXCEPTION 'every member must be an account';
  END IF;
  IF p_kind = 'direct' AND (SELECT count(DISTINCT a) FROM unnest(p_accs) a) <> 2 THEN
    RAISE EXCEPTION 'a direct room has two members';
  END IF;
  INSERT INTO rooms (id, kind, epoch, meta, keep_blocks) VALUES (p_room, p_kind, 0, p_meta, p_keep_blocks)
  RETURNING id INTO v_id;
  INSERT INTO members (room, acc, role, since)
  SELECT DISTINCT v_id, a, CASE WHEN a = me THEN 'owner' ELSE 'member' END, 0 FROM unnest(p_accs) a;
  IF (SELECT count(*) FROM members WHERE room = v_id) > (SELECT max_members FROM rooms WHERE id = v_id) THEN
    RAISE EXCEPTION 'too many members';
  END IF;
  PERFORM room_put_keys(v_id, 1, p_accs, p_wraps, NULL);
  RETURN v_id;
END
$$;

-- Make an admin a member or a member an admin.
CREATE FUNCTION room_role(p_room bigint, p_acc bigint, p_role text) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
BEGIN
  IF room_role_of(p_room, sqlchain.caller()) IS DISTINCT FROM 'owner' THEN
    RAISE EXCEPTION 'only the owner of room % changes roles', p_room;
  END IF;
  IF p_role NOT IN ('admin', 'member') OR room_role_of(p_room, p_acc) NOT IN ('admin', 'member') THEN
    RAISE EXCEPTION 'account % cannot be made %', p_acc, p_role;
  END IF;
  UPDATE members SET role = p_role WHERE room = p_room AND acc = p_acc;
END
$$;

CREATE FUNCTION room_delete(p_room bigint) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
BEGIN
  IF room_role_of(p_room, sqlchain.caller()) IS DISTINCT FROM 'owner' THEN
    RAISE EXCEPTION 'only the owner of room % deletes it', p_room;
  END IF;
  DELETE FROM rooms WHERE id = p_room;
END
$$;

-- Privileges: posts readable by everyone (ciphertext); the room tables by nobody but the owner;
-- the functions above for everyone (they check who calls), the helpers for nobody.
REVOKE ALL ON FUNCTION room_role_of(bigint, bigint), room_drop_gone(bigint),
  room_put_keys(bigint, int, bigint[], bytea[], bytea), my_rooms(), room_state(bigint),
  room_read(bigint, bigint, int), room_post(bigint, bigint), room_leave(bigint),
  room_add(bigint, bigint, text, int, bigint[], bytea[], bytea),
  room_remove(bigint, bigint, int, bigint[], bytea[], bytea),
  room_rekey(bigint, int, bigint[], bytea[], bytea), room_set(bigint, bigint, int, bytea),
  room_create(bigint, text, bigint[], bytea[], bytea, bigint), room_role(bigint, bigint, text),
  room_delete(bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION my_rooms(), room_state(bigint), room_read(bigint, bigint, int),
  room_post(bigint, bigint), room_leave(bigint),
  room_add(bigint, bigint, text, int, bigint[], bytea[], bytea),
  room_remove(bigint, bigint, int, bigint[], bytea[], bytea),
  room_rekey(bigint, int, bigint[], bytea[], bytea), room_set(bigint, bigint, int, bytea),
  room_create(bigint, text, bigint[], bytea[], bytea, bigint), room_role(bigint, bigint, text),
  room_delete(bigint) TO PUBLIC;
DO $$ BEGIN EXECUTE format('GRANT USAGE ON SCHEMA %I TO PUBLIC', current_schema()); END $$;
