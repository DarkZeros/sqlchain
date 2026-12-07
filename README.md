# SQLChain

A blockchain that lives inside PostgreSQL. The database is the node: every account is a Postgres
role with its own schema, and users change the shared state by sending **signed SQL transactions**.
A node runs each transaction as the sender's role, in a sandbox, and charges credits for it. A
separate **miner** seals blocks with proof of work (target 10 s per block). **Follower** nodes
replay every block and check that they reach the same state.

> **Status: experimental (v1).** A local network works end to end: one producer, followers that
> verify it, a miner, an HTTP API, a wallet CLI, an
> encrypted messaging kit and an Android messenger, with 193 tests. It has not been reviewed for
> security or run on a public network yet, and the chain is not meant to hold real value. Open
> work is in [TASKS.md](TASKS.md).

## How it works

| Concept | In PostgreSQL |
|---|---|
| Account | A row in `sqlchain.ledger` (`id`, `pub`, `credits`, `nonce`, rent fields), plus role `role_<id>` and schema `schema_<id>`. An account is created the first time someone sends credits to its 33-byte secp256k1 public key. |
| `exec` transaction | SQL that changes state. Runs as `role_<id>` with `search_path = schema_<id>`, in the [`sqlchain_exec`](ext/sqlchain_exec) sandbox. Strict nonce (last + 1). The fee goes to the producer, and a failed statement still pays. |
| `query` transaction | Read-only SQL. Paid to the node that runs it (`fee_to`), which can be a follower. The receipt is logged, but the rows only go back to the caller. |
| `transfer` transaction | Moves credits to a public key, creating that account if needed. |
| Free read | Optional per node: read-only SQL as the role `anonymous`, without a signature or fee. |
| Sharing data | Plain Postgres grants, run as `exec`: `GRANT SELECT ON notes TO role_2`. `SECURITY DEFINER` functions act as contracts, and `sqlchain.tx_account()` tells them who signed the transaction. |
| Log | `sqlchain.tx_log`: every entry in execution order. Each block's `tx_root` is a running hash over its entries. |
| Block | `sqlchain.blocks`: `prev_hash`, `tx_root`, `ledger_hash`, timestamp, difficulty. The producer key from genesis signs it, and a miner finds the proof of work. |
| Storage rent | Every block, accounts pay per KiB of their schema's *logical* size. Accounts that can no longer pay are deleted with everything they own. |

The block cycle:

1. Clients send transactions. The producer runs each one at once, in the open block, and returns the result.
2. A miner asks for a template. The producer **seals** the open block (rent, `ledger_hash`, header),
   **signs** it with its key, and new transactions go to the next block.
3. The miner looks for a `nonce` with
   `sha256(block_hash ‖ ledger_hash ‖ miner_pub ‖ nonce)` below the target (`difficulty` leading zero bits).
4. The producer checks the solution and pays the block reward to the miner. A share set in genesis
   goes to the producer (1 % on the local chain).
5. Followers fetch the mined block, replay its entries, seal it themselves, and require identical
   hashes, the producer's signature and valid proof of work. A follower that disagrees stops and
   reports it.

Details: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) (one node) and [docs/NETWORK.md](docs/NETWORK.md)
(several nodes).

## Processes

```text
 wallet / app ──HTTP──▶ API daemon ──SQL──▶ PostgreSQL (+ pg_ecdsa_verify, sqlchain_exec)
 miner ───────HTTP──▶   (sqlchaind api)       chain rules, ledger, log, blocks: all in SQL
                              ▲
 other nodes ◀──HTTP──▶ network daemon (sqlchaind net): sync blocks, forward the pool, find peers
```

`python -m sqlchaind node` runs the API and the network daemon in one process, and
`./sqlchain.py start` uses it. The miner is separate (`python -m sqlchaind miner`) and needs nothing but
the producer's URL.

## Quick start (local network)

### Prerequisites (Debian/Ubuntu)

```bash
sudo apt install build-essential bison flex pkg-config libssl-dev zlib1g-dev libreadline-dev \
                 python3-dev python3-venv libclang-dev
curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh     # Rust
cargo install --locked cargo-pgrx --version 0.16.1                  # both extensions use pgrx 0.16
```

### Build

```bash
git clone --recursive git@github.com:DarkZeros/sqlchain.git && cd sqlchain
python3 -m venv venv && . venv/bin/activate && pip install -r requirements.txt
./sqlchain.py build        # PostgreSQL 18 into postgres_build/, then both extensions (takes a while)
```

An older clone needs `git submodule sync && git submodule update --init` first, because
`pg_ecdsa_verify` now points to the fork that has the pinned commit.

