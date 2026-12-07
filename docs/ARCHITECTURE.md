# SQLChain architecture

This document describes the **target design** of a single SQLChain node and how it differs from the
code today. Multi-node sync is in [NETWORK.md](NETWORK.md), the messaging app in
[ANDROID.md](ANDROID.md), and the work items in [../TASKS.md](../TASKS.md) (referenced as `Txx`).

Markers: **[done]** implemented and verified, **[partial]** exists but has known problems,
**[proposed]** not implemented.

---

## 1. Principles

1. **PostgreSQL is the node.** Chain rules, ledger, execution and block validation live in SQL
   (plus small extensions). Any process around it (miner, API daemon, peer sync) is thin and holds no consensus state.
2. **Accounts are database roles.** Postgres's own permission system (`GRANT`, row-level security,
   `SECURITY DEFINER` functions) is the permission model between users.
3. **Everything that changes state is a signed, ordered, replayable log entry.** Another node must be
   able to replay the log and end up with the same state.
4. **Users pay for what they use:** a fee per transaction and rent per byte stored per block.

---

## 2. Accounts, roles and schemas

| Object | Purpose | Status |
|---|---|---|
| `ledger(id, credits, nonce, pub)` | One row per account. `pub` is a 33-byte compressed secp256k1 key. `id` never gets reused (`BIGSERIAL`). | [done] |
| `role_<id>` | Postgres role the account's SQL runs as. Created by `ledger_insert_trigger`. | [done] |
| `schema_<id>` | Schema owned by `role_<id>`; the only place the account can create objects. | [done] |
| Account deletion | When `credits` hits 0: `DROP OWNED BY role_<id> CASCADE`, `DROP ROLE`, delete the ledger row. | [partial] |

Users share data with plain Postgres grants, run as a signed transaction by the owner:

```sql
GRANT USAGE ON SCHEMA schema_1 TO role_2;
GRANT SELECT ON schema_1.prices TO role_2;      -- or TO PUBLIC
```

Since `public` no longer grants `CREATE` to everyone (Postgres 15+), accounts cannot create objects
outside their own schema.

**Contracts come for free.** A `SECURITY DEFINER` function that `role_2` creates in `schema_2` and grants
to others runs with `role_2`'s rights. That is a user-published contract that can enforce rules on
`role_2`'s own tables (an escrow, a mailbox with a size limit, a vote).

**Proposed changes**

- Move system objects (`ledger`, `blockchain`, functions) into a `sqlchain` schema owned by a
  non-superuser `chain_admin` role that has `CREATEROLE`. (T14)
- `REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA sqlchain FROM PUBLIC` plus matching
  `ALTER DEFAULT PRIVILEGES`, then grant only the public API. Today every function, `close_block` and
  `process_storage_costs` included, can be executed by `anonymous` and every `role_<id>`. (T14)
- `GRANT SELECT ON sqlchain.ledger, sqlchain.blockchain TO PUBLIC`: chain data is public anyway, and
  accounts need to look up each other's public keys. (T14)
- `REVOKE TEMP ON DATABASE sqlchain FROM PUBLIC`. (T13)

---

## 3. Transactions

### 3.1 Entry point

```sql
submit_transaction(acc_id, tx_type, sql, nonce, fee, signature)   -- [partial]
```

Steps today, in `db/04_functions_public.sql`:

1. Lock the account row and check `nonce > ledger.nonce`. **[done]** Replays are rejected.
2. Verify the ECDSA signature with `ecdsa_verify.ecdsa_verify(..., 'sha256', 'secp256k1')`.
   **[broken]** A failure only raises a `NOTICE`, so forged transactions execute. (T10)
3. Store the new nonce and append the transaction to `block_transactions_<open block>`.
4. If `credits < fee`, set credits to 0 and stop; otherwise deduct the fee.
5. `SET LOCAL ROLE role_<id>` and run the SQL inside a `BEGIN … EXCEPTION` block, so a failing
   statement is rolled back but the fee stays charged. **[broken]** The SQL can escape the role, see §4.

### 3.2 Transaction types

| Type | Meaning | Status |
|---|---|---|
| `batch` → rename `exec` | SQL that changes state. Recorded in the chain. | [partial] |
| `select` → rename `query` | Read-only query whose rows go back to the caller. | [partial] |
| `transfer` | Move credits to a public key; creates the account if needed. | [proposed] (T19) |

