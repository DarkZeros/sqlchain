-- SQLChain messaging kit v1.1: posts (docs/MESSAGING.md §3).
--
-- An account that writes in chats runs this file once, as an `exec` transaction. It creates, in
-- its own schema, the table of the messages it writes, in any room:
--
--   posts(id, owner, room, at, body)   readable by everyone: bodies are encrypted with the room's key
--
-- The messages are the writer's own: it pays their rent, and edits or deletes them when it
-- wants. A room (rooms.sql, in the account `owner` that created it) only points to them; a
-- message that is gone reads as deleted there. To post in room <room> of account <owner>, one
-- transaction:
--
--   INSERT INTO posts (id, owner, room, body) VALUES (<id>, <owner>, <room>, '\x…');
--   SELECT schema_<owner>.room_post(<room>, <id>)
--
-- <id> is chosen by the writer (at random) and bound into the encrypted body, with the room and
-- the writer: a body copied to another place, or another account's table, does not decrypt.
-- `owner` and `room` say where the post belongs (as the transaction that wrote it does, in the
-- chain's log), so that the writer can delete its posts of a room with one statement once the
-- room is gone, or it left:
--
--   DELETE FROM posts WHERE owner = <owner> AND room = <room>

CREATE TABLE posts (
  id    bigint      PRIMARY KEY CHECK (id > 0),  -- chosen by the writer, and bound into the body
  owner bigint      NOT NULL,                    -- the room: the account that created it,
  room  bigint      NOT NULL,                    -- and its id there
  at    timestamptz NOT NULL DEFAULT now(),
  body  bytea       NOT NULL CHECK (octet_length(body) BETWEEN 1 AND 32768)
);

GRANT SELECT ON posts TO PUBLIC;
DO $$ BEGIN EXECUTE format('GRANT USAGE ON SCHEMA %I TO PUBLIC', current_schema()); END $$;