### Run

```bash
./sqlchain.py local --followers 2      # producer (node 0), followers 1–2, a miner; all started
./sqlchain.py status
```

| Node | PostgreSQL | API | Data | Key, logs, pid files |
|---|---|---|---|---|
| 0 (producer) | 127.0.0.1:5400 | http://127.0.0.1:8400 | `postgres_data/` | `run/node0/` |
| N (follower) | 127.0.0.1:5400+N | http://127.0.0.1:8400+N | `postgres_data_N/` | `run/nodeN/` |

The local chain is [`genesis/local.json`](genesis/local.json). Its keys come from the public development
mnemonic: key 0 is the producer, keys 1–4 hold 10^12 credits each, and the local miner mines to key 6.

`./sqlchain.py stop --all` stops everything, and `start --all` brings it back with the miner.
`./sqlchain.py wipe -n N` deletes a node and asks first. `./sqlchain.py psql -n N` opens psql as the superuser.

If `postgres_data/` holds a database from before v1, `local` refuses to touch it. Keep it by
moving it aside, or replace it with `./sqlchain.py local --force` (which asks first).

### Use

```bash
W="python -m sqlchaind wallet --api http://127.0.0.1:8401 --key-index 1"   # through follower 1

$W account                                         # balance, nonce, spendable credits
$W exec "CREATE TABLE notes(id serial PRIMARY KEY, body text, at timestamptz DEFAULT now())"
$W exec "INSERT INTO notes(body) VALUES ('hello') RETURNING id, at"
$W query "SELECT * FROM notes"                     # paid to follower 1, which serves it
$W transfer $(python -m sqlchaind wallet --key-index 9 address) 5000
$W log --mine                                      # this account's log entries
python -m sqlchaind wallet --api http://127.0.0.1:8401 read "SELECT id, credits FROM ledger"  # free read
```

`wallet keygen` prints a new random key. Use it with `--key-file FILE`, which holds the hex private key.
In Python, `sqlchaind.client.Client` does the same as the wallet (see [tests/test_05_daemons.py](tests/test_05_daemons.py)).

### Several machines

```bash
# On the producer's machine
./sqlchain.py genesis --name mynet                 # new chain: genesis/mynet.json, run/mynet-producer.key
./sqlchain.py init --genesis genesis/mynet.json --key-file run/mynet-producer.key \
                   --public-url http://producer-host:8400
SQLCHAIN_API_HOST=0.0.0.0 ./sqlchain.py start

# On each follower's machine
./sqlchain.py init --role follower --join http://producer-host:8400 --public-url http://this-host:8400
SQLCHAIN_API_HOST=0.0.0.0 ./sqlchain.py start
python -m sqlchaind miner --api http://producer-host:8400 --key-file my-miner.key   # anyone can mine
```

The producer key is the chain's authority: only blocks it signs are valid. Keep it secret and backed up.
Every machine needs the same PostgreSQL build (`./sqlchain.py build` from the same commit): `--join`
stops if this node's genesis does not give the same `chain_id`.

`init` options:
- `--upstream URL`: where a follower syncs from and sends transactions. The default is the producer it finds among its peers.
- `--seeds URL,…`: peers to start discovery from.
- `--keep-blocks N`: prune transaction bodies older than N blocks.
- `--public-url URL`: the URL other nodes reach this node at.
- `--no-free-reads`: turn free reads off.

The API listens on 127.0.0.1 unless `SQLCHAIN_API_HOST` says otherwise. It has no TLS or rate limits
yet (see the limitations below), so prefer a reverse proxy with TLS in front of it.

## API

| Endpoint | What |
|---|---|
| `GET /status` | chain id, role, heights, accounts, pool, peers, config, sync error |
| `GET /genesis` | the genesis document (for joining) |
| `GET /headers?from&limit`, `GET /blocks/{h}` | headers, or a mined block with its entries (410 if pruned) |
| `GET /log?from_seq&limit&acc_id&kind&height` | log entries |
| `GET /account/{id or pub}` | ledger row, `spendable`, `next_nonce` |
| `POST /tx` | a signed transaction. The producer executes it. A follower serves queries addressed to it and forwards the rest (or pools them while the producer is down). |
| `GET /tx/{hash}` | where a transaction is: log or pool |
| `POST /read` | free read-only SQL, if the node allows it |
| `GET /mempool` | the node's pool |
| `GET /mining/template`, `POST /mining/submit` | for miners (producer only) |
| `POST /p2p/tx`, `GET/POST /peers` | between nodes |

