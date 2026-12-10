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
3. **Everything that changes state is a signed, ordered, replayable log entry.** Every node replays
   every block and must reach the same state, byte for byte. A block that does not is refused.
4. **Users pay for what they use:** a fee per transaction and rent per KiB stored per block.

---

## 2. Processes and database roles

```text
 wallet / app ──HTTP──▶ API daemon ──────────▶ PostgreSQL
 miner ───────HTTP──▶   (sqlchaind/api.py)      ├ sqlchain.*   consensus: chain_state, ledger,
                                                │              tx_log, blocks + functions
 peers ◀──────HTTP──▶ network daemon ─────────▶ ├ node.*       local: settings, mempool, peers,
                      (sqlchaind/net.py)        │              block_store, templates
                                                ├ schema_<id>  account data
                                                └ extension: sqlchain_exec
```

The cluster holds a second copy of the chain database, `sqlchain_final`: the checkpoint that the
network daemon uses to undo blocks (NETWORK.md §5).

| Database role | Who | Can |
|---|---|---|
| superuser (`root`) | the operator, `sqlchain.py`, and the network daemon's `--admin-db` connection (checkpoints, NETWORK.md §5) | everything; owns every chain function |
| `sqlchain_node` | the daemons | call the entry points (`submit_tx`, `serve_query`, `build_block`, `import_block`, …); read and write `node.*`; read the whole log |
| `anonymous` | free reads | read-only, 5 s statement timeout; chain tables, and what accounts grant to `PUBLIC` |
| `role_<id>` | account SQL, only inside `sqlchain_exec.run` | its own schema; what other accounts grant it; public chain state |

Entry points are `SECURITY DEFINER` functions owned by the superuser. Each starts with
`sqlchain.entry_guard()`, which refuses two cases:
- a call from inside account SQL;
- a transaction isolation level other than `READ COMMITTED`.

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

**Any well-formed key is an address.** `sqlchain.valid_pub` takes 33 bytes that start with 02 or 03,
and does not check that the rest is the x of a point of the curve (about half of all values are
not). Credits sent to such a key make an account that can never sign, so they cannot be spent;
rent deletes the account when they run out. Faucets refuse such keys (`sqlchaind/keys.valid_pub`);
nothing else needs to.

**Contracts come for free.** A `SECURITY DEFINER` function that `role_2` creates and grants to others
runs with `role_2`'s rights. Inside it, `current_user` is `role_2`, so the chain says who is on the
other side:

- `sqlchain.caller()`: the account whose code called the running function. That is the signer when
  its own SQL calls it, directly or through the signer's own functions, and the owner of the calling
  function when another account's function calls it. NULL when nobody is: in free reads, and inside
  foreign key actions, which PostgreSQL runs as the table owner without a function call. A contract
  authorizes with `caller()`. A mailbox records it as the sender.
- `sqlchain.tx_account()`: the account that signed the transaction, wherever the code runs. It is not
  for authorization: when Bob calls Mallory's function, which calls Carol's, Carol's function would
  see Bob in `tx_account()`, and Mallory could act in his name (a confused deputy). With `caller()`,
  Carol sees Mallory.

The extension keeps the record of calls (`sqlchain_exec.caller()`): the current user at each function
call it checks inside the sandbox (§5), dropped when the call ends or fails.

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
| `exec` | runs `payload` as `role_<acc_id>` when a block includes it; changes state; a failure is logged as `error` and still pays | strict: last + 1 | burned, except the block builder's share (§7.5) |
| `query` | runs `payload` read-only on the serving node at once and returns rows; only the receipt goes into a block | any unused number; valid while the open height is within `query_window` blocks after `ref_height` | `fee_to`: the node that served it |
| `transfer` | moves `amount` to `to_pub`, creating that account if needed | strict | as `exec` |

Two more kinds appear only in the log. `genesis` entries hold the config and the allocations of
block 0. `coinbase` entries pay the block reward and the builder's share of the fees (§7.5).

### 4.2 Signed message

`sqlchain.tx_message()` in SQL and `sqlchaind/tx.py` in Python build the same bytes:

