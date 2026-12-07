# SQLChain

A blockchain that lives inside PostgreSQL. The database is the node: every account is a Postgres
role with its own schema, and users change the shared state by sending **signed SQL transactions**.
The node runs each transaction as the sender's role and charges them credits for it. A separate
**miner** process seals blocks with proof of work (target around 10 s per block, not final).

> **Status: experimental and not secure yet.** Single node only. The sandbox can currently be escaped
> and invalid signatures are accepted. See [Current status](#current-status) and [TASKS.md](TASKS.md).

## How it works

| Concept | In PostgreSQL |
|---|---|
| Account | A row in `ledger`: `id`, `credits`, `nonce`, `pub` (33-byte compressed secp256k1 key) |
| Account sandbox | Role `role_<id>` and schema `schema_<id>`, created by a trigger when a `ledger` row is inserted |
| Transaction | `submit_transaction(acc_id, type, sql, nonce, fee, signature)` checks the nonce and the ECDSA signature (via [`pg_ecdsa_verify`](https://github.com/DarkZeros/pg_ecdsa_verify)), deducts the fee, and runs `sql` as `role_<id>` |
| Transaction types | `batch` changes state; `select` returns rows to the caller |
| Block contents | `block_transactions_<n>`: every transaction executed in block `n` |
| Chain | `blockchain`: `block_hash`, `ledger_hash`, miner `pub`, `nonce` |
| Permissions between users | Plain Postgres grants, e.g. `GRANT SELECT ON schema_1.t TO role_2` |
| Storage rent | `process_storage_costs()` charges each account per byte it owns, every block. At 0 credits, the account and everything it owns are deleted. |

Intended block cycle:

1. Clients submit transactions; the node runs them immediately as part of the open block.
2. The node seals the block and gives out a template: a hash of the block's transactions plus a hash of the ledger.
3. `miner.py` looks for a `nonce` such that
   `sha256(block_hash ‖ ledger_hash ‖ miner_pub ‖ nonce)` starts with N zero bits.
4. The miner posts the solution; the node verifies it, appends the block and pays the reward.

Steps 2 and 4 do not exist yet. The target design is in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Current status

Reviewed on 2026-12-07 against a fresh scratch cluster built from this repository.

**Works**

- Building PostgreSQL 18 from the `postgres` submodule, and the `pg_ecdsa_verify` Rust extension.
- Creating accounts: inserting into `ledger` creates the role and schema.
- `submit_transaction` with a valid signature: `batch` creates tables and rows in the account's schema;
  `select` returns rows; a reused nonce is rejected; user SQL cannot read `ledger`.
- Keys and signatures from `crypto.py` match what the database verifies.
- `miner.py` as a standalone proof-of-work search.

**Broken or missing**

- `./sqlchain.py --setup` fails, because `00_config.sql` creates `pgcrypto`, which is never installed.
  On a fresh clone, `--build` also stops before building `pg_ecdsa_verify` (see [Getting started](#getting-started)).
- **Invalid signatures are accepted.** They are logged as a `NOTICE`, not rejected.
- **The sandbox can be escaped.** User SQL can run `RESET ROLE` and act as the connection's superuser.
- The `anonymous` role cannot call `submit_transaction`.
- No block production: `close_block` and `mine_block` reference the old schema and fail, and nothing
  verifies a mined block.
- `transfer_credits` cannot work, and `./sqlchain.py --test` tests the old schema.
- No networking (ideas in [docs/NETWORK.md](docs/NETWORK.md)) and no app yet (design in [docs/ANDROID.md](docs/ANDROID.md)).

Every item, with file references and fixes, is in [TASKS.md](TASKS.md).

## Repository layout

```text
db/                          SQL applied in name order by `sqlchain.py --setup`
  00_config.sql              extensions; system_config (reward, costs, difficulty, block rate)
  01_tables.sql              ledger, blockchain, block_transactions_template
  02_table_triggers.sql      new ledger row → role_<id> + schema_<id>
  03_functions_private.sql   storage rent, account cleanup, transfer_credits (+ old hashing code)
  04_functions_public.sql    submit_transaction (+ old close_block / mine_block)
  05_permissions.sql         anonymous role (genesis section commented out)
  99_test.sql                funds the default-mnemonic test key as account 1 with 10,000 credits
sqlchain.py                  build / run / set up / stop the local node
crypto.py                    BIP39 → secp256k1 keys, signing helper
miner.py                     standalone proof-of-work nonce search
postgres/                    submodule: PostgreSQL REL_18_0
pg_ecdsa_verify/             submodule: ECDSA verification extension (Rust/pgrx), fork with 33-byte keys
docs/                        design documents
TASKS.md                     roadmap, task list, open decisions
postgres_build/, postgres_data/   generated (git-ignored): PG install, data directory
```

## Getting started

### Prerequisites (Debian/Ubuntu)

```bash
sudo apt install build-essential bison flex pkg-config libssl-dev zlib1g-dev python3-dev libclang-dev
curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh     # Rust
cargo install --locked cargo-pgrx --version 0.16.1                  # pg_ecdsa_verify uses pgrx 0.16
```

### Clone

```bash
git clone git@github.com:DarkZeros/sqlchain.git && cd sqlchain
# The pinned pg_ecdsa_verify commit exists only in the fork; .gitmodules still points upstream (T02)
git submodule set-url pg_ecdsa_verify https://github.com/DarkZeros/pg_ecdsa_verify
git submodule update --init
```

### Python environment

```bash
python3 -m venv venv && . venv/bin/activate
pip install -r requirements.txt tqdm
```

### Build, run and set up

Run these from the repository root (`sqlchain.py` uses the current directory).

```bash
./sqlchain.py --build      # compiles PostgreSQL into postgres_build/ (takes a while)
```

Until T05 is fixed, `--build` stops at the pgcrypto step and does not build the extension. Build it by hand:

```bash
PGC=$PWD/postgres_build/bin/pg_config
(cd pg_ecdsa_verify && cargo pgrx init --pg18 "$PGC" && cargo pgrx install -c "$PGC")
```

Then remove `CREATE EXTENSION IF NOT EXISTS pgcrypto;` from `db/00_config.sql` (nothing uses it), and:

```bash
./sqlchain.py --setup      # ⚠ deletes postgres_data/, then initdb, start on :5400, create DB, apply db/*.sql
./sqlchain.py --status
./sqlchain.py --stop
./postgres_build/bin/psql -h localhost -p 5400 -U root sqlchain
```

The server allows passwordless (`trust`) connections from localhost. Use it for development only.

### Send a transaction

`99_test.sql` funds the key derived from `crypto.py`'s default mnemonic as account 1. Run this from the
repository root so `crypto` can be imported:

```python
import psycopg2
from crypto import key_from_mnemonic, sign, DEFAULT_MNEMONIC

priv = key_from_mnemonic(DEFAULT_MNEMONIC)
conn = psycopg2.connect(host="localhost", port=5400, user="root", dbname="sqlchain")
conn.autocommit = True
cur = conn.cursor()

def submit(acc, tx_type, sql, nonce, fee):
    # Current signed message: acc ‖ nonce ‖ type ‖ fee ‖ sql as text (to be replaced, T15)
    sig, _, _ = sign(priv, f"{acc}{nonce}{tx_type}{fee}{sql}".encode())
    # The column list after AS must match the query's columns (to be replaced by jsonb, T18)
    cur.execute("SELECT * FROM submit_transaction(%s, %s, %s, %s, %s, %s) AS t(v text)",
                (acc, tx_type, sql, nonce, fee, sig))
    return cur.fetchall()

submit(1, "batch", "CREATE TABLE schema_1.notes(body text); INSERT INTO schema_1.notes VALUES ('hi')", 1, 10)
print(submit(1, "select", "SELECT body FROM schema_1.notes", 2, 10))   # [('hi',)]
```

To sign by hand: `python3 crypto.py --data '<acc><nonce><type><fee><sql>'` prints the key and the
64-byte signature.

### Mine (standalone for now)

```bash
python3 miner.py --block-hash <64 hex chars> --ledger-hash <64 hex chars> --target-zeros 20
```

It prints the best nonce it finds. Nothing accepts the result yet (T31, T32).

## Documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): accounts, transactions, the SQL sandbox, block and
  mining protocol, storage rent, determinism
- [docs/NETWORK.md](docs/NETWORK.md): multi-node ideas (followers, leader election, rollback, sync)
- [docs/ANDROID.md](docs/ANDROID.md): design of the messaging app built on inbox tables and grants
- [TASKS.md](TASKS.md): milestones, tasks and open decisions

## License

The `postgres` submodule is under the PostgreSQL License, and `pg_ecdsa_verify` under its own license
(MIT). SQLChain's own code is provided as-is for experimental and educational use. It is not intended
to hold real value.
