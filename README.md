# SQLChain

A blockchain that lives inside PostgreSQL. The database is the node: every account is a Postgres
role with its own schema, and users change the shared state by sending **signed SQL transactions**.
Nodes are equal. Any node builds blocks from the transactions it has heard of: it runs each one as
the sender's role, in a sandbox, and charges credits for it. It then signs the block, whose header
commits to the hash of the resulting database state. **Miners** find the proof of work (target
10 s per block). Every node replays every block, checks that it reaches the same state, and follows
the chain with the most work.

> **Status: experimental.** A local network works end to end: equal nodes that build and check
> blocks, open proof of work with fork choice and reorganisations, miners, an HTTP API, a wallet
> CLI, an encrypted messaging kit and an Android messenger. There are 190 tests, plus 8 on the JVM.
> It has not been reviewed for security or run on a public network yet, and the chain is not meant
> to hold real value. Open work is in [TASKS.md](TASKS.md).

## How it works

| Concept | In PostgreSQL |
|---|---|
| Account | A row in `sqlchain.ledger` (`id`, `pub`, `credits`, `nonce`, rent fields), plus role `role_<id>` and schema `schema_<id>`. An account is created the first time someone sends credits to its 33-byte secp256k1 public key. |
| `exec` transaction | SQL that changes state. Runs as `role_<id>` with `search_path = schema_<id>`, in the [`sqlchain_exec`](ext/sqlchain_exec) sandbox, when a block includes it. Strict nonce (last + 1). The fee is burned, except a share (half on the local chain) for the node that built the block. A failed statement still pays. |
| `query` transaction | Read-only SQL, answered at once by the node it is sent to. Paid to that node (`fee_to`). The receipt goes into a block, but the rows only go back to the caller. |
| `transfer` transaction | Moves credits to a public key, creating that account if needed. |
| Free read | Optional per node: read-only SQL as the role `anonymous`, without a signature or fee. |
| Sharing data | Plain Postgres grants, run as `exec`: `GRANT SELECT ON notes TO role_2`. `SECURITY DEFINER` functions act as contracts, and `sqlchain.caller()` tells them whose code calls them. |
| Log | `sqlchain.tx_log`: every entry in execution order. Each block's `tx_root` is a running hash over its entries. |
| Block | `sqlchain.blocks`: `prev_hash`, `tx_root`, `ledger_hash` (the state hash), timestamp, difficulty, the keys of the node that built it and of the miner. The node signs it, and the miner finds the proof of work. |
| Storage rent | Every block, accounts pay per KiB of their schema's *logical* size. Accounts that can no longer pay are deleted with everything they own. |

The block cycle:

1. A client sends a transaction to any node. The node checks it and pools it, and answers with a
   **dry run**: what the transaction will probably do, rolled back. Nodes gossip their pools.
2. A miner asks a node for a template. The node **builds** the next block from its pool: it runs
   the transactions and adds the coinbase. It **seals** the block (rent, `ledger_hash`, header),
   rolls everything back, and **signs** the header with its key.
3. The miner looks for a `nonce` with `sha256(block_hash ‖ nonce)` below the target
   (`2^256 / difficulty`: `difficulty` hashes on average), and submits it to that node.
4. The node imports the mined block like any other and pushes it to its peers. Every node replays
   the block, seals it itself, and requires identical outcomes, hashes, signature and proof of work.
   The coinbase pays:
   - the block reward to the miner;
   - a share of the block's `exec` and `transfer` fees to the node that built it
     (`server_fee_share_bp`: half on the local chain).

   The rest of the fees is burned.
5. Every node follows the valid chain with the most work. To switch to a branch that forks below
   its tip, it copies its checkpoint database, which stays 3 blocks behind the tip. It replays the
   branch on the copy and swaps the copy in. Transactions of the undone blocks go back to the pool.
6. The client polls `GET /tx/{hash}` until a block includes its transaction. The wallet and the app
   do this for you.

