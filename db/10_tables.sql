-- SQLChain node schema, part 1: tables.
--
-- Times are Unix milliseconds (bigint) everywhere, so hashing and JSON never round.
-- Hashes are SHA-256 (32 bytes); public keys are compressed secp256k1 (33 bytes).

-- Exactly one row: where the chain is.
CREATE TABLE sqlchain.chain_state (
  one             boolean PRIMARY KEY DEFAULT true CHECK (one),
  chain_id        bytea,                  -- pow_hash of block 0 (set by genesis)
  config          jsonb   NOT NULL,       -- consensus parameters, from the genesis file
  open_height     bigint  NOT NULL,       -- block that receives new log entries
  last_seq        bigint  NOT NULL,       -- last log entry
  last_ts         bigint  NOT NULL,       -- timestamp of the last entry or block (ms)
  block_root      bytea   NOT NULL,       -- running hash of the open block's entries
  block_fees      bigint  NOT NULL DEFAULT 0,  -- fees of the open block's exec and transfer entries
  next_account_id bigint  NOT NULL
);

-- Accounts. Each has role `role_<id>` and schema `schema_<id>`.
-- Rent is lazy: `credits` is the balance at `rent_paid_height`; rent for later blocks is due at
-- `rent_per_block` per block. `expires_at` is the last block whose rent the account can pay.
CREATE TABLE sqlchain.ledger (
  id               bigint PRIMARY KEY,
  pub              bytea  NOT NULL UNIQUE CHECK (octet_length(pub) = 33),
  credits          bigint NOT NULL CHECK (credits >= 0),
  nonce            bigint NOT NULL DEFAULT 0,   -- last used nonce of exec/transfer transactions
  storage_bytes    bigint NOT NULL,             -- logical size of the account's schema
  rent_per_block   bigint NOT NULL,
  rent_paid_height bigint NOT NULL,
  state_hash       bytea  NOT NULL,             -- hash of the account's schema contents
  created_height   bigint NOT NULL,
  expires_at       bigint GENERATED ALWAYS AS (
                     CASE WHEN rent_per_block > 0
                          THEN rent_paid_height + credits / rent_per_block END) STORED
);
CREATE INDEX ledger_expires_at ON sqlchain.ledger (expires_at);

CREATE TYPE sqlchain.tx_kind AS ENUM ('genesis', 'exec', 'query', 'transfer', 'coinbase');
CREATE TYPE sqlchain.tx_status AS ENUM ('ok', 'error');

-- The log: every entry of every block, in execution order. It grows with the chain (one row per
-- coinbase output and per transaction), so it keeps what cannot be derived: an entry's hash
-- (sqlchain.entry_hash) and its payload's hash are computed when they are needed
-- (sqlchain.entry_json). Columns are ordered fixed-width first, which saves alignment padding.
CREATE TABLE sqlchain.tx_log (
  seq          bigint PRIMARY KEY,
  height       bigint NOT NULL,
  ts           bigint NOT NULL,           -- what now() returned to the transaction (ms)
  acc_id       bigint,                    -- sender (exec, query, transfer)
  nonce        bigint,                    -- sender nonce; coinbase: output index
  fee          bigint NOT NULL DEFAULT 0,
  ref_height   bigint,                    -- query: height seen by the client; coinbase: its block
  fee_acc      bigint,                    -- query: the account that received the fee
  amount       bigint,
  kind         sqlchain.tx_kind NOT NULL,
  status       sqlchain.tx_status NOT NULL,
  fee_to       bytea,                     -- query: the node that served it (as signed)
  to_pub       bytea,                     -- transfer/coinbase/genesis recipient
  tx_hash      bytea  NOT NULL,
  signature    bytea,                     -- NULL once pruned
  payload      text,                      -- SQL (exec, query), genesis config; NULL once pruned
  error        text
);
-- tx_hash is unique by construction: check_tx refuses a transaction already in the log, and
-- coinbase and genesis hashes commit to their height and output index. A hash index serves the
-- lookups at half the size of a unique B-tree.
CREATE INDEX tx_log_tx_hash ON sqlchain.tx_log USING hash (tx_hash);
CREATE INDEX tx_log_height ON sqlchain.tx_log (height);
CREATE INDEX tx_log_acc ON sqlchain.tx_log (acc_id, seq) WHERE acc_id IS NOT NULL;

-- Block headers of this node's chain (the heaviest it knows, docs/NETWORK.md). A row is written
-- when the block is sealed, and completed with the signature and proof of work in the same
-- transaction (import_block); templates are sealed in transactions that are rolled back.
CREATE TABLE sqlchain.blocks (
  height      bigint PRIMARY KEY,
  prev_hash   bytea  NOT NULL,            -- pow_hash of the previous block (zeros for block 0)
  tx_root     bytea  NOT NULL,            -- running hash over the block's entry hashes
  ledger_hash bytea  NOT NULL,            -- state hash of the database after the block
  ts          bigint NOT NULL,            -- block time (ms): now() of its transactions
  difficulty  bigint NOT NULL,            -- expected hashes: pow_hash < 2^256 / difficulty
  n_entries   int    NOT NULL,
  server_pub  bytea  NOT NULL,            -- node that built and signed the block (fee share)
  miner_pub   bytea  NOT NULL,            -- receives the block reward
  block_hash  bytea  NOT NULL,            -- hash of all the fields above (except n_entries)
  chain_work  numeric NOT NULL,           -- sum of the difficulties from block 0 to this one
  server_sig  bytea,                      -- server's signature of seal_message (not on block 0)
  nonce       bigint,
  pow_hash    bytea                       -- sha256(block_hash || nonce): the block's id
);
-- pow_hash is unique by construction (block_hash commits to the height). Hash index, as tx_hash.
CREATE INDEX blocks_pow_hash ON sqlchain.blocks USING hash (pow_hash);