Errors come back as `{"error": {"code", "message"}}`, with codes `SQ001`–`SQ011`
([docs/ARCHITECTURE.md §4.5](docs/ARCHITECTURE.md#45-errors)).

## Tests

```bash
./sqlchain.py test            # or: pytest -q   (needs ./sqlchain.py build first)
```

Each test module creates throwaway PostgreSQL clusters on free ports, so a running local network
is not touched. The suites build on each other:

| Suite | Covers |
|---|---|
| `test_01_server.py` | genesis, `exec`/`query`/`transfer`, signatures, fees, nonces, limits, the pool |
| `test_02_security.py` | sandbox escapes, isolation between accounts, privileges, determinism guards, free reads |
| `test_03_blocks.py` | sealing, signing, mining, rewards, difficulty, rent and expiry, pruning |
| `test_04_network.py` | two nodes: pool exchange, follower import, matching hashes, query receipts, forgery |
| `test_05_daemons.py` | the same over HTTP: API, network daemon, miner, wallet, peer discovery |
| `test_06_messaging.py` | the messaging kit: inbox, contacts, limits, private tables, replay on a follower |
| `test_07_message_crypto.py` | the encrypted message format, its test vectors, a message end to end |
| `test_08_client_vectors.py` | key derivation and signed-transaction vectors for other implementations |

The Android app's core library is tested on the JVM against the same vectors, and optionally
against a running network (`cd android && ./gradlew :core:test`, [docs/ANDROID.md](docs/ANDROID.md#2-build-and-run)).

## Repository layout

```text
db/                    chain schema, applied in name order to an empty database
  00_init.sql          extensions, schemas sqlchain + node, roles anonymous + sqlchain_node
  10_tables.sql        chain_state, ledger, tx_log, blocks; node.settings, node.mempool, node.peers
  20_core.sql          encodings and hashes, accounts, rent, ledger hash, log entries
  30_tx.sql            transactions: checks, execution, pool, paid queries, free reads
  40_blocks.sql        sealing, difficulty, template/sign/submit, coinbase, import, pruning, genesis
  90_permissions.sql   grants, revoked volatile functions and catalogs, DDL guards
ext/sqlchain_exec/     pgrx extension: sandboxed, deterministic execution of account SQL
sqlchaind/             Python: keys, tx encoding, API daemon, network daemon, miner, client, CLI,
                       message encryption (messaging.py)
apps/messaging/        inbox.sql: the messaging kit an account installs in its schema
android/               the Android app (Kotlin, Compose) and its JVM-tested core library
tests/                 pytest suites (above); vectors/: test vectors for other implementations
genesis/               chain definitions (local.json: the development chain)
sqlchain.py            node manager: build, local, init, start, stop, status, psql, wipe, genesis, test
crypto.py, miner.py    the original key helper and standalone miner (sqlchaind replaces both)
postgres/              submodule: PostgreSQL REL_18_0
pg_ecdsa_verify/       submodule: secp256k1 ECDSA verification extension (fork with 33-byte keys)
docs/                  ARCHITECTURE.md, NETWORK.md, MESSAGING.md, ANDROID.md
```

## Limitations

The most important ones (the full list is in [TASKS.md](TASKS.md#known-limitations)):

- **One producer.** It orders and executes all writes. Followers verify it but cannot replace it,
  and nothing stops it from censoring transactions.
- **No hardening for the internet yet.** There is no TLS, no rate limiting, and peer URLs are announced
  without authentication. Local PostgreSQL connections use `trust` authentication.
- Sealing recomputes every account's size and content hash: O(state) per block.
- Account SQL must give the same result on every node. Some results depend on row order, such as
  `LIMIT` without `ORDER BY`. Followers detect the mismatch and stop; they do not prevent it.
- Every node needs the same PostgreSQL build, `initdb --no-locale -E UTF8`, and the database name `sqlchain`.

## Documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): accounts, transactions, the sandbox, log, blocks,
  mining, rent, determinism, privileges
- [docs/NETWORK.md](docs/NETWORK.md): producer and followers, sync, pool forwarding, discovery,
  pruning, and the plan after v1
- [docs/MESSAGING.md](docs/MESSAGING.md): the inbox kit and the encrypted message format
- [docs/ANDROID.md](docs/ANDROID.md): the Android messenger: structure, build, keys, sync, costs
- [TASKS.md](TASKS.md): decisions, tasks, known limitations

## License

The `postgres` submodule is under the PostgreSQL License, and `pg_ecdsa_verify` under its own license
(MIT). SQLChain's own code is provided as-is for experimental and educational use. It is not intended
to hold real value.
