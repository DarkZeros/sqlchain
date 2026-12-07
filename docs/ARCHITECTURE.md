# SQLChain architecture

How one SQLChain node works, as implemented in v1. Several nodes are covered in
[NETWORK.md](NETWORK.md), the messaging app in [ANDROID.md](ANDROID.md), and open work in
[../TASKS.md](../TASKS.md) (referenced as `Txx`). The code is the reference: `db/*.sql`,
`ext/sqlchain_exec/src/lib.rs` and `sqlchaind/`.

---

## 1. Principles

1. **PostgreSQL is the node.** Chain rules, ledger, execution and block validation are SQL
   functions, plus two small extensions. The daemons around the database (API, network, miner) hold
   no consensus state. They only move JSON between the database and the network.
2. **Accounts are database roles.** Postgres's own permission system (`GRANT`, row-level security,
   `SECURITY DEFINER` functions) is the permission model between users.
3. **Everything that changes state is a signed, ordered, replayable log entry.** A follower replays
   the log and must reach the same state, byte for byte. If it does not, it stops.
4. **Users pay for what they use:** a fee per transaction and rent per KiB stored per block.

---

## 2. Processes and database roles

```text
 wallet / app ──HTTP──▶ API daemon ──────────▶ PostgreSQL
 miner ───────HTTP──▶   (sqlchaind/api.py)      ├ sqlchain.*   consensus: chain_state, ledger,
                                                │              tx_log, blocks + functions
 peers ◀──────HTTP──▶ network daemon ─────────▶ ├ node.*       local: settings, mempool, peers
                      (sqlchaind/net.py)        ├ schema_<id>  account data
                                                └ extensions: pg_ecdsa_verify, sqlchain_exec
```

| Database role | Who | Can |
|---|---|---|
| superuser (`root`) | the operator, `sqlchain.py` | everything; owns every chain function |
| `sqlchain_node` | the daemons | call the entry points (`submit_tx`, `get_block_template`, `import_block`, …); read and write `node.*`; read the whole log |
| `anonymous` | free reads | read-only, 5 s statement timeout; chain tables, and what accounts grant to `PUBLIC` |
| `role_<id>` | account SQL, only inside `sqlchain_exec.run` | its own schema; what other accounts grant it; public chain state |

Entry points are `SECURITY DEFINER` functions owned by the superuser. Each starts with
`sqlchain.entry_guard(role)`, which refuses three cases:
- a call from inside account SQL;
- a transaction isolation level other than `READ COMMITTED`;
- the wrong node role, for example `submit_tx` on a follower.

All of them take `sqlchain.chain_lock()` (a transaction-level advisory lock) before they append to the
log or seal a block. Log order is therefore execution order.

---

## 3. Accounts

| Object | Purpose |
|---|---|
| `sqlchain.ledger` row | `id`, `pub` (33-byte compressed secp256k1 key), `credits`, `nonce`, `storage_bytes`, `rent_per_block`, `rent_paid_height`, `state_hash`, `created_height`, `expires_at` (generated) |
| `role_<id>` | `NOLOGIN` role that the account's SQL runs as |
| `schema_<id>` | owned by `role_<id>`, and its `search_path` |

There is no "create account" transaction. `sqlchain.credit(pub, amount)` creates the account the
first time credits arrive at a public key: through a `transfer`, a coinbase, a fee or a genesis
allocation. Ids are assigned in log order (`chain_state.next_account_id`), so they are the same on
every node.

An account deletes itself by running out of credits for rent (§8). `DROP OWNED BY role_<id> CASCADE`
then removes everything it owns, including objects of other accounts that depend on them.

**Contracts come for free.** A `SECURITY DEFINER` function that `role_2` creates and grants to others
runs with `role_2`'s rights. Inside it, `current_user` is `role_2`, so `sqlchain.tx_account()` exists to
say which account signed the running transaction. A mailbox can therefore record the real sender.

---

## 4. Transactions

### 4.1 Format

A transaction is JSON, sent to `POST /tx`:

```json
{"kind": "exec", "acc_id": 7, "nonce": 3, "fee": 1100, "ref_height": 0,
 "fee_to": "<33-byte hex>", "to_pub": "<33-byte hex>", "amount": 0,
 "payload": "INSERT INTO notes(body) VALUES ('hi')", "signature": "<64-byte hex r‖s>"}
```

