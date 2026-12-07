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

-- The log: every entry of every block, in execution order.
CREATE TABLE sqlchain.tx_log (
  seq          bigint PRIMARY KEY,
  height       bigint NOT NULL,
  ts           bigint NOT NULL,           -- what now() returned to the transaction (ms)
  kind         sqlchain.tx_kind NOT NULL,
  acc_id       bigint,                    -- sender (exec, query, transfer)
  nonce        bigint,                    -- sender nonce; coinbase: output index
  fee          bigint NOT NULL DEFAULT 0,
  ref_height   bigint,                    -- query: height seen by the client; coinbase: mined block
  fee_to       bytea,                     -- as signed: node to pay (33 zero bytes = the producer)
  fee_acc      bigint,                    -- account that received the fee
  to_pub       bytea,                     -- transfer/coinbase/genesis recipient
  amount       bigint,
  payload      text,                      -- SQL (exec, query), genesis config; NULL once pruned
  payload_hash bytea,
  signature    bytea,                     -- NULL once pruned
  tx_hash      bytea  NOT NULL UNIQUE,
  status       sqlchain.tx_status NOT NULL,
  error        text,
  entry_hash   bytea  NOT NULL
);
CREATE INDEX tx_log_height ON sqlchain.tx_log (height, seq);
CREATE INDEX tx_log_acc ON sqlchain.tx_log (acc_id, seq);

-- Block headers. A row is written when the block is sealed; the miner fields when it is mined.
CREATE TABLE sqlchain.blocks (
  height      bigint PRIMARY KEY,
  prev_hash   bytea  NOT NULL,            -- pow_hash of the previous block (zeros for block 0)
  tx_root     bytea  NOT NULL,            -- running hash over the block's entry hashes
  ledger_hash bytea  NOT NULL,            -- hash of the ledger after the block
  ts          bigint NOT NULL,            -- seal time (ms)
  difficulty  int    NOT NULL,            -- required leading zero bits of pow_hash
  n_entries   int    NOT NULL,
  block_hash  bytea  NOT NULL,
  producer_sig bytea,                     -- producer's signature of seal_message (not on block 0)
  miner_pub   bytea,
  nonce       bigint,
  pow_hash    bytea UNIQUE
);
-- At most one sealed block waits for proof of work.
CREATE UNIQUE INDEX blocks_one_unmined ON sqlchain.blocks ((true)) WHERE pow_hash IS NULL;

-- Node-local ------------------------------------------------------------------------------------

-- role: producer | follower; node_pub: hex key that receives this node's query fees;
-- free_reads: on | off; free_read_timeout_ms; replay_timeout_ms.
CREATE TABLE node.settings (
  key   text PRIMARY KEY,
  value text NOT NULL
);

-- Transactions waiting to be forwarded (followers) or executed (producer, future nonces), and
-- query receipts waiting to reach the producer.
CREATE TABLE node.mempool (
  tx_hash      bytea PRIMARY KEY,
  tx           jsonb  NOT NULL,           -- the signed transaction, as sent by the client
  kind         sqlchain.tx_kind NOT NULL,
  acc_id       bigint NOT NULL,
  nonce        bigint NOT NULL,
  received_at  timestamptz NOT NULL DEFAULT now(),
  forwarded_at timestamptz,
  last_error   text
);
CREATE INDEX mempool_acc ON node.mempool (acc_id, nonce);

CREATE TABLE node.peers (
  url        text PRIMARY KEY,
  node_pub   bytea,
  role       text,
  chain_id   bytea,
  height     bigint,
  last_seen  timestamptz,
  failures   int NOT NULL DEFAULT 0,
  added_at   timestamptz NOT NULL DEFAULT now()
);
