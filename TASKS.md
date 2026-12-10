# SQLChain tasks

Design background: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), [docs/NETWORK.md](docs/NETWORK.md),
[docs/MESSAGING.md](docs/MESSAGING.md), [docs/ANDROID.md](docs/ANDROID.md). Status legend: `[x]` done and covered by tests, `[~]` in progress
or partial, `[ ]` open.

## Decisions

| ID | Decision | Status |
|---|---|---|
| D1 | Block time: 10 s target (`block_rate`), adjusted by difficulty; tests use a low fixed difficulty. | decided |
| D2 | Separate processes: **server** (PostgreSQL + chain SQL), **API daemon** (HTTP/JSON for clients), **miner**, **network daemon** (peer discovery, pool and block exchange). | decided |
| D3 | Reading has a cost. A server *may* allow free reads with plain SQL (anonymous, read-only). Otherwise a read is a signed `query` transaction whose fee goes to the server that ran it; the receipt is recorded in the chain. | decided |
| D4 | Consensus: **open proof of work between equal nodes**. Any node builds blocks from its pool and signs them (the header commits to the state hash); any key mines; every node replays every block and follows the chain with the most work. Blocks are undone by going back to a checkpoint copy of the database, `confirmations` blocks behind the tip, and replaying. Transactions take effect when a block includes them; a node answers with a dry run. (Replaces v1's single producer and followers.) | decided |
| D5 | Economics: integer credits, block reward 10^12 to the miner, rent per logical KiB per block, minimum fee per kind. `exec` and `transfer` fees are burned except `server_fee_share_bp` (50 % locally) for the node that built the block; query fees go to the serving node. | decided for v1 |
| D6 | Key derivation path (currently Ethereum's `m/44'/60'/0'/0/i`). | open |
| D7 | Sandbox: pgrx extension `sqlchain_exec` running user SQL as a security-restricted operation. | decided |
| D8 | Old blocks: headers are kept; transaction bodies may be pruned per server (`keep_blocks`), except the blocks after the checkpoint. | decided |
| D9 | Rollout: local multi-node first, then a public testnet. | decided |
| D10 | Inside the sandbox, another account's functions (and the triggers, defaults, views and policies that call them) run only as their owner: `SECURITY DEFINER`, or called by the owner. Shared data is written through the owner's `SECURITY DEFINER` functions. | decided |
| D11 | Messages: an inbox per account written through `send()`; bodies encrypted with ECIES secp256k1 + AES-256-GCM (docs/MESSAGING.md). | decided for v1 |

## Layout

```text
db/                  server: chain schema, functions, genesis (PostgreSQL)
ext/sqlchain_exec/   server: pgrx extension, sandboxed execution of user SQL
sqlchaind/           Python: crypto + tx encoding, API daemon, network daemon, miner, client, CLI
apps/messaging/      the messaging kit (SQL an account installs in its schema)
tests/               pytest: throwaway clusters, step-by-step server, security, blocks, consensus,
                     daemons and a three-node network, messaging; vectors/ for other implementations
android/             Android app (Kotlin, Compose)
docker/              a node and a miner in a container (e.g. on a NAS), and its end-to-end test
sqlchain.py          local tool: build, create nodes, run daemons
```

## M0: Repository hygiene

- [x] T01 Remove the screenshot files `argparse`, `hashlib`, `os`; `crypto.py` shebang.
- [x] T02 `.gitmodules` → the `DarkZeros/pg_ecdsa_verify` fork.
- [x] T03 `requirements.txt` matches what the code imports.
- [x] T04 `miner.py` accepts `\x…`/`0x…` hashes again.
- [x] T05 `sqlchain.py`: no pgcrypto, real running check, `clean_build` fix, script-relative paths, several nodes, readline.
- [x] T06 Delete the old SQL (`close_block`, `mine_block`, `calculate_block_hash`, `block_transactions_*`).

## M1: Server core (SQL + extension)

- [x] T10 Invalid signatures are rejected.
- [x] T11 `sqlchain_exec` extension: run SQL as `role_<id>` in a security-restricted operation, roll back
  setting changes, return typed JSON, per-transaction timeout.
- [x] T12 `anonymous` can submit transactions (`SECURITY DEFINER` entry points calling the extension).
- [x] T13 No session state leaks between transactions; no `TEMP`, advisory locks or large objects for users.
- [x] T14 Schema `sqlchain`; `EXECUTE` revoked from `PUBLIC`; public read access to chain tables.
- [x] T15 Canonical binary transaction message with `chain_id`; identical in SQL and Python.
- [x] T16 Global sequence under an advisory lock: log order = execution order.
- [x] T17 Every transaction records `status` and `error`; callers get JSON back.
- [x] T19 Native `transfer` kind; accounts are created on first receipt.
- [x] T20 Minimum fee per kind; strict nonce (`nonce = last + 1`); not enough credits → rejected.
- [x] T21 A single `tx_log` table instead of one table per block.
- [x] T22 Determinism: volatile functions revoked; `block_height()` and `block_time()` provided.
- [x] T23 Timeout per transaction, recorded as an error outcome.
- [ ] T24 Sealing in O(changed accounts): track dirty accounts (row and event triggers) instead of
  recomputing every account's size and hash per block.
- [x] T25 Paid `query` kind: read-only execution, fee to the serving node (`fee_to`), receipt in the log.
- [x] T26 Optional free reads: `free_read(sql)` as `anonymous`, read-only.
- [x] T27 Another account's code runs only as its owner (D10): `fmgr_hook` check in `sqlchain_exec`.

## M2: Blocks and mining

- [x] T30 Block header: `prev_hash`, `height`, `tx_root`, `ledger_hash`, `timestamp`, `difficulty`, PoW.
- [x] T31 `build_block()`: a template from the pool (transactions, coinbase, rent, roots, state hash),
  rolled back and signed by the node.
- [x] T32 Mined blocks are imported like any other; coinbase (reward to the miner, fee share to the
  node that built the block).
- [x] T33 Deterministic `ledger_hash`.
- [x] T34 Lazy storage rent on logical size; expiry index; expired accounts deleted at seal.
- [x] T35 Difficulty adjustment toward `block_rate`.
- [x] T36 Deterministic genesis (allocations + consensus config), `chain_id`.
- [x] T37 Miner process: template → mine (multi-process) → submit, in a loop against the API.
- [x] T38 Pruning of old transaction bodies (D8).

## M3: API daemon

- [x] T40 FastAPI service: `/status`, `/account`, `/tx`, `/read`, `/blocks`, `/log`, `/mempool`, `/mining/*`.
- [x] T42 Signed paid queries end to end.
- [x] T43 CLI wallet: keygen, address, balance, exec, query, transfer, read.
- [x] T44 Live updates: `GET /events` (Server-Sent Events) tells a client of each new tip and of
  each transaction new in the pool that matches its filters (`sqlchaind/events.py`). The app keeps
  it open while on screen: a message shows about half a second after it was sent, and the app
  asks its node once a minute instead of every 10 s. Log entries for an account are read as before.
- [ ] T45 Hardening for the internet: TLS (reverse proxy), rate limits and body size limits per
  client, authenticated or verified `POST /peers`, a password or socket auth for local PostgreSQL.
- [ ] T46 Peers that push bad blocks are marked bad too (a pushed block names only an IP today); a
  bounded set of refused blocks; low-s signatures required in the Python header check.

## M4: Network daemon

- [x] T50 Import: replay entries, seal locally, verify hashes, PoW, the server's signature and every
  outcome; refuse the block on any difference.
- [x] T51 Pool on every node, gossiped to all peers; blocks built from it.
- [x] T52 Peer discovery: seed list, `/peers` exchange, self-announce. Then Kademlia: signed hellos
  (`/p2p/hello`), node ids and XOR buckets that keep their longest-lived peers, lookups
  (`/p2p/nodes`), the node's own address learnt from its peers (docs/NETWORK.md §6).
- [x] T53 Query receipts pay the serving node in every node's ledger.
- [x] T54 Open PoW between equal nodes (D4): signed templates on any node, block store, fork choice
  by chain work.
- [x] T55 Undoing blocks: final checkpoint database, clone, replay and swap; undone transactions
  back in the pool; interrupted swaps repaired.
- [ ] T56 Fast sync from a snapshot (after pruning is in use).
- [x] T57 Push of new tips, pull from peers with more work, `sync_error` and bad peers.
- [x] T58 Block timestamps against the clock: blocks more than `max_future_ms` ahead are refused
  for now (SQ014), so that difficulty cannot be lowered by dating blocks in the future. Difficulty
  is the expected number of hashes, retargeted Bitcoin-style every `retarget_blocks` blocks.
- [ ] T59 Cheaper reorganisations: copy-on-write snapshots or an undo log, and `node.block_store`
  outside the copied database.

## M5: Tests

- [x] T60 Fixtures: throwaway clusters on free ports, schema applied, keys.
- [x] T61 Server step by step: setup, genesis, accounts, exec, query, transfer, fees, nonces.
- [x] T62 Security: every known sandbox escape, privilege checks, determinism guards.
- [x] T63 Blocks: template, mining, submit, rewards, linkage, difficulty, rent expiry, pruning.
- [x] T64 Consensus (test_04): header checks, orphans, fork choice, reorganisation, checkpoints,
  invalid branches, nodes without admin access, interrupted swaps.
- [x] T65 Daemons over HTTP (test_05): pending transactions, mining, templates, and a three-node
  network (spread, partition healed by reorganisation, messaging, bad peers); the messaging kit
  and message format (test_06, test_07).

## M6: Android app

- [x] T70 Messaging SQL kit (inbox, contacts) tested on the server.
- [x] T71 Encryption spec (ECIES secp256k1 + AES-GCM), Python reference and test vectors.
- [x] T72 App: keys, node setting, activation, send and receive, contacts (`android/`, docs/ANDROID.md).
- [ ] T73 App: push without a lasting connection (a relay, UnifiedPush), Keystore user authentication,
  QR scanning, several devices per account (docs/ANDROID.md §8). A message whose block the app
  was waiting for when it was closed stays "sending…": resume waiting after a restart.
- [x] T74 Messages before their block: `GET /mempool?full` serves the signed pooled transactions
  and whether a block would take them; the app shows messages read there, checked like their block
  will (MESSAGING.md §3), within one check instead of after the block. Bubbles show the time, not
  the block number.
- [x] T75 App: notifications of new messages, also while the app is closed: a foreground service
  keeps `GET /events` open (pinged once a minute, `?ping=60`) and the sync running, one
  notification per conversation, tapped to open it (docs/ANDROID.md §6). Asked for once on Android
  13 and later; Account → Inbox → *Notifications* turns it off.

## M7: Public testnet

- [ ] T80 Testnet genesis and config (block time, `confirmations` and difficulty for the internet);
  operator guide (TLS, firewall, systemd units). Done: the main (port 2009) and test (2010) networks,
  their genesis files and seed (`sqlchaind/networks.py`), `sqlchain.py init --network`. Still to do:
  a longer block time for the internet (they use 10 s), the operator guide.
- [x] T81 Faucet: a node option (`--faucet`, amount and budget per minute), `POST /faucet`,
  `wallet faucet`, and the app's *Create account using faucet*.
- [x] T82 Lighter, faster mining: a compiled 8-lane SHA-256 search (about 30× the Python one), and
  `--rate`, `--cpu` and `--benchmark`.
- [x] T83 App: main, test and custom networks with node discovery and failover, one store per
  network; a messenger-style redesign (chats, contacts, network and account tabs, bubbles, dark
  theme).
- [x] T84 End-to-end tests of the app on a device against a throwaway network (`android/e2e.sh`,
  `tests/live_network.py`, ANDROID.md §2). Keys off the curve are addresses everywhere but in
  faucets (ARCHITECTURE.md §3).
- [x] T85 A node and its miner in one container, e.g. on a Synology NAS (`docker/compose.yaml`,
  `docker/node.sh`): each start pulls the latest code of a branch and builds what changed; a
  test-network node with a faucet, a miner at a share of one core (or a fixed hash rate), at most half of one core.
  Tested end to end on this machine (`docker/e2e.sh`).

## Known limitations

What v1 does not do, or does not protect against. Details are in the linked sections.

**Consensus and trust**
- **The builder chooses order and inclusion.** Every outcome is checked by replay, but the node that
  builds a block can leave transactions out (ARCHITECTURE.md §10).
- **Writes are not immediate.** They take effect in a block, which can be undone until it is
  `confirmations` deep. The dry run is a forecast; a transaction can still be dropped (NETWORK.md §3).
- **Paid queries are not checked**: the receipt proves payment, not the answer.
- **Forks at a 10 s block time** are frequent with low difficulty, and each reorganisation copies
  the database (NETWORK.md §9, T59). Nodes need roughly synchronised clocks (`max_future_ms`).
- **Slow transactions** cost every node up to 10× `tx_timeout_ms` per replay, at a flat fee.

**Determinism**
- **Row-order dependence** (e.g. `LIMIT` without `ORDER BY`) is detected: nodes that disagree with
  the builder refuse the block. It is not prevented (ARCHITECTURE.md §9).
- Every node needs the same PostgreSQL build, `initdb --no-locale -E UTF8`, and database `sqlchain`.

**Performance**
- Sealing is O(state) per block (T24), and every block is replayed twice per node (live database
  and checkpoint). Replaying from genesis is the only way to join (T56).

**Network and operations**
- No TLS, authentication or rate limits. `POST /peers` makes a node contact any announced URL.
  Local PostgreSQL uses `trust` authentication (T45, NETWORK.md §9).
- A peer that pushes bad blocks is not marked bad; only pulls are (T46).
- `GET /events` streams only while a client is connected: a closed app is told of messages
  through its own connection, kept by a foreground service; no push wakes a phone (T73).

**Accounts and apps**
- Shared tables must be written through the owner's `SECURITY DEFINER` functions, with a fixed
  `search_path`. The sandbox refuses invoker code of other accounts (D10), but not an unpinned
  `search_path` (ARCHITECTURE.md §10).
- Node operators can read every table, and the log is public. Messages hide only their content,
  not who wrote to whom, when, or how much (MESSAGING.md §1).
- Messages have no forward secrecy (MESSAGING.md §2).
- Key derivation still uses Ethereum's path (D6).