| Kind | Effect | Nonce | Fee goes to |
|---|---|---|---|
| `exec` | runs `payload` as `role_<acc_id>`; changes state; a failure is logged as `error` and still pays | strict: last + 1 | the producer |
| `query` | runs `payload` read-only and returns rows; only the receipt is logged | any unused number; valid while the open height is within `query_window` blocks after `ref_height` | `fee_to`: the node that served it (zeros = the producer) |
| `transfer` | moves `amount` to `to_pub`, creating that account if needed | strict | the producer |

Two more kinds appear only in the log. `genesis` entries hold the config and the allocations of
block 0. `coinbase` entries hold the block rewards (§7.5).

### 4.2 Signed message

`sqlchain.tx_message()` in SQL and `sqlchaind/tx.py` in Python build the same bytes:

```text
msg = 'SQLCHAIN/tx/v1' ‖ chain_id (32) ‖ kind (1: exec 1, query 2, transfer 3)
    ‖ int8(acc_id) ‖ int8(nonce) ‖ int8(fee) ‖ int8(ref_height)
    ‖ fee_to (33) ‖ to_pub (33) ‖ int8(amount) ‖ sha256(utf8(payload))
signature = secp256k1 ECDSA over sha256(msg), 64 bytes r‖s     (checked by pg_ecdsa_verify)
tx_hash   = sha256(msg)
```

Integers are 8-byte big-endian (`int8send`). Absent keys are 33 zero bytes. The `chain_id` stops a
signature from one chain being replayed on another.

### 4.3 Checks, fees and nonces

`sqlchain.check_tx` rejects, before anything runs:
- duplicates (the same `tx_hash` is already in the log);
- unknown accounts and bad signatures;
- used nonces, and nonces ahead of the next one (those are pooled, §4.5);
- queries outside their window;
- fees below the minimum;
- senders without enough spendable credits.

```text
minimum fee = min_fee_<kind> + fee_per_byte × octet_length(payload)
spendable   = credits − rent due up to the last sealed block
```

A rejected transaction leaves no trace. An executed one pays its fee even if its SQL fails.

### 4.4 Results

`submit_tx` returns:

```json
{"status": "ok", "seq": 14, "height": 6, "tx_hash": "…",
 "result": {"columns": ["id", "at"], "rows": [[1, "2026-12-07 12:21:02.961+00"]],
            "rows_affected": 1, "truncated": false}}
```

The result describes the last statement of the payload. Numbers, booleans and JSON keep their JSON
types; other values are in their text form. At most `max_result_rows` rows are returned. On failure,
`"status": "error"` and `"error"` holds the message. Only the status goes into the log, not the rows.

### 4.5 Errors

Rejections are raised with SQLSTATE class `SQ`. The API maps each code to an HTTP status and returns
`{"error": {"code", "message"}}`.

| Code | Meaning | HTTP |
|---|---|---|
| SQ001 | malformed transaction | 400 |
| SQ002 | bad signature | 400 |
| SQ003 | unknown account | 404 |
| SQ004 | stale: nonce already used, query window passed | 409 |
| SQ005 | nonce ahead: pooled until its turn (`POST /tx` answers 202 `pooled`) | 202 |
| SQ006 | fee too low | 402 |
| SQ007 | not enough credits | 402 |
| SQ008 | not allowed on this node (role, free reads off, pruned) | 403 (410 for pruned blocks) |
| SQ009 | duplicate transaction | 409 |
| SQ010 | bad block submission | 422 |
| SQ011 | consensus mismatch (follower import) | 409 |

Also: `57014` (timeout) gives 408, a database that is unreachable gives 503, and other `42xxx` errors give 400.

### 4.6 Reads

Reading costs the node work, so by default it is paid (decision D3):

- **Paid query** (`kind: query`): signed, and paid to the node that serves it. The client sets
  `fee_to` to that node's `node_pub`, from `/status`. A follower serves it on its own state
  (`sqlchain.serve_query`) and keeps the receipt in its pool. The receipt reaches the producer, which logs it
  without running it again, and the fee then moves to the follower in every node's ledger.