`transfer_credits()` cannot work as written: it matches role names against `'role_s%'`, which never
matches `role_<id>`; it reads `CURRENT_USER`, which inside `SECURITY DEFINER` is the function owner,
not the caller; and it updates a `last_activity` column that no longer exists. A native `transfer`
type avoids the caller-identity problem, because `submit_transaction` already knows the
authenticated account.

**Reads should not be on-chain** (decision D3). Recording every `SELECT` in the chain makes every
other node replay it for nothing, and a messaging app polls a lot. Proposal: a `query` request is
signed over `(acc_id, timestamp, sql)`, runs in a `READ ONLY` transaction as `role_<id>`, is never
written to the log, and is rate-limited (or billed off-chain) by the node.

### 3.3 Signed message format

Today the signature covers the text concatenation `acc_id || nonce || type || fee || sql`. That is
ambiguous: `fee=10, sql='SELECT 1'` and `fee=1, sql='0SELECT 1'` produce the same bytes. A relaying
node could rewrite a pending transaction into one that fails, which still burns the nonce and fee.
There is also no chain id, so a signature from a test chain is valid on any other chain. (T15)

Proposed fixed-width layout, which can be computed with built-in functions (no `pgcrypto` needed):

```text
msg = 'SQLCHAIN/tx/v1'            -- domain tag, UTF-8
   || chain_id                    -- 32 bytes: hash of the genesis block
   || int8send(acc_id)            -- 8 bytes, big-endian
   || int8send(nonce)             -- 8 bytes
   || tx_type                     -- 1 byte
   || int8send(fee)               -- 8 bytes
   || sha256(convert_to(sql, 'UTF8'))   -- 32 bytes
signature = secp256k1 ECDSA over sha256(msg), 64 bytes r‖s
```

`crypto.py` must produce the same bytes. Add shared test vectors.

### 3.4 Results

`submit_transaction` returns `SETOF RECORD`, so the caller must know the column types in advance
(`SELECT * FROM submit_transaction(...) AS t(body text)`). That is the unfinished "record returning" work. Proposal: return `jsonb`, e.g. `SELECT jsonb_agg(to_jsonb(t)) FROM (<sql>) t`
for queries, plus a status object `{ "seq", "status", "sqlstate", "error" }` for every transaction. (T17, T18)

Note that `SET LOCAL client_min_messages = WARNING` currently hides the "Transaction SQL failed"
notice, so callers never learn that their SQL failed.

---

## 4. Running untrusted SQL safely  ⚠️

This is the most important open problem.

### 4.1 Why the current approach cannot be secured

`SET LOCAL ROLE role_<id>` followed by `EXECUTE user_sql` is reversible by the user's SQL:

- `RESET ROLE`, `SET ROLE NONE` and `SELECT set_config('role', 'none', true)` go back to the
  **session user**, which is `root` (a superuser) when connecting with `sqlchain.py`'s settings.
  Verified: a signed `batch` transaction `RESET ROLE; UPDATE public.ledger SET credits = 123456789`
  succeeded.
- With a superuser session, `SET SESSION AUTHORIZATION` is also available.
- Plain `SET` changes outlive the transaction. Verified: a user's `SET statement_timeout = '1ms'`
  stayed on the connection for the next caller.

The obvious fix, making `submit_transaction` `SECURITY DEFINER` so `anonymous` can call it, is
impossible: Postgres rejects `SET ROLE` inside security-definer functions
(`cannot set parameter "role" within security-definer function`, verified). This is also why
`anonymous` cannot use `submit_transaction` today: it lacks `UPDATE` on `ledger`, which the
`SELECT … FOR UPDATE` needs.

### 4.2 Option A (recommended): restricted execution in an extension

Add a small pgrx function, e.g. `sqlchain_exec(role regrole, sql text) RETURNS jsonb`, that:

1. switches identity with `SetUserIdAndSecContext(role, SECURITY_LOCAL_USERID_CHANGE | SECURITY_RESTRICTED_OPERATION)`.
   Postgres uses the same mechanism to run index expressions and
   `REFRESH MATERIALIZED VIEW` as the owner. Inside it, Postgres refuses `SET ROLE`,
   `SET SESSION AUTHORIZATION` and temporary tables;
2. opens a new GUC nest level so any `SET` the user's SQL does is rolled back afterwards;
3. runs the SQL through SPI inside a subtransaction, captures the result as `jsonb`, and restores identity.

