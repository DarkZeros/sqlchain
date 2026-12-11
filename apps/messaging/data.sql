-- SQLChain messaging kit v1.1: data (docs/MESSAGING.md §5).
--
-- An account that keeps documents (text, pictures, files) or links on the chain, and shares them,
-- runs this file once, as an `exec` transaction. It creates, in its own schema, two tables that
-- only it writes and everyone may read:
--
--   items         each item encrypted with its own key (derived from the owner's key, the item
--                 id and its version). Only the owner and those it shared the key with read it.
--   item_shares   an item's key encrypted for one account. A row's lookup is a value only the
--                 owner and that account can compute for that item and version: the table does
--                 not say who an item is shared with.
--
-- Sharing is read-only: the owner writes, pays the rent and can stop sharing (a new version, a
-- new key, shared again with the others). Documents that several accounts edit are rooms of
-- kind 'doc' (rooms.sql): each edit is a post of its writer.
-- Storage costs rent every block: a document is one row of at most 30 KiB. A larger file can stay
-- elsewhere, as a link item with its address (and key) encrypted here.

CREATE TABLE items (
  id      bytea PRIMARY KEY CHECK (octet_length(id) = 16),
  version int   NOT NULL CHECK (version > 0),
  body    bytea NOT NULL CHECK (octet_length(body) <= 30720)
);

CREATE TABLE item_shares (
  lookup  bytea PRIMARY KEY CHECK (octet_length(lookup) = 16),
  wrapped bytea NOT NULL CHECK (octet_length(wrapped) <= 256)
);

GRANT SELECT ON items, item_shares TO PUBLIC;
DO $$ BEGIN EXECUTE format('GRANT USAGE ON SCHEMA %I TO PUBLIC', current_schema()); END $$;
