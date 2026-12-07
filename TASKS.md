# SQLChain tasks

Design background: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), [docs/NETWORK.md](docs/NETWORK.md),
[docs/ANDROID.md](docs/ANDROID.md). Status legend: `[x]` done and covered by tests, `[~]` in progress
or partial, `[ ]` open.

## Decisions

| ID | Decision | Status |
|---|---|---|
| D1 | Block time: 10 s target (`block_rate`), adjusted by difficulty; tests use a low fixed difficulty. | decided |
| D2 | Separate processes: **server** (PostgreSQL + chain SQL), **API daemon** (HTTP/JSON for clients), **miner**, **network daemon** (peer discovery, pool and block exchange). | decided |
| D3 | Reading has a cost. A server *may* allow free reads with plain SQL (anonymous, read-only). Otherwise a read is a signed `query` transaction whose fee goes to the server that ran it; the receipt is recorded in the chain. | decided |
| D4 | Sequencing: v1 has one **producer** that executes transactions; other servers are **followers** that verify and replay, and pass on transactions from their pool. Leader election comes later (NETWORK.md §3). | decided for v1 |
| D5 | Economics: integer credits, block reward 10^12, rent per logical KiB per block, minimum fee per kind. | decided for v1 |
| D6 | Key derivation path (currently Ethereum's `m/44'/60'/0'/0/i`). | open |
| D7 | Sandbox: pgrx extension `sqlchain_exec` running user SQL as a security-restricted operation. | decided |
| D8 | Old blocks: headers are kept; transaction bodies may be pruned per server (`prune_before`). | decided |
| D9 | Rollout: local multi-node first, then a public testnet. | decided |

## Layout

```text
db/                  server: chain schema, functions, genesis (PostgreSQL)
ext/sqlchain_exec/   server: pgrx extension, sandboxed execution of user SQL
sqlchaind/           Python: crypto + tx encoding, API daemon, network daemon, miner, client, CLI
tests/               pytest: throwaway clusters, step-by-step server, security, blocks, two-node network
android/             Android app (Kotlin, Compose)
sqlchain.py          local tool: build, create nodes, run daemons
```

## M0: Repository hygiene

- [ ] T01 Remove the screenshot files `argparse`, `hashlib`, `os`; `crypto.py` shebang (done by you).
- [ ] T02 `.gitmodules` → the `DarkZeros/pg_ecdsa_verify` fork.
- [ ] T03 `requirements.txt` matches what the code imports.
- [ ] T04 `miner.py` accepts `\x…`/`0x…` hashes again.
- [ ] T05 `sqlchain.py`: no pgcrypto, real running check, `clean_build` fix, script-relative paths, several nodes, readline.
- [ ] T06 Delete the old SQL (`close_block`, `mine_block`, `calculate_block_hash`, `block_transactions_*`).

## M1: Server core (SQL + extension)

- [ ] T10 Invalid signatures are rejected.
- [ ] T11 `sqlchain_exec` extension: run SQL as `role_<id>` in a security-restricted operation, roll back
  setting changes, return typed JSON, per-transaction timeout.
- [ ] T12 `anonymous` can submit transactions (`SECURITY DEFINER` entry points calling the extension).
- [ ] T13 No session state leaks between transactions; no `TEMP`, advisory locks or large objects for users.
- [ ] T14 Schema `sqlchain`; `EXECUTE` revoked from `PUBLIC`; public read access to chain tables.
- [ ] T15 Canonical binary transaction message with `chain_id`; identical in SQL and Python.
- [ ] T16 Global sequence under an advisory lock: log order = execution order.
- [ ] T17 Every transaction records `status` and `error`; callers get JSON back.
- [ ] T19 Native `transfer` kind; accounts are created on first receipt.
- [ ] T20 Minimum fee per kind; strict nonce (`nonce = last + 1`); not enough credits → rejected.
- [ ] T21 A single `tx_log` table instead of one table per block.
- [ ] T22 Determinism: volatile functions revoked; `block_height()` and `block_time()` provided.
- [ ] T23 Timeout per transaction, recorded as an error outcome.
- [ ] T25 Paid `query` kind: read-only execution, fee to the serving node (`fee_to`), receipt in the log.
- [ ] T26 Optional free reads: `free_read(sql)` as `anonymous`, read-only.

## M2: Blocks and mining

- [ ] T30 Block header: `prev_hash`, `height`, `tx_root`, `ledger_hash`, `timestamp`, `difficulty`, PoW.
- [ ] T31 `get_block_template()`: seal the open block (rent, roots, header).
- [ ] T32 `submit_block()`: verify PoW in SQL, coinbase entries (reward to the miner, share to the node).
- [ ] T33 Deterministic `ledger_hash`.
- [ ] T34 Lazy storage rent on logical size; expiry index; expired accounts deleted at seal.
- [ ] T35 Difficulty adjustment toward `block_rate`.
- [ ] T36 Deterministic genesis (allocations + consensus config), `chain_id`.
- [ ] T37 Miner process: template → mine (multi-process) → submit, in a loop against the API.
- [ ] T38 Pruning of old transaction bodies (D8).

## M3: API daemon

- [ ] T40 FastAPI service: `/status`, `/account`, `/tx`, `/read`, `/blocks`, `/log`, `/mempool`, `/mining/*`.
- [ ] T42 Signed paid queries end to end.
- [ ] T43 CLI wallet: keygen, address, balance, exec, query, transfer, read.

## M4: Network daemon

- [ ] T50 Follower import: replay log entries, seal blocks locally, verify roots, PoW and outcomes; halt on mismatch.
- [ ] T51 Pool (mempool) on followers; transactions pass between peers and reach the producer.
- [ ] T52 Peer discovery: seed list, `/peers` exchange, self-announce.
- [ ] T53 Query receipts from followers reach the producer and pay the follower.
- [ ] T54 Leader election design (after v1).
- [ ] T55 Rollback and reorg strategy (after v1).
- [ ] T56 Fast sync from a snapshot (after pruning is in use).

## M5: Tests

- [ ] T60 Fixtures: throwaway clusters on free ports, schema applied, keys.
- [ ] T61 Server step by step: setup, genesis, accounts, exec, query, transfer, fees, nonces.
- [ ] T62 Security: every known sandbox escape, privilege checks, determinism guards.
- [ ] T63 Blocks: template, mining, submit, rewards, linkage, difficulty, rent expiry, pruning.
- [ ] T64 Two nodes: pool exchange, follower sync of finalized blocks, matching ledger hashes, query receipts.

## M6: Android app

- [ ] T70 Messaging SQL kit (inbox, contacts) tested on the server.
- [ ] T71 Encryption spec (ECIES secp256k1 + AES-GCM), Python reference and test vectors.
- [ ] T72 App: keys, node setting, activation, send and receive, contacts.

## M7: Public testnet

- [ ] T80 Testnet genesis and config; operator guide (TLS, firewall, systemd units).
- [ ] T81 Faucet.