```text
msg = 'SQLCHAIN/tx/v1' ‖ chain_id (32) ‖ kind (1: exec 1, query 2, transfer 3)
    ‖ int8(acc_id) ‖ int8(nonce) ‖ int8(fee) ‖ int8(ref_height)
    ‖ fee_to (33) ‖ to_pub (33) ‖ int8(amount) ‖ sha256(utf8(payload))
signature = secp256k1 ECDSA over sha256(msg), 64 bytes r‖s     (sqlchain_exec: libsecp256k1, low or high s)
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

A transaction takes effect when a block includes it (NETWORK.md §3). `POST /tx` with an `exec` or
`transfer` (`sqlchain.submit_tx`) pools it and answers with a **dry run** on the node's current
state:

```json
{"status": "pending", "tx_hash": "…", "accepted": true,
 "dry_run": {"status": "ok",
             "result": {"columns": ["id", "at"], "rows": [[1, "2026-12-07 12:21:02.961+00"]],
                        "rows_affected": 1, "truncated": false}}}
```

The dry run replays the account's earlier pooled transactions first. When more than
`dry_run_max_pending` of them (a node setting, 16 by default) are waiting, it is skipped:
`"dry_run": {"status": "skipped", "pending": n}`. Replaying them all for every new transaction
would cost O(n²) under the chain lock.

`GET /tx/{tx_hash}` then gives the logged entry, with its `status` (`ok` or `error`), `seq` and
`height`, once a block includes it. A paid `query` (`sqlchain.serve_query`) answers at once with
`status`, `result`, `served_by` and `height`.

A result describes the last statement of the payload. Numbers, booleans and JSON keep their JSON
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
| SQ005 | nonce ahead: pooled until its turn (the dry run reports it) | 202 |
| SQ006 | fee too low | 402 |
| SQ007 | not enough credits | 402 |
| SQ008 | not allowed on this node (no node key, query for another node, free reads off, pruned) | 403 (410 for pruned blocks) |
| SQ009 | duplicate transaction | 409 |
| SQ010 | bad mining request (unknown template, bad keys) | 422 |
| SQ011 | invalid block: a header, outcome or state mismatch | 422 |
| SQ012 | the block does not extend this node's tip (stored for fork choice) | 409 |
| SQ013 | the transaction ran out of time when the block was built: not included | 422 |
| SQ014 | the block is dated more than `max_future_ms` ahead of this node's clock: not stored, send it later | 422 |

Also: `57014` (timeout) gives 408, a database that is unreachable gives 503, and other `42xxx` errors give 400.

### 4.6 Reads

Reading costs the node work, so by default it is paid (decision D3):

- **Paid query** (`kind: query`): signed, and paid to the node that serves it. The client sets
  `fee_to` to that node's `node_pub`, from `/status`. The node serves it on its own state
  (`sqlchain.serve_query`) and keeps the receipt in its pool, from where it spreads like any
  transaction. A block logs the receipt without running the query again, and the fee then moves
  to the serving node in every node's ledger.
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
- **Cancels the SQL** after `timeout_ms` (`tx_timeout_ms` from genesis). When a block is built, a
  transaction that times out is left out (SQ013), because its outcome would depend on the
  machine. Imports replay with a 10× longer limit (`replay_timeout_ms`), so a slower machine does
  not diverge.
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
  (`apps/messaging/inbox.sql` is an example). The same hook records who each such call runs as,
  for `sqlchain.caller()` (§3).
- **Does not grant `MAINTAIN`** (`GRANT ALL` includes it): with it another account could run
  `REFRESH MATERIALIZED VIEW`, `REINDEX`, `CLUSTER` or `ANALYZE` on a table, which run its owner's
  code without a function call, so `caller()` could not tell who started them.
- For state-changing SQL, installs a **post-parse-analysis hook** that rejects values that differ
  between nodes:
  - system columns (`xmin`, `ctid`, …);
  - OID, xid and LSN typed values, also inside domains, arrays, ranges and composite types
    (except the regclass constant in `nextval('seq')`), and stored expressions (`pg_node_tree`,
    such as `pg_attrdef.adbin`), which name objects by OID;
  - whole-row references to catalogs;
  - `session_user` and `current_catalog`;
  - collations other than `C`, `POSIX` and the builtin provider's (`ucs_basic`, `pg_c_utf8`,
    `pg_unicode_fast`). ICU collations and the C library's locales sort and change case the way
    the library installed on the machine does, which differs between systems and versions;
  - `EXPLAIN`: plans and costs follow each node's table statistics.

  The same rules apply to the expressions inside DDL, which never pass through parse analysis:
  - **Stored expressions:** column defaults, generated columns, CHECK constraints of tables and
    domains, index expressions and predicates, policies, trigger `WHEN` conditions, function
    parameter defaults and `BEGIN ATOMIC` bodies, domain defaults, statistics expressions. They
    are checked by an object access hook, which Postgres calls once the catalog row is written
    and before anything uses it. `ALTER TABLE` fills a new column, validates a constraint and
    builds an index in the same command, so a check at the end of the command would come too
    late: a node-local value could already have made the command fail with a different error on
    some nodes, and SQL can catch errors and act on which one it got.
  - **Evaluated but not stored:** `ALTER COLUMN … TYPE … USING` and partition bounds. A utility
    hook analyses them before the statement runs, as Postgres will.
  - **Partition key expressions:** checked when `CREATE TABLE` returns, before the table can hold
    a row. Hash partition keys may not hold enums or `aclitem`s: an enum value is the OID of its
    label and an `aclitem` holds role OIDs, so each node would hash a row to another partition.
  - `CALL` arguments.

The caller runs `run()` inside a PL/pgSQL `BEGIN … EXCEPTION` block. An error therefore rolls back the
SQL's changes and restores the identity, while the fee and the log entry stay.

Around it, in SQL (`db/90_permissions.sql`):
- **Revoked from `PUBLIC`:**
  - volatile and node-local functions: `random()`, `clock_timestamp()`, `pg_sleep()`, advisory
    locks, large objects, `current_setting()`, `txid_current()`, relation sizes, statistics, …;
  - stored column sizes (`pg_column_size()`): a large value is stored compressed, and the
    compressed size of one that holds OIDs (an enum array, a row of an account's type)
    differs between nodes (rent is charged on uncompressed sizes, §8);
  - floating-point maths from the machine's maths library, whose last bits differ between
    libraries, their versions and CPUs: `exp`, `ln`, `log`, `power` and `^`, `cbrt`,
    trigonometry, `erf`, `gamma`, and `ts_rank` and `polygon(circle)`, which use it. `numeric`
    has exact `exp`, `ln`, `log`, `power` and `sqrt` (`power(2::numeric, 10)`; with integer
    arguments `power(2, 10)` picks the float version). `+ - * /` and `sqrt` on floats stay:
    IEEE 754 makes them exact on every machine, and PostgreSQL is built with
    `-ffp-contract=off` so that the compiler does not fuse them (§9);
  - the hashes of values that hold OIDs (enums, `aclitem`, and the arrays, rows and ranges that
    contain them), and the binary form of arrays and rows (`array_send`, `record_send`), which
    names their types' OIDs;
  - catalog views that differ between nodes: `pg_settings`, `pg_stat_*`, `pg_roles`, …;
  - the physical columns of `pg_class`, and `pg_attribute.attoptions`, where PostgreSQL keeps
    each column's version, a WAL position;
  - the versions of the machine's ICU and C libraries (`pg_collation_actual_version`,
    `icu_unicode_version`, …). For the same reason the chain database keeps only the collations
    above, and `unicode` (built in, unusable here) without a version: `initdb` adds one for each
    locale of the machine's ICU and C library to `pg_collation`.
- **DDL guards (event triggers):**
  - no `CREATE RULE`, schemas, extensions, publications, subscriptions or collations from
    account SQL;
  - no unlogged tables;
  - sequences must use `CACHE 1`;
  - no columns of tables or composite types that could hold such values (`oid`, `regclass`, `xid`,
    …, also through a domain, an array, a range or a composite type). A value can reach a column
    without a statement of that type (a column default, `ALTER … USING`, a PL/pgSQL assignment),
    and a `regclass` prints the name of its table, which changes without its row changing;
  - columns (of tables and composite types), indexes, partition keys, domains and range types
    may use only the collations allowed above.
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
- who received the fee (`fee_acc`).

Its `entry_hash` chains it into the block's `tx_root`. It is computed from the columns above,
not stored, and so is the payload's hash (`sqlchain.entry_json` adds both):

```text
entry_hash = sha256('SQLCHAIN/entry/v1' ‖ int8(seq) ‖ int8(ts) ‖ tx_hash ‖ ok (1 byte) ‖ int8(fee_acc))
tx_root    = h_n, where h_0 = 32 zero bytes and h_i = sha256(h_{i−1} ‖ entry_hash_i)
```

The log grows with the chain, so it stores only what cannot be derived. Its columns are ordered
fixed-width first (less alignment padding). `tx_hash` has a hash index rather than a unique
B-tree, at half the size: it is unique by construction (`check_tx` refuses a transaction already
in the log; coinbase and genesis hashes commit to their height and output index). The index on
the sender covers only entries that have one. `blocks.pow_hash` has a hash index too.

Timestamps never decrease. `chain_state` keeps the open height, the last `seq` and `ts`, and the
open block's running `tx_root`.

---

## 7. Blocks and mining

### 7.1 Lifecycle

```text
 clients ──tx──▶ pool (node.mempool) on every node, by gossip
 miner ──GET /mining/template──▶ a node builds block n on its tip from its pool (build_block):
                                 apply the transactions, the coinbase, seal; roll it all back;
                                 sign the header with the node key; keep it in node.templates
 miner: search for a nonce; a new block_hash in the polled template means start over
 miner ──POST /mining/submit──▶ the node stores the mined block and imports it (import_block),
                                 like any block from a peer; the network daemon pushes it