`submit_transaction` then becomes `SECURITY DEFINER` (owned by `chain_admin`), `anonymous` gets
`EXECUTE` on it and nothing else, and the session user no longer matters. The project already builds
a pgrx extension, so the toolchain is in place. (T11)

### 4.3 Option B: connect as the account

The node daemon opens the database connection **as** `role_<id>` (login allowed only over a local
socket the daemon controls), so `RESET ROLE` lands back on the account itself. Bookkeeping (signature, nonce, fee,
log) runs in `SECURITY DEFINER` helpers; the user's SQL runs inside a PL/pgSQL wrapper so it cannot
issue `COMMIT`/`ROLLBACK`. This works in pure SQL, but needs one connection per active account and a
daemon in front of every client.

### 4.4 Needed with either option

- A `statement_timeout` (or similar budget) per transaction, so `pg_sleep()` or a huge cross join cannot stall
  the node. The outcome (success or timeout) must be **recorded** so other nodes do not need to
  reproduce timing. (T23)
- Reset session state between transactions (GUCs, `search_path`), with no `TEMP`, and no `LISTEN` or
  prepared statements left over. (T13)
- Keep untrusted languages (`plpython3u`, enabled in `00_config.sql` for testing) out of a production database.

---

## 5. Ordering: one transaction log

**Today:** each block has its own table `block_transactions_<n>`. Rows get a `txid` at insert time,
and concurrent submissions are not serialized, so the recorded order can differ from the order in
which transactions actually saw each other's effects. A 10 s block time also produces 8,640 tables a day.

**Proposed** (T16, T21):

```sql
CREATE TABLE sqlchain.tx_log (
  seq        bigint PRIMARY KEY,      -- global execution order
  height     bigint NOT NULL,         -- block it belongs to
  kind       tx_kind NOT NULL,        -- exec | transfer | coinbase | rent | genesis
  acc_id     bigint,
  nonce      bigint,
  fee        bigint,
  payload    text,                    -- SQL, or transfer target/amount
  signature  bytea,
  status     tx_status NOT NULL,      -- ok | sql_error | no_funds | timeout
  sqlstate   text,
  error      text
) PARTITION BY RANGE (height);
```

Every write path takes `pg_advisory_xact_lock(<chain lock>)` before assigning `seq` and executing, so
the log order is the execution order. Replaying `tx_log` in `seq` order on an empty genesis database
must reproduce the node's state.

---

## 6. Blocks and mining

### 6.1 Lifecycle

```text
 clients ──tx──▶ [open block n]  executes immediately, appends to tx_log
                       │
 miner ──get_block_template()──▶ seal block n: apply rent, compute tx_root, ledger_hash, header
                       │         new transactions now go to block n+1
 miner: search nonce   │
 miner ──submit_block(n, miner_pub, nonce)──▶ verify PoW, insert into blockchain,
                                              credit reward (coinbase entry in tx_log)
```

Only one sealed block waits for proof of work at a time; clients are never blocked by mining.

### 6.2 Hashes [proposed] (T30, T33)

```text
tx_root     = h_k, where h_0 = 32 zero bytes, h_i = sha256(h_{i-1} || sha256(entry_i))
              over the block's tx_log entries in seq order
              (a Merkle tree instead would allow inclusion proofs for light clients such as the app)
block_hash  = sha256('SQLCHAIN/block/v1' || int8send(height) || prev_hash || tx_root
                     || int8send(timestamp) || int4send(difficulty_bits))
ledger_hash = sha256 over ledger rows in id order, binary-encoded (the state after the block)
pow_hash    = sha256(block_hash || ledger_hash || miner_pub || int8send(nonce))
valid       = leading_zero_bits(pow_hash) >= difficulty_bits
prev_hash(n+1) = pow_hash(n)
```

`pow_hash` is exactly what `miner.py` computes today (`block_hash ‖ ledger_hash ‖ pub ‖ nonce`, nonce
as 8 big-endian bytes), so the miner does not change. Two things the current schema lacks:

- **`prev_hash`**: the `blockchain` table has no link to the previous block, so the blocks do not form a chain.
- **`timestamp` and `difficulty`**: without them, difficulty cannot be adjusted or checked.

Verification in SQL needs only built-ins: `sha256(bytea)` (Postgres 11+) and `int8send()`. The
`pgcrypto` extension that `00_config.sql` asks for is not needed. It is also never installed, which is
why `--setup` fails.