- **Free read** (`POST /read`, `sqlchain.free_read`): unsigned read-only SQL as `anonymous`, if the
  node operator allows it (`free_reads` setting, `--free-reads` in `sqlchain.py`). A node may also
  let `anonymous` connect to PostgreSQL directly.

---

## 5. The sandbox: `sqlchain_exec`

Untrusted SQL cannot run under a plain `SET ROLE`, because `RESET ROLE` returns to the session user.
`sqlchain_exec.run(role, account_id, search_path, sql, read_only, timeout_ms, max_rows, now_ms)` is a
pgrx function that does the following:

- **Switches identity** with `SetUserIdAndSecContext(role, SECURITY_LOCAL_USERID_CHANGE |
  SECURITY_RESTRICTED_OPERATION)`. Postgres uses the same mechanism to run index expressions as the
  table owner. Inside it, Postgres itself refuses `SET ROLE`, `RESET ROLE`,
  `SET SESSION AUTHORIZATION`, temporary tables, `LISTEN`, `PREPARE`, `DISCARD` and `WITH HOLD` cursors.
- **Opens a GUC nest level**, so any `SET` in the SQL is undone afterwards. It also fixes the settings
  that change results: `TimeZone=UTC`, `DateStyle`, `IntervalStyle`, `extra_float_digits`,
  `bytea_output`, `lc_*=C`, `jit=off`, no parallel workers, and others.
- **Runs the SQL through SPI** in an atomic context, so `COMMIT` and `ROLLBACK` are impossible. It returns
  the last statement's result as JSON (§4.4).
- **Cancels the SQL** after `timeout_ms` (`tx_timeout_ms` from genesis). On the producer, a timeout is
  an `error` outcome. Followers replay with a 10× longer limit, so a slower machine does not
  diverge.
- **Fixes the clock.** `now()`, `CURRENT_TIMESTAMP` and `'now'::timestamptz` return `now_ms`, the
  timestamp recorded in the log entry.
- **Resets sequence caches** before and after, so `currval()` and `lastval()` see only the same transaction.
- **Runs another account's code only as its owner.** In plain Postgres, a function runs with the
  privileges of whoever calls it. So do the triggers, column defaults, views and row-level security
  policies that call functions. On a chain, one account could then make another run code with the
  victim's privileges, for example a trigger on a table the victim inserts into. Inside the sandbox
  (`fmgr_hook`, the hook sepgsql uses), a function owned by another, non-superuser account runs only
  in two cases:
  - it is `SECURITY DEFINER`;
  - its owner is the current user, as inside the owner's own `SECURITY DEFINER` code.

  Anything else is refused: "function … belongs to another account and is not SECURITY DEFINER".
  Postgres does not inline functions that the hook covers, so inlined SQL functions are checked too.
  Shared code is therefore written as `SECURITY DEFINER` with a fixed `search_path`
  (`apps/messaging/inbox.sql` is an example).
- For state-changing SQL, installs a **post-parse-analysis hook** that rejects values that differ
  between nodes:
  - system columns (`xmin`, `ctid`, …);
  - OID, xid and LSN typed values (except the regclass constant in `nextval('seq')`);
  - whole-row references to catalogs;
  - `session_user` and `current_catalog`.

The caller runs `run()` inside a PL/pgSQL `BEGIN … EXCEPTION` block. An error therefore rolls back the
SQL's changes and restores the identity, while the fee and the log entry stay.

Around it, in SQL (`db/90_permissions.sql`):
- **Revoked from `PUBLIC`:**
  - volatile and node-local functions: `random()`, `clock_timestamp()`, `pg_sleep()`, advisory
    locks, large objects, `current_setting()`, `txid_current()`, relation sizes, statistics, …;
  - catalog views that differ between nodes: `pg_settings`, `pg_stat_*`, `pg_roles`, …;
  - the physical columns of `pg_class`.
- **DDL guards (event triggers):**
  - no `CREATE RULE`, schemas, extensions, publications or subscriptions from account SQL;
  - no unlogged tables;
  - sequences must use `CACHE 1`.
- **Public chain state for account SQL:** `chain_state`, `ledger` and the header columns of `blocks`.
  The log, the signatures and the miner fields are not included, because they can differ between
  nodes at the same log position (pruning, and the time a block is imported).

