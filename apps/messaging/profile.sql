-- SQLChain messaging kit v1.1: profile (docs/MESSAGING.md §4).
--
-- An account that shows others who it is runs this file once, as an `exec` transaction. It
-- creates, in its own schema, two tables that only it writes and everyone may read:
--
--   profile        one row per level: 0, for everyone, in clear (UTF-8 JSON); 1, for the
--                  contacts the owner chose, encrypted with that level's key of the given epoch.
--                  The third level, only the owner, lives in its vault, never here.
--   profile_keys   the level-1 key encrypted for each of those contacts. A row's lookup is a
--                  value only the owner and that contact can compute (from their two keys), so
--                  the table does not say who the contacts are, only how many there are.
--
-- To stop sharing with someone, the owner moves to a new epoch: a new key, encrypted for the
-- contacts that stay, and the level-1 row encrypted again. What was already read stays read.
-- There are no functions: other accounts can only read, and the owner writes with plain SQL.

CREATE TABLE profile (
  level smallint PRIMARY KEY CHECK (level IN (0, 1)),
  epoch int      NOT NULL DEFAULT 0 CHECK (epoch >= 0),
  body  bytea    NOT NULL CHECK (octet_length(body) <= 16384)
);

CREATE TABLE profile_keys (
  lookup  bytea PRIMARY KEY CHECK (octet_length(lookup) = 16),
  epoch   int   NOT NULL CHECK (epoch >= 0),
  wrapped bytea NOT NULL CHECK (octet_length(wrapped) <= 256)
);

GRANT SELECT ON profile, profile_keys TO PUBLIC;
DO $$ BEGIN EXECUTE format('GRANT USAGE ON SCHEMA %I TO PUBLIC', current_schema()); END $$;