### 6.3 Functions [proposed] (T31, T32)

```sql
get_block_template() RETURNS (height, block_hash, ledger_hash, difficulty_bits)
submit_block(height bigint, miner_pub bytea, nonce bigint) RETURNS (ok boolean, reason text)
```

`submit_block` creates the miner's account if it is new, credits `block_reward` minus
`server_fee_percent`, and credits the fee to the node's `server_pub_account`, all as `coinbase` log
entries. The old `close_block` and `mine_block` reference columns and tables that no longer exist
(`blockchain.hash`, `pending_transactions`, `execute_pending_transaction`) and should be deleted. (T06)

### 6.4 Difficulty [proposed] (T35)

`difficulty` in `system_config` is measured in leading zero **bits** (the old code counted hex
digits). Retarget every N blocks so the average gap stays at `block_rate`, e.g.
`bits += round(log2(block_rate * N / actual_seconds))`, with each step clamped to ±2 bits.

### 6.5 Genesis [proposed] (T36)

Block 0 records the initial `system_config` and the initial accounts (today `99_test.sql` funds the
default-mnemonic key with 10,000 credits). `chain_id = block_hash(genesis)`.

---

## 7. Storage rent

**Today** (`process_storage_costs()`): every block, for every account, it adds up
`pg_total_relation_size()` of everything the role owns, adds 128 bytes, and charges `storage_cost`
(0.1 credit) per byte.

Measured: one table with a serial primary key and one row takes **40,960 bytes** on disk, so it costs
**4,109 credits per block**. The 10,000-credit test account is deleted after 3 blocks.

Problems:

1. **Not deterministic.** Physical sizes depend on vacuum timing, free-space reuse and TOAST, so two
   nodes would charge different amounts and their ledgers would diverge.
2. **O(all accounts) per block,** plus a catalog scan per account. That will not scale to the
   "billions of accounts" goal in `00_config.sql`.
3. Postgres's per-table minimum (roughly 8–40 KB) makes many small tables expensive. That matters
   when designing app schemas (see ANDROID.md).

Proposal (T34):

- Track a **logical** size, `ledger.storage_bytes`: the sum of `pg_column_size(row)` over the account's
  tables plus a fixed charge per relation. Recompute it only after a transaction from that account.
- **Lazy rent:** store `charged_at` (height). The amount owed is
  `storage_bytes × rate × (height − charged_at)`, settled whenever the account is touched.
- Store `expires_at = charged_at + credits / (storage_bytes × rate)` with an index. Each block deletes
  only the accounts where `expires_at <= height`.

---

## 8. Determinism rules

Needed before a second node can replay the chain (T22):

- **Volatile functions**: revoke `EXECUTE` from `PUBLIC` on `now()`, `clock_timestamp()`, `random()`,
  `gen_random_uuid()`, `txid_current()`, `pg_backend_pid()`, `inet_*()`, etc. Provide
  `sqlchain.block_time()` and `sqlchain.block_height()` instead. Column defaults count too.
- **Fixed settings** in every executor session: `TimeZone=UTC`, `DateStyle`, `IntervalStyle`,
  `extra_float_digits`, `lc_messages=C` (error texts are recorded), `default_toast_compression`.
- **Same software everywhere**: the Postgres major version and extension versions are fixed in genesis.
- **Record outcomes**: followers compare their outcome for each log entry with the recorded one and stop on a mismatch.
- **Sequences** are fine when replayed in order (`nextval` consumed by a failed transaction is
  consumed again on replay), as long as `CACHE` stays 1.

---

## 9. Around the database

```text
 Android app ─┐
 CLI wallet  ─┼─ HTTPS/WebSocket ─▶ node daemon ─▶ PostgreSQL (rules, ledger, execution)
 peers       ─┘                        ▲
 miner.py  ─── template / submit ──────┘
```

A thin **node daemon** (Python, FastAPI + psycopg 3, is quickest to start with) is recommended
(decision D2). It provides:

- a JSON API for clients (submit, query, account, blocks, block template, subscribe);
- peer sync (NETWORK.md);
- a bridge from `LISTEN/NOTIFY` to WebSockets for live updates.

Exposing the Postgres port itself to the internet is possible with the `anonymous` role, but needs
TLS, connection limits and a heavy client driver, which suits a phone poorly.

`sqlchain.py` stays the developer tool to build, run and reset a local node.