Details: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) (one node) and [docs/NETWORK.md](docs/NETWORK.md)
(several nodes).

## Processes

```text
 wallet / app ──HTTP──▶ API daemon ──SQL──▶ PostgreSQL (+ sqlchain_exec)
 miner ───────HTTP──▶   (sqlchaind api)       chain rules, ledger, log, blocks: all in SQL
                              ▲
 other nodes ◀──HTTP──▶ network daemon (sqlchaind net): fork choice, checkpoint, pull and push
                        blocks, gossip the pool, find peers
```

`python -m sqlchaind node` runs the API and the network daemon in one process, and
`./sqlchain.py start` uses it. The miner is separate (`python -m sqlchaind miner`) and needs nothing
but a node's URL.

## Quick start (local network)

### Prerequisites (Debian/Ubuntu)

```bash
sudo apt install build-essential bison flex pkg-config libssl-dev zlib1g-dev libreadline-dev \
                 python3-dev python3-venv libclang-dev
curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh     # Rust
```

### Build

```bash
git clone --recursive git@github.com:DarkZeros/sqlchain.git && cd sqlchain
python3 -m venv venv && . venv/bin/activate && pip install -r requirements.txt
./sqlchain.py build        # PostgreSQL 18 into postgres_build/, then the extension (takes a while)
```

The extension is built with a plain `cargo build`; its SQL is in `ext/sqlchain_exec/sqlchain_exec.sql`.
To change its Rust code, also install cargo-pgrx (`cargo install --locked cargo-pgrx --version
0.16.1`): `./sqlchain.py build` then writes that file again, to commit with the code.

In an older clone, the folder `pg_ecdsa_verify/` can be deleted: `sqlchain_exec` verifies the
signatures now.

### Run

```bash
./sqlchain.py local                       # 3 equal nodes and 1 miner, all started
./sqlchain.py local --nodes 4 --miners 2  # other sizes
./sqlchain.py status                      # height, tip, checkpoint, pool and peers of each node
```

| Node | PostgreSQL | API | Data | Key, logs, pid files |
|---|---|---|---|---|
| N | 127.0.0.1:5400+N | http://127.0.0.1:8400+N | `postgres_data/` (N = 0), `postgres_data_N/` | `run/nodeN/` |

Node 0 is the other nodes' seed; otherwise they are the same. Each node has a random key
(`run/nodeN/node.key`) that signs the blocks it builds and receives its fees. The local chain is
[`genesis/local.json`](genesis/local.json). Its funded keys come from the public development
mnemonic: keys 1–4 hold 10^12 credits each. Miner k mines on node k mod N, to key 6 + k
(`run/minerK.log`).

`./sqlchain.py stop --all` stops everything, and `start --all` brings it back with the miners.
`./sqlchain.py wipe -n N` deletes a node and asks first. `./sqlchain.py psql -n N` opens psql as the superuser.