---

## 6. The log

`sqlchain.tx_log` holds every entry of every block, in execution order (`seq`). Each entry carries:
- what was signed: kind, account, nonce, fee, `ref_height`, `fee_to`, `to_pub`, amount, payload,
  signature;
- the timestamp the SQL saw (`ts`);
- the outcome (`status`, `error`);
- who received the fee (`fee_acc`);
- `entry_hash`:

```text
entry_hash = sha256('SQLCHAIN/entry/v1' ‖ int8(seq) ‖ int8(ts) ‖ tx_hash ‖ ok (1 byte) ‖ int8(fee_acc))
tx_root    = h_n, where h_0 = 32 zero bytes and h_i = sha256(h_{i−1} ‖ entry_hash_i)
```

Timestamps never decrease. `chain_state` keeps the open height, the last `seq` and `ts`, and the
open block's running `tx_root`.

---

## 7. Blocks and mining

### 7.1 Lifecycle

```text
 clients ──tx──▶ open block n: each transaction executes at once and is logged
 miner ──GET /mining/template──▶ seal block n (rent, account hashes, ledger_hash, header)
                                 the API signs it with the producer key; new entries go to n+1
 miner: search for a nonce
 miner ──POST /mining/submit──▶ check the signature and proof of work, store miner_pub and nonce,
                                 log the coinbase entries (in block n+1)
```

Only one sealed block waits for proof of work at a time (unique index `blocks_one_unmined`).
Clients never wait for mining.

### 7.2 Sealing (`sqlchain.seal_block`, shared by producer, followers and genesis)

1. Delete accounts whose `expires_at` is before this block (§8).
2. Recompute every account's logical size and content hash (`sqlchain.account_state`). Where they
   changed, charge rent up to this block at the old rate, then set the new rate.
3. Write the header:

```text
block_hash  = sha256('SQLCHAIN/block/v1' ‖ int8(height) ‖ prev_hash ‖ tx_root ‖ int8(ts) ‖ int4(difficulty))
ledger_hash = sha256 over the ledger rows in id order, each
              sha256(int8 id ‖ pub ‖ int8 credits ‖ int8 nonce ‖ int8 storage_bytes
                     ‖ int8 rent_per_block ‖ int8 rent_paid_height ‖ state_hash)
prev_hash   = pow_hash of the previous block (zeros for block 0)
```

`state_hash` covers each account's tables (rows in text form, sorted bytewise) and functions. The
`ledger_hash` therefore commits to all account data, not just balances.

### 7.3 Producer signature

Proof of work alone does not say *who* may produce blocks. Followers also accept the producer's
`error` outcomes without question. So the producer signs every sealed block:

```text
seal_message = 'SQLCHAIN/seal/v1' ‖ block_hash ‖ ledger_hash      signed by config.producer_pub
```

The API daemon holds the producer key and signs when it hands out the template
(`sqlchain.sign_block`). `submit_block` refuses unsigned blocks, and `import_block` checks the
signature. Another node with the same genesis can mine, but it cannot produce blocks that followers
accept.

### 7.4 Proof of work and difficulty

```text
pow_hash = sha256(block_hash ‖ ledger_hash ‖ miner_pub ‖ int8(nonce))
valid    = leading_zero_bits(pow_hash) ≥ difficulty
```

`sqlchaind/miner.py` searches with several processes. `miner.py` at the root does the same search
standalone.

`sqlchain.next_difficulty` looks at the average block time over the last `retarget_window` blocks:
- faster than ⅔ of `block_rate_ms`: one bit more;
- slower than 3⁄2 of it: one bit less;
- the result stays within `[min_difficulty, max_difficulty]`.

Followers recompute the difficulty and refuse a block that does not match.

### 7.5 Coinbase

`submit_block` logs up to two `coinbase` entries, in the next block:
- output 0 pays `block_reward − share` to the miner;
- output 1 pays `share = block_reward × producer_share_bp / 10000` to the producer.

Fees of `exec` and `transfer` go to the producer as they happen.

### 7.6 Genesis and `chain_id`

A genesis document holds a timestamp, the consensus `config` (all keys required), and allocations:

