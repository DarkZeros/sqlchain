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
| D4 | Sequencing: v1 has one **producer** that executes transactions; other servers are **followers** that verify and replay, and pass on transactions from their pool. Leader election comes later (NETWORK.md §7.1). | decided for v1 |
| D5 | Economics: integer credits, block reward 10^12, rent per logical KiB per block, minimum fee per kind. | decided for v1 |
| D6 | Key derivation path (currently Ethereum's `m/44'/60'/0'/0/i`). | open |
| D7 | Sandbox: pgrx extension `sqlchain_exec` running user SQL as a security-restricted operation. | decided |
| D8 | Old blocks: headers are kept; transaction bodies may be pruned per server (`prune_before`). | decided |
| D9 | Rollout: local multi-node first, then a public testnet. | decided |
| D10 | Inside the sandbox, another account's functions (and the triggers, defaults, views and policies that call them) run only as their owner: `SECURITY DEFINER`, or called by the owner. Shared data is written through the owner's `SECURITY DEFINER` functions. | decided |
| D11 | Messages: an inbox per account written through `send()`; bodies encrypted with ECIES secp256k1 + AES-256-GCM (docs/MESSAGING.md). | decided for v1 |

## Layout

```text
db/                  server: chain schema, functions, genesis (PostgreSQL)
ext/sqlchain_exec/   server: pgrx extension, sandboxed execution of user SQL
sqlchaind/           Python: crypto + tx encoding, API daemon, network daemon, miner, client, CLI
apps/messaging/      the messaging kit (SQL an account installs in its schema)
tests/               pytest: throwaway clusters, step-by-step server, security, blocks, two-node network,
                     messaging; vectors/ for other implementations
android/             Android app (Kotlin, Compose)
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
- [x] T31 `get_block_template()`: seal the open block (rent, roots, header).
- [x] T32 `submit_block()`: verify PoW in SQL, coinbase entries (reward to the miner, share to the node).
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
- [ ] T44 `/subscribe` WebSocket: new heads, and log entries for an account (live updates in the app).
- [ ] T45 Hardening for the internet: TLS (reverse proxy), rate limits and body size limits per
  client, authenticated or verified `POST /peers`, a password or socket auth for local PostgreSQL.

## M4: Network daemon

- [x] T50 Follower import: replay log entries, seal blocks locally, verify roots, PoW and outcomes; halt on mismatch.
- [x] T51 Pool (mempool) on followers; transactions pass between peers and reach the producer.
- [x] T52 Peer discovery: seed list, `/peers` exchange, self-announce.
- [x] T53 Query receipts from followers reach the producer and pay the follower.
- [ ] T54 Leader election design (after v1).
- [ ] T55 Rollback and reorg strategy (after v1).
- [ ] T56 Fast sync from a snapshot (after pruning is in use).
- [ ] T57 Gossip between followers (pool and blocks), not only upstream to the producer.

## M5: Tests

- [x] T60 Fixtures: throwaway clusters on free ports, schema applied, keys.
- [x] T61 Server step by step: setup, genesis, accounts, exec, query, transfer, fees, nonces.
- [x] T62 Security: every known sandbox escape, privilege checks, determinism guards.
- [x] T63 Blocks: template, mining, submit, rewards, linkage, difficulty, rent expiry, pruning.
- [x] T64 Two nodes: pool exchange, follower sync of finalized blocks, matching ledger hashes, query receipts.
- [x] T65 Daemons over HTTP (test_05), the messaging kit and message format (test_06, test_07).

## M6: Android app

- [x] T70 Messaging SQL kit (inbox, contacts) tested on the server.
- [x] T71 Encryption spec (ECIES secp256k1 + AES-GCM), Python reference and test vectors.
- [x] T72 App: keys, node setting, activation, send and receive, contacts (`android/`, docs/ANDROID.md).
- [ ] T73 App: background delivery (WorkManager, then push via T44), Keystore user authentication,
  QR scanning, several devices per account (docs/ANDROID.md §7).

## M7: Public testnet

- [ ] T80 Testnet genesis and config; operator guide (TLS, firewall, systemd units).
- [ ] T81 Faucet.

## Known limitations

What v1 does not do, or does not protect against. Details are in the linked sections.

**Consensus and trust**
- **One producer.** It orders and executes every write and can censor transactions. Followers
  verify everything it signs but cannot replace it (NETWORK.md §7.1, T54).
- **Producer authority over outcomes.** Followers accept the producer's `error` outcomes and its
  transaction order (ARCHITECTURE.md §10).
- **No rollback.** Nothing needs one with a single producer. Any leader election needs one (NETWORK.md §7.2, T55).
- **Paid queries on followers** run on state up to a block behind. Their receipts are logged
  as `ok`, because the producer cannot check another node's result.

**Determinism**
- **Row-order dependence** (e.g. `LIMIT` without `ORDER BY`) is detected by followers, which stop.
  It is not prevented (ARCHITECTURE.md §9).
- Every node needs the same PostgreSQL build, `initdb --no-locale -E UTF8`, and database `sqlchain`.

**Performance**
- Sealing is O(state) per block (T24). Replaying from genesis is the only way to join (T56).

**Network and operations**
- No TLS, authentication or rate limits. `POST /peers` makes a node contact any announced URL.
  Local PostgreSQL uses `trust` authentication (T45, NETWORK.md §7.4).
- Followers forward only upstream; there is no gossip between followers (T57).
- No `/subscribe`: clients poll (T44).

**Accounts and apps**
- Shared tables must be written through the owner's `SECURITY DEFINER` functions, with a fixed
  `search_path`. The sandbox refuses invoker code of other accounts (D10), but not an unpinned
  `search_path` (ARCHITECTURE.md §10).
- Node operators can read every table, and the log is public. Messages hide only their content,
  not who wrote to whom, when, or how much (MESSAGING.md §1).
- Messages have no forward secrecy (MESSAGING.md §2).
- Key derivation still uses Ethereum's path (D6).