If `postgres_data/` holds a database from an older version (before v1, or v1's producer design),
`local` refuses to touch it. Keep it by moving it aside, or replace it with
`./sqlchain.py local --force` (which asks first).

### Use

```bash
W="python -m sqlchaind wallet --api http://127.0.0.1:8401 --key-index 1"   # through node 1

$W account                                         # balance, nonce, spendable credits
$W exec "CREATE TABLE notes(id serial PRIMARY KEY, body text, at timestamptz DEFAULT now())"
$W exec "INSERT INTO notes(body) VALUES ('hello') RETURNING id, at"   # waits for its block
$W --no-wait exec "INSERT INTO notes(body) VALUES ('later')"         # pending, with the dry run
$W query "SELECT * FROM notes"                     # paid to node 1, which serves it
$W transfer $(python -m sqlchaind wallet --key-index 9 address) 5000
$W log --mine                                      # this account's log entries
python -m sqlchaind wallet --api http://127.0.0.1:8401 read "SELECT id, credits FROM ledger"  # free read
```

`exec` and `transfer` wait until a block includes the transaction, and print its outcome with the
dry run's rows. `wallet tx HASH` shows where a transaction is. `wallet keygen` prints a new random
key. Use it with `--key-file FILE`, which holds the hex private key.
In Python, `sqlchaind.client.Client` does the same as the wallet (see [tests/test_05_daemons.py](tests/test_05_daemons.py)).

### Several machines

```bash
# The first node of a new chain
./sqlchain.py genesis --name mynet --alloc <pub>:1000000000000    # genesis/mynet.json
./sqlchain.py init --genesis genesis/mynet.json --public-url http://host-a:8400
SQLCHAIN_API_HOST=0.0.0.0 ./sqlchain.py start

# Every other node
./sqlchain.py init --join http://host-a:8400 --public-url http://host-b:8400
SQLCHAIN_API_HOST=0.0.0.0 ./sqlchain.py start

# Anyone can mine, on any node
python -m sqlchaind miner --api http://host-b:8400 --key-file my-miner.key
```

No key has authority over the chain: a node's key only signs the blocks it builds and collects
its fees. Every machine needs the same PostgreSQL build (`./sqlchain.py build` from the same
commit): `--join` stops if this node's genesis does not give the same `chain_id`.

`init` options:
- `--join URL`: fetch the genesis from that node and use it as the seed.
- `--seeds URL,…`: peers to start discovery from.
- `--public-url URL`: the URL other nodes reach this node at.
- `--key-file F` or `--key-index N`: the node key (random by default, kept in `run/nodeN/node.key`).
- `--keep-blocks N`: prune transaction bodies older than N blocks.
- `--no-free-reads`: turn free reads off.

The node daemon gets a superuser connection to its own cluster (`--admin-db`, which `sqlchain.py`
passes). It needs it for its checkpoint database and to switch branches; without it, a node can
only extend its chain ([docs/NETWORK.md §5](docs/NETWORK.md#5-checkpoints-and-reorganisations)).

The API listens on 127.0.0.1 unless `SQLCHAIN_API_HOST` says otherwise. It has no TLS or rate limits
yet (see the limitations below), so prefer a reverse proxy with TLS in front of it.

### Public networks: main and test

| Network | Port | Genesis | Seed |
|---|---|---|---|
| main | 2009 | [`genesis/main.json`](genesis/main.json) | `sqlchain.darkzeros.mooo.com` |
| test | 2010 | [`genesis/test.json`](genesis/test.json) | `sqlchain.darkzeros.mooo.com` |

The ports come from the project's hidden message: "will" and "win" are words 2009 and 2010 of the
BIP39 list (and 2009 is the year of Bitcoin's first block). Nodes and clients use only that one
port, over HTTP.

```bash
./sqlchain.py init --network test          # its genesis, port and seed; the API on 0.0.0.0:2010
./sqlchain.py start
python -m sqlchaind miner --api http://127.0.0.1:2010 --key-file my-miner.key --cpu 50
```

`--public-url http://me.example.org:2010` sets the address the node announces. Without it, a
node learns its address from the peers it greets. Nodes find each other from the seed, Kademlia
style: each knows the nodes nearest its own id and some in every distance range, and asks its peers
for more ([docs/NETWORK.md §6](docs/NETWORK.md#6-peer-discovery)). Open the port in the firewall.

### Faucet

A node can give credits to new accounts: the app's *Create account using faucet* and
`wallet faucet` ask it.

```bash
./sqlchain.py start --faucet                              # a new key in run/node0/faucet.key
./sqlchain.py start --faucet --faucet-amount 1000000000 --faucet-per-minute 10000000000
./sqlchain.py start --no-faucet                           # stop running it
python -m sqlchaind miner --api http://127.0.0.1:2010 --key-file run/node0/faucet.key   # fund it
python -m sqlchaind wallet --api http://host:2010 --key-file me.key faucet               # ask it
```

Each request sends `--faucet-amount` credits (10^9 by default). The faucet sends at most
`--faucet-per-minute` credits a minute over all requests (10 requests' worth by default), one request
per key per hour, 20 per client IP address per hour, and nothing to a key that can already spend
the amount. It refuses keys that are not points of the curve: the chain takes them as addresses,
but nobody can spend what is sent to them (docs/ARCHITECTURE.md §3). Its key needs credits: mine to it, as above, or transfer some. The options are kept in
`run/nodeN/node.json`; `python -m sqlchaind node` takes `--faucet-key-file`, `--faucet-amount` and
`--faucet-per-minute`.

### Mining

```bash
python -m sqlchaind miner --api URL --key-file my.key                  # one core, full speed
python -m sqlchaind miner --api URL --key-file my.key --cpu 25         # a quarter of one core
python -m sqlchaind miner --api URL --key-file my.key --rate 500k      # at most 500,000 hashes/s
python -m sqlchaind miner --api URL --key-file my.key --workers 4      # four cores
python -m sqlchaind miner --benchmark                                  # this machine's hash rate
```

The miner hashes with a small C search (`sqlchaind/powsearch.c`, 8 SHA-256 lanes in vector
registers), compiled on first use into `~/.cache/sqlchain` with the system's `cc`. On one core of a
recent x86-64 machine it does about 20 million hashes a second, some 30 times the Python search.
Without a C compiler, or with `--python` or `SQLCHAIN_NATIVE_MINER=0`, it hashes in Python.
`--rate` and `--cpu` pause between chunks of work, so a miner can run in the background of a
small machine.

### Docker (e.g. on a Synology NAS)

[`docker/compose.yaml`](docker/compose.yaml) runs a node of the test network and a miner in one
container, from a plain Debian image. On a Synology NAS: Container Manager → Project → Create, path
`/docker/sqlchain`, and paste the file. At each start, [`docker/node.sh`](docker/node.sh) pulls the
latest code of a branch, builds what changed, creates the node the first time, and runs it with a
miner that uses a tenth of one core. The container restarts itself, and stops when the node daemon
stops, so that Docker starts it again.

| Setting (`environment`) | Default | |
|---|---|---|
| `REPO_URL`, `REPO_BRANCH` | this repository, `v1-chain` | the code to run |
| `NETWORK` | `test` | `test` or `main`; publish its port (2010 or 2009) |
| `MINER_RATE` | `10%` | a share of what one core does at full speed, on any CPU (`miner --cpu`); or hashes per second, e.g. `2M` (`--rate`); `0`: no miner |
| `FAUCET` | `1` | the node runs a faucet, and the miner mines to its key |
| `PUBLIC_URL` | (none) | the URL peers reach the node at |
| `BUILD_JOBS` | `1` | parallel build jobs |

The container may use half of one core (`cpuset: "0"`, `cpus: 0.5`). Many Synology kernels
cannot cap CPU time: if the project does not start ("NanoCPUs can not be set"), delete the `cpus`
line. The first start installs Rust and builds PostgreSQL and the extension within that limit,
which takes hours on a NAS; later starts build only what changed. Everything is kept in
the volume, `/volume1/docker/sqlchain`, and belongs to the container's user `sqlchain` (uid 1000),
since PostgreSQL does not run as root:

| Path | What |
|---|---|
| `sqlchain/` | the code and its build; `postgres_data/`: the node's database; `run/node0/`: its keys (`node.key`, `faucet.key`, `miner.key`) and logs |
| `toolchain/`, `home/` | Rust; the miner's compiled search |

To start over with a new node, stop the project and delete `sqlchain/postgres_data` and
`sqlchain/run` (with the node's keys).

PostgreSQL refuses a data folder that others can open. In a Synology shared folder a new folder
takes the share's ACL whatever mode it is made with, so `sqlchain.py` makes PostgreSQL's folders
itself and sets their mode with chmod, which puts plain permissions in place of the ACL. The
container checks at each start that chmod works in `sqlchain/`, and stops with an error if it does not.

## API

| Endpoint | What |
|---|---|
| `GET /status` | chain id, node key, height, tip, chain work, final checkpoint, accounts, pool, peers, config, sync error |
| `GET /genesis` | the genesis document (for joining) |
| `GET /headers?from&limit`, `GET /blocks/{h}`, `GET /blocks/hash/{pow_hash}` | headers, or a block with its entries (410 if pruned) |
| `GET /log?from_seq&limit&acc_id&kind&height` | log entries |
| `GET /account/{id or pub}` | ledger row, `spendable`, `pending` and `available` (less what pooled transactions will pay), `next_nonce` (counting the pool) |
| `POST /tx` | a signed transaction. A query (with `fee_to` = this node) is answered at once. An exec or transfer is pooled and dry-run: 202 `pending`. |
| `GET /tx/{hash}` | where a transaction is: in a block (confirmations, `final`), in the pool, or unknown (never seen, or dropped) |
| `POST /read` | free read-only SQL, if the node allows it |
| `GET /mempool?limit&kind&acc_id&contains&full` | the node's pool; with `full`, each transaction as signed, the sender's key, and `ready` (a block built now would take it) |
| `GET /events?kind&acc_id&contains&tables&ping` | what changes, as it happens (Server-Sent Events): `hello` {height, pow_hash, ping}, then `pool` {tx_hash, kind, acc_id, nonce} for each new pooled transaction that matches the filters (`contains` up to 64 times: any of them), `rows` {height, pow_hash, tables} when a block imported by the node wrote to tables in `tables` (up to 256 `schema_<id>.<table>`, comma-separated; with only `tables`, no `pool` events), and `block` {height, pow_hash} for each new tip; a comment line every `ping` seconds (5 to 300, default 15: a phone in the background asks for 60). 503 `busy` past 1000 streams |
| `GET /mining/template?miner_pub`, `POST /mining/submit` | for miners: a block built and signed by this node; its proof of work |
| `POST /p2p/block`, `POST /p2p/tx`, `POST /p2p/hello`, `GET /p2p/nodes?target`, `GET/POST /peers` | between nodes: blocks, the pool, discovery |
| `GET /faucet`, `POST /faucet {"pub"}` | the node's faucet, if it runs one: its budget; credits for a new key (202 `pending`) |

Errors come back as `{"error": {"code", "message"}}`, with codes `SQ001`–`SQ014`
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
| `test_03_blocks.py` | building, sealing, signing, rewards and the fee split, import checks, difficulty, rent and expiry, pruning |
| `test_04_consensus.py` | block store, orphans, fork choice, reorganisation through the checkpoint, invalid branches, interrupted swaps |
| `test_05_daemons.py` | over HTTP: pending transactions, API, miner, wallet; three nodes: discovery, gossip, a partition healed by reorganisation, messaging, bad peers |
| `test_06_messaging.py` | the messaging kit: inbox, contacts, limits, private tables, replay on another node |
| `test_07_message_crypto.py` | the encrypted message format, its test vectors, a message end to end |
| `test_08_client_vectors.py` | key derivation and signed-transaction vectors for other implementations |
| `test_09_mining.py` | the compiled proof-of-work search against Python, its fallbacks, rate and CPU limits, the benchmark |
| `test_10_discovery.py` | node ids and buckets, signed hellos, discovery across a line of nodes, own address, the table, lookups, networks |
| `test_11_faucet.py` | the faucet: funding, nonces, budget per minute, per key and per address limits, bad requests, options |

The Android app's core library is tested on the JVM against the same vectors, and optionally
against a running network (`cd android && ./gradlew :core:test`, [docs/ANDROID.md](docs/ANDROID.md#2-build-and-run)).
`android/e2e.sh` tests the app end to end on an emulator or phone: it starts a throwaway network
(`tests/live_network.py`) and drives the app's screens against it.
`docker/e2e.sh` tests the Docker container on this machine: a throwaway node that mines, stops
and starts cleanly without building again, comes back when its daemon dies, and keeps within its
CPU limit.

## Repository layout

```text
db/                    chain schema, applied in name order to an empty database
  00_init.sql          extensions, schemas sqlchain + node, roles anonymous + sqlchain_node
  10_tables.sql        chain_state, ledger, tx_log, blocks; node.settings, mempool, peers, block_store, templates
  20_core.sql          encodings and hashes, accounts, rent, ledger hash, log entries
  30_tx.sql            transactions: checks, execution, pool, paid queries, free reads
  40_blocks.sql        difficulty, coinbase, sealing, building, import, pruning, genesis
  90_permissions.sql   grants, revoked volatile functions and catalogs, DDL guards
ext/sqlchain_exec/     pgrx extension: sandboxed, deterministic execution of account SQL;
                       secp256k1 signatures (libsecp256k1)
sqlchaind/             Python: keys, tx encoding, API daemon, network daemon, fork choice
                       (consensus.py), checkpoint databases (checkpoint.py), miner, client, CLI,
                       message encryption (messaging.py)
apps/messaging/        inbox.sql: the messaging kit an account installs in its schema
android/               the Android app (Kotlin, Compose) and its JVM-tested core library
docker/                a node and a miner in a container: compose.yaml (e.g. for a Synology NAS),
                       node.sh (update, build, run), e2e.sh (its test on this machine)
tests/                 pytest suites (above); vectors/: test vectors for other implementations
genesis/               chain definitions (local.json: the development chain; main.json, test.json:
                       the public networks, sqlchaind/networks.py)
sqlchain.py            node manager: build, local, init, start, stop, status, psql, wipe, genesis, test
crypto.py, miner.py    the original key helper and standalone miner (sqlchaind replaces both;
                       miner.py still hashes the older header)
postgres/              submodule: PostgreSQL REL_18_7
docs/                  ARCHITECTURE.md, NETWORK.md, MESSAGING.md, ANDROID.md
```

## Limitations

The most important ones (the full list is in [TASKS.md](TASKS.md#known-limitations)):

- **Writes wait for a block**, and a block can still be undone by a reorganisation until it is 3
  blocks deep. Until then the answer is a dry run, and a transaction can still be dropped.
- **Forks are costly.** With 10 s blocks, nodes often build competing blocks. Each reorganisation
  copies the database and replays blocks.
- **No hardening for the internet yet.** There is no TLS and no rate limiting (except the faucet's).
  A peer proves its node key in a signed hello, but anyone can run many nodes, and node ids are not
  costly to make. Local PostgreSQL connections use `trust` authentication.
- Sealing hashes again only the accounts a block changed, and 1/1024 of the others in turn. A hand
  edit of a node's database is therefore found when a block changes that account or its turn comes,
  not at the next block. Each node replays every block twice (live database and checkpoint).
- Account SQL must give the same result on every node. Some results depend on row order, such as
  `LIMIT` without `ORDER BY`. Nodes detect the mismatch and refuse the block; they do not prevent it.
- Every node needs the same PostgreSQL build, `initdb --no-locale -E UTF8`, and the database name `sqlchain`.

## Documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): accounts, transactions, the sandbox, log, blocks,
  mining, rent, determinism, privileges
- [docs/NETWORK.md](docs/NETWORK.md): equal nodes, open proof of work, transactions, block
  exchange, fork choice, checkpoints and reorganisations, discovery, pruning, limitations
- [docs/MESSAGING.md](docs/MESSAGING.md): the inbox kit and the encrypted message format
- [docs/ANDROID.md](docs/ANDROID.md): the Android messenger: structure, build, keys, sync, costs
- [TASKS.md](TASKS.md): decisions, tasks, known limitations

## License

The `postgres` submodule is under the PostgreSQL License. SQLChain's own code is provided as-is for
experimental and educational use. It is not intended to hold real value.