```json
{"timestamp": 1796601600000,
 "config": {"block_reward": 1000000000000, "producer_share_bp": 100, "block_rate_ms": 10000,
            "initial_difficulty": 16, "min_difficulty": 8, "max_difficulty": 40, "retarget_window": 10,
            "min_fee_exec": 1000, "min_fee_query": 100, "min_fee_transfer": 100, "fee_per_byte": 1,
            "rent_per_kib_block": 10, "account_overhead_bytes": 256, "object_overhead_bytes": 256,
            "tx_timeout_ms": 2000, "max_payload_bytes": 65536, "max_result_rows": 1000,
            "query_window": 100, "producer_pub": "03…"},
 "allocations": [{"pub": "03…", "credits": 1000000000000}]}
```

`sqlchain.init_genesis` logs it as block 0 and seals it with difficulty 0. It marks block 0 as mined
by the zero key with nonce 0. `chain_id = pow_hash(block 0)`. Every node that applies the same
document, with the same PostgreSQL build, gets the same `chain_id`. `GET /genesis` rebuilds the
document from block 0 so that new nodes can join.

---

## 8. Storage rent

Rent is charged on **logical** size, which is the same on every node; physical size depends on
vacuum timing.

```text
storage_bytes  = account_overhead_bytes
               + Σ over relations (object_overhead_bytes + Σ pg_column_size(row))
               + Σ over functions (object_overhead_bytes + length(source))
rent_per_block = ceil(storage_bytes × rent_per_kib_block / 1024)
expires_at     = rent_paid_height + credits / rent_per_block      (generated, indexed)
```

Rent is **lazy**: `credits` is the balance at `rent_paid_height`. The rent owed since then is
settled whenever the account sends a transaction, or when its size changes at a seal. A transaction
can only spend `spendable` (credits minus the rent owed). At each seal, accounts with
`expires_at < height` are deleted, found through the index.

---

## 9. Determinism

Followers must compute exactly what the producer computed. Besides the sandbox rules (§5):

- **Recorded inputs:** `now()` comes from the log entry's `ts`. Block timestamps and difficulty come
  from the header and are checked. Execution timeouts are recorded outcomes.
- **Recorded failures:** if an `exec` failed on the producer, the follower runs it too (sequences may
  advance) and keeps nothing. If an `exec` succeeded on the producer but fails on the follower, that
  is a consensus mismatch (`SQ011`).
- **Sequences** are replayed in order with `CACHE 1`, and session state is reset (§5).
- **Same software and cluster settings on every node:**
  - the same PostgreSQL build and extension versions;
  - a cluster made with `initdb --no-locale -E UTF8` (collation and encoding change sort order and
    hashes);
  - one chain database per cluster, named `sqlchain`, because account roles are cluster-wide.

  `sqlchain.py init` does all of this. `--join` refuses a node whose genesis gives a different `chain_id`.
- **Checked, not prevented:** SQL whose result depends on physical row order, such as `LIMIT` without
  `ORDER BY`, or `TABLESAMPLE`, can give different results on different nodes. The follower then
  finds a different `ledger_hash` and stops (§10).

---

## 10. Known limitations of the design

- **O(state) per block.** Sealing recomputes the size and hash of every account, including those
  that did not change. Track dirty accounts (event triggers and row triggers) to fix this.
- **Row-order dependence** (§9) is detected, not prevented.
- **Shared tables.** The sandbox refuses another account's code unless it runs as its owner (§5).
  A table that grants writes to others therefore cannot have invoker triggers or defaults. The
  pattern for shared data is the owner's `SECURITY DEFINER` functions, which identify the caller
  with `sqlchain.tx_account()`, as in the messaging kit (docs/MESSAGING.md). A `SECURITY DEFINER`
  function must set its own `search_path`. Otherwise, the caller's schema can shadow the names it
  uses; the owner check then refuses the caller's functions, but tables and operators of the
  caller's schema can still be picked up.
- **Producer authority.** Followers accept the producer's `error` outcomes and the order of
  transactions. The signature (§7.3) authenticates them, but only replacing the producer (NETWORK.md §7.1)
  removes the trust.
- **Paid queries on followers** run on the follower's state, which lags the producer by up to a block.
  Their receipt is logged as `ok` whatever happened, because the producer cannot check another
  node's result.