-- What sealing last saw of each account's schema that PostgreSQL does not record as a change of
-- the transaction (sqlchain.changed_accounts): how many objects it holds, which falls when one is
-- dropped or moved to another schema, and where its sequences are. Node-local, not part of the
-- state; a missing row is an account without objects or sequences.
CREATE TABLE sqlchain.account_marks (
  acc_id    bigint PRIMARY KEY,
  objects   bigint NOT NULL DEFAULT 0,
  sequences bytea                         -- sha256 of its sequences' positions
);

-- Node-local ------------------------------------------------------------------------------------

-- node_pub: hex key that signs this node's blocks and receives its fees; free_reads: on | off;
-- free_read_timeout_ms; replay_timeout_ms; public_url; seeds; keep_blocks; network (main, test,
-- or none); final_height, sync_error, detected_url (written by the network daemon).
CREATE TABLE node.settings (
  key   text PRIMARY KEY,
  value text NOT NULL
);

-- Transactions waiting for a block: exec and transfer transactions, and receipts of the paid
-- queries nodes served. Shared with the peers (gossip); every node builds its blocks from here.
CREATE TABLE node.mempool (
  tx_hash      bytea PRIMARY KEY,
  tx           jsonb  NOT NULL,           -- the signed transaction, as sent by the client
  kind         sqlchain.tx_kind NOT NULL,
  acc_id       bigint NOT NULL,
  nonce        bigint NOT NULL,
  received_at  timestamptz NOT NULL DEFAULT now(),
  forwarded_at timestamptz,               -- last sent to the peers
  last_error   text
);
CREATE INDEX mempool_acc ON node.mempool (acc_id, nonce);

-- Peers this node knows of (sqlchaind/net.py, docs/NETWORK.md §6). A URL is a candidate until a
-- signed hello proves the key it answers for (node_pub) and that it is on this chain (chain_id);
-- it is then placed by its id, sha256(node_pub), in a bucket by XOR distance from this node's id.
-- Each bucket uses the K peers that have been alive the longest (verified_since).
CREATE TABLE node.peers (
  url            text PRIMARY KEY,
  node_pub       bytea,
  node_id        bytea,                   -- sha256(node_pub)
  bucket         int,                     -- 0 (nearest) to 255 (farthest half of all ids)
  chain_id       bytea,
  height         bigint,
  chain_work     numeric,
  tip_hash       bytea,
  last_seen      timestamptz,             -- last answer of any kind
  verified_at    timestamptz,             -- last signed hello
  verified_since timestamptz,             -- alive since (reset when it stops answering)
  tried_at       timestamptz,             -- last hello sent
  failures       int NOT NULL DEFAULT 0,  -- in a row; 99: another chain, or bad blocks
  source         text,                    -- seed, hello, announce, or the URL of the peer that named it
  added_at       timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX peers_node ON node.peers (node_pub);   -- one URL per node

-- Blocks this node received, mined or imported, on any branch: what fork choice picks from and
-- what a checkpoint restore replays (sqlchaind/consensus.py). Headers are checked before a
-- block is stored (proof of work, signature, hashes); the entries when it is imported.
CREATE TABLE node.block_store (
  pow_hash    bytea PRIMARY KEY,
  prev_hash   bytea  NOT NULL,
  height      bigint NOT NULL,
  difficulty  bigint NOT NULL,
  chain_work  numeric,                    -- NULL while the parent is unknown
  block       jsonb  NOT NULL,            -- {"header": {...}, "entries": [...]}
  invalid     text,                       -- why it (or an ancestor) was refused
  source      text,                       -- peer URL, or 'mined'
  received_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX block_store_prev ON node.block_store (prev_hash);
CREATE INDEX block_store_work ON node.block_store (chain_work DESC) WHERE invalid IS NULL;

-- Blocks this node built and signed for miners, waiting for a proof of work.
CREATE TABLE node.templates (
  block_hash bytea PRIMARY KEY,
  prev_hash  bytea NOT NULL,
  miner_pub  bytea NOT NULL,
  block      jsonb NOT NULL,              -- header with server_sig, and the entries
  created_at timestamptz NOT NULL DEFAULT now()
);

-- The account tables each block imported here wrote to (inserted, updated or deleted rows,
-- also in transactions that failed), for GET /events (sqlchaind/events.py): a client is told
-- when a block changes a table it follows. Kept for the last 1000 blocks. A block that replaces
-- another at its height (a reorganisation) replaces its row.
CREATE TABLE node.block_tables (
  height   bigint PRIMARY KEY,
  pow_hash bytea  NOT NULL,
  tables   text[] NOT NULL,                 -- 'schema_<id>.<table>', sorted
  noted_at timestamptz NOT NULL DEFAULT now()
);