```

Any node builds blocks and any key mines (decision D4, NETWORK.md §2). Several templates can wait
for proof of work at once, on any branch: they are only rows in `node.templates`, and the chain
changes only when a mined block is imported. Transactions take effect then. Clients that need
the outcome wait for the block (NETWORK.md §3).

`build_block` takes pooled transactions by account and nonce, up to 500 entries, in passes until
none more apply. It drops the ones that can never apply (stale, bad, timed out) and keeps those
that may apply later.

### 7.2 Sealing (`sqlchain.seal_block`, shared by templates, imports and genesis)

1. Delete accounts whose `expires_at` is before this block (§8).
2. Recompute the logical size and content hash (`sqlchain.account_state`) of the accounts the
   block may have changed (`sqlchain.changed_accounts`), and of 1/1024 of the accounts in turn
   (`id % 1024 = height % 1024`). Where they changed, charge rent up to this block at the old
   rate, then set the new rate. What the block changed is what PostgreSQL records, whoever made
   the change, not who sent the transactions:
   - rows: the tables whose row counters moved since the block started (`sqlchain.write_counts()`
     at the start; the counters also hold the last transactions before it, which differ from
     node to node);
   - definitions and privileges: the rows the block wrote to any catalog (their `xmin`), and the
     objects of other accounts that depend on them (`pg_depend`): a renamed table, column,
     function, operator or enum label changes what their definitions and rows print;
   - objects dropped or moved away (per-schema object counts) and sequence positions, compared
     with the last seal's in `sqlchain.account_marks`, a node-side table.

   Every node that runs the block gets the same list.
3. Write the header:

```text
block_hash  = sha256('SQLCHAIN/block/v3' ‖ int8(height) ‖ prev_hash ‖ tx_root ‖ ledger_hash
                     ‖ int8(ts) ‖ int8(difficulty) ‖ server_pub ‖ miner_pub)
ledger_hash = sha256 over the ledger rows in id order, each
              sha256(int8 id ‖ pub ‖ int8 credits ‖ int8 nonce ‖ int8 storage_bytes
                     ‖ int8 rent_per_block ‖ int8 rent_paid_height ‖ state_hash)
prev_hash   = pow_hash of the previous block (zeros for block 0)
chain_work  = chain_work of the previous block + difficulty
```

`state_hash` covers each account's tables (each table's rows as a set: the SHA-256 of the sorted
SHA-256 digests of the rows in text form, `sqlchain_exec.set_hash`) and functions. The
`ledger_hash` is therefore the **state hash** of the database after the block: it commits to all
account data, not just balances. The block's timestamp must be after the previous block's and not
before its last entry, and at most `max_future_ms` ahead of the importing node's clock (SQ014: not
invalid, only too early; the block is accepted once the clock has caught up).

### 7.3 Server signature

The node that builds a block (`server_pub`) signs it:

```text
seal_message = 'SQLCHAIN/seal/v2' ‖ block_hash          signed by server_pub
```

The API daemon holds the node key (`--key-file`, which must match the `node_pub` setting) and signs
when it builds a template. `import_block` and the block store's header check verify the signature.
The signature says which node vouched for the block's entries and the state after them, and the
coinbase pays that node its share of the fees (§7.5).

### 7.4 Proof of work and difficulty

```text
pow_hash = sha256(block_hash ‖ int8(nonce))
valid    = pow_hash × difficulty < 2^256      (pow_hash as a 256-bit big-endian number)
```

`difficulty` is the expected number of hashes per block, and also what the block adds to
`chain_work`.

`pow_hash` is also the block's id. `sqlchaind/miner.py` searches inline or with several processes.
`miner.py` at the root is the original standalone miner, and does not know this header.

`sqlchain.next_difficulty` retargets as Bitcoin does. The difficulty stays the same for
`retarget_blocks` blocks; at every multiple of `retarget_blocks` it is scaled by how long the last
`retarget_blocks` blocks took against `block_rate_ms` each:

```text
new = old × (N × block_rate_ms) / (ts(h−1) − ts(h−1−N))      N = retarget_blocks
```

- at most 4× up or down per retarget;
- integer arithmetic only, so every node gets the same number;
- block 0 (dated by the genesis document) is left out of the first span;
- the result stays within `[min_difficulty, max_difficulty]`.

Because the span comes from block timestamps, a builder could lower the difficulty by dating
blocks in the future. Nodes refuse blocks more than `max_future_ms` ahead of their clock (SQ014),
as Bitcoin does (2 hours there), and every timestamp must be after its parent's.

Importing nodes recompute the difficulty and refuse a block that does not match. Fork choice
follows the branch with the most `chain_work` (NETWORK.md §4.3).

### 7.5 Coinbase

The last entries of every block, after its transactions (`sqlchain.coinbase_outputs`):
- output 0 pays `block_reward` to `miner_pub`;
- output 1 pays `share = block_fees × server_fee_share_bp / 10000` to `server_pub`, where
  `block_fees` is the sum of the block's `exec` and `transfer` fees.

The rest of those fees is burned. Outputs of zero are left out. Query fees go to the serving node
(`fee_to`) and are not part of `block_fees`. Importing nodes require exactly these outputs.

### 7.6 Genesis and `chain_id`

A genesis document holds a timestamp, the consensus `config` (all keys required), and allocations:

```json
{"timestamp": 1796601600000,
 "config": {"block_reward": 1000000000000, "server_fee_share_bp": 5000, "confirmations": 3,
            "block_rate_ms": 10000, "initial_difficulty": 4194304, "min_difficulty": 65536,
            "max_difficulty": 2305843009213693952, "retarget_blocks": 60, "max_future_ms": 60000,
            "min_fee_exec": 1000, "min_fee_query": 100, "min_fee_transfer": 100,
            "fee_per_byte": 1, "rent_per_kib_block": 10, "account_overhead_bytes": 256,
            "object_overhead_bytes": 256, "tx_timeout_ms": 2000, "max_payload_bytes": 65536,
            "max_result_rows": 1000, "query_window": 100},
 "allocations": [{"pub": "03…", "credits": 1000000000000}]}
```

`confirmations` is how far the final checkpoint stays behind the tip (NETWORK.md §5). There is no
key with authority over the chain.

`sqlchain.init_genesis` logs the document as block 0 and seals it with difficulty 0. The server
and miner keys are zero, and the nonce is 0. `chain_id = pow_hash(block 0)`. Every node that
applies the same document, with the same PostgreSQL build, gets the same `chain_id`.
`GET /genesis` rebuilds the document from block 0 (`sqlchain.genesis_doc`), so that new nodes can
join and the checkpoint database can be created.

---

## 8. Storage rent

Rent is charged on **logical** size, which is the same on every node; physical size depends on
vacuum timing.

```text
storage_bytes  = account_overhead_bytes
               + Σ over relations (object_overhead_bytes + Σ row_bytes(row))
               + Σ over functions (object_overhead_bytes + length(source))
rent_per_block = ceil(storage_bytes × rent_per_kib_block / 1024)
expires_at     = rent_paid_height + credits / rent_per_block      (generated, indexed)
```

`sqlchain_exec.row_bytes(row)` is the row's size with nothing in it compressed: what
`pg_column_size(row)` gives for the same row stored uncompressed (tuple header, null bitmap,
alignment and values, with PostgreSQL's 64-bit layout). It reads each value's uncompressed size
from its header, without decompressing it. PostgreSQL compresses large values, and the compressed
size of a value that holds OIDs (an enum array, a value of a composite type, a range) differs
between nodes, whose OIDs differ. A value of a composite type can keep compressed fields inside
it, also in an array, range or multirange: `row_bytes` measures those uncompressed as well.

Rent is **lazy**: `credits` is the balance at `rent_paid_height`. The rent owed since then is
settled whenever the account sends a transaction, or when its size changes at a seal. A transaction
can only spend `spendable` (credits minus the rent owed). At each seal, accounts with
`expires_at < height` are deleted, found through the index.

---

## 9. Determinism

Every node must compute exactly what the block's builder computed. Besides the sandbox rules (§5):

- **Recorded inputs:** `now()` comes from the log entry's `ts`. Block timestamps and difficulty come
  from the header and are checked. A transaction that times out while the block is built is left
  out, so no outcome depends on a machine's speed.
- **Recorded failures:** if an `exec` failed where the block was built, the importing node runs it
  too (sequences may advance) and keeps nothing. If it succeeded there but fails here, the block is
  invalid (`SQ011`).
- **Templates and dry runs leave no trace:** they run in a subtransaction that is rolled back, and
  sequence positions are put back (`sequence_state`, `restore_sequences`), so the next real block
  numbers rows as on every other node.
- **Sequences** are replayed in order with `CACHE 1`, and session state is reset (§5).
- **Same software and cluster settings on every node:**
  - the same PostgreSQL release (the `postgres` submodule) and extension versions.
    `sqlchain.apply_database_settings` refuses another release; a minor release changes results
    too (time zone data, case mapping, bug fixes). `sqlchain.py build` compiles with
    `-ffp-contract=off`: where the CPU can (ARM), compilers otherwise fuse `a * b + c` into one
    instruction that rounds once, and float results would differ between x86 and ARM nodes. It
    builds from clean when the release or these flags change, as the build does not track
    header dependencies;
  - a cluster made with `initdb --no-locale -E UTF8` (collation and encoding change sort order and
    hashes). `sqlchain.apply_database_settings` refuses a database with another locale or
    encoding, and account SQL may only use collations that do not depend on the machine (§5);
  - one chain database per cluster, named `sqlchain`, because account roles are cluster-wide.

  `sqlchain.py init` does all of this. `--join` refuses a node whose genesis gives a different `chain_id`.
- **Checked, not prevented:** SQL whose result depends on physical row order, such as `LIMIT` without
  `ORDER BY`, or `TABLESAMPLE`, can give different results on different nodes. A node that gets
  another `ledger_hash` refuses the block and reports it (`sync_error`, NETWORK.md §4.4). The
  chain goes on with the nodes that agree with the builder (§10).

---

## 10. Known limitations of the design

- **Changes outside blocks.** Sealing hashes again the accounts the block changed, as PostgreSQL
  records it (`sqlchain.changed_accounts`), and 1/1024 of the accounts in turn. A change made
  outside a block, such as a hand edit of one node's database, is found when a block changes that
  account or its turn comes (at most 1024 blocks), not at the next block. Per block, sealing still
  reads every table's counters and every sequence: O(tables), but no rows. A transaction that a
  builder tries and drops (it never enters a block) can add to the builder's list: that only
  costs it a hash.
- **Row-order dependence** (§9) is detected, not prevented.
- **Shared tables.** The sandbox refuses another account's code unless it runs as its owner (§5).
  A table that grants writes to others therefore cannot have invoker triggers or defaults. The
  pattern for shared data is the owner's `SECURITY DEFINER` functions, which identify the caller
  with `sqlchain.caller()` (§3), as in the messaging kits (docs/MESSAGING.md). A `SECURITY DEFINER`
  function must set its own `search_path`. Otherwise, the caller's schema can shadow the names it
  uses; the owner check then refuses the caller's functions, but tables and operators of the
  caller's schema can still be picked up.
- **Expressions of others' tables run as part of your statement.** A view, a column default, a
  generated column or a policy of another account's table calls functions from your statement, not
  from a function of its owner: a `SECURITY DEFINER` function it calls sees you as `caller()`. So
  a contract's functions must not read other accounts' tables (a hostile table could make it call
  third parties in its caller's name), and a client reads others' tables in a read-only query or a
  free read, never in an `exec` that also writes.
- **The builder chooses order and inclusion.** Importing nodes check every outcome by replaying,
  but the node that builds a block decides which pooled transactions go in, and in what order. It
  can leave some out; another node's block includes them later.
- **Paid queries are not checked.** The serving node's answer is not replayed by anyone. The
  receipt proves that the client paid, not what the node answered.
- **Writes are not immediate.** A write takes effect when a block includes it, and a block can still
  be undone by a reorganisation until it is `confirmations` deep (NETWORK.md §5). The dry run is
  a forecast.
- Network-level limitations (forks, timestamps, reorganisation cost) are in NETWORK.md §9.
