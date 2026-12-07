# Multi-node SQLChain: ideas and a staged plan

Nothing here is implemented yet. The single-node design it builds on is in
[ARCHITECTURE.md](ARCHITECTURE.md); the tasks are `T50`–`T56` in [../TASKS.md](../TASKS.md).

## 1. What makes this harder than a normal blockchain

1. **Execution is arbitrary SQL.** Undoing a block means undoing arbitrary `INSERT`, `UPDATE`, `DROP TABLE`
   or `GRANT` statements. Postgres cannot roll back a committed transaction.
2. **We want synchronous results.** Today a transaction runs the moment it is submitted and returns its result.
   Classic Nakamoto chains run transactions only once they are in a mined block, seconds or minutes later.
3. **Replay must be bit-exact.** See the determinism rules in ARCHITECTURE.md §8. Storage rent based
   on physical table size breaks this today.

The plan below keeps (2) by having **one sequencer at a time**, and it confines (1) to rare, bounded events.

## 2. Stage 1: follower nodes (replication with verification)

The simplest useful network: one **producer** node sequences and executes transactions; any number of
**followers** copy and verify its chain.

```text
            submit tx                     GET /blocks?from=h
 client ─────────────▶ follower ──forward──▶ producer ◀──────── follower
                        │  ▲                    │
                        │  └── blocks + tx_log ─┘
                        └─ replays tx_log, checks PoW, signatures, outcomes, ledger_hash
```

A follower:

1. pulls the block headers and `tx_log` entries since its last height;
2. checks proof of work, `prev_hash` links, every signature and nonce, and `tx_root`;
3. replays each entry with the same executor (as `role_<id>`, inside a savepoint) and checks that the
   outcome matches the recorded `status`;
4. compares its `ledger_hash` after each block, and **halts on any mismatch**;
5. serves reads and the client API, and forwards write transactions to the producer.

Even with one producer, this gives redundancy, read scaling, and independent checking that the
producer follows the rules. It needs only an HTTP endpoint and the determinism work, so it is the
right first networking milestone.

## 3. Stage 2: who is the producer?

| Option | How | Pros | Cons |
|---|---|---|---|
| **A. Fixed producer / federation** | Producer key(s) set in genesis; blocks signed by them. PoW only paces block creation. | Simplest; no forks. | Centralized; the producer can censor. |
| **B. PoW-elected leader** (like Bitcoin-NG) | Each mined block names its miner's node as sequencer until the next mined block. The leader executes transactions immediately and signs "micro-blocks" (batches of log entries). | Keeps synchronous execution; PoW decides who leads; forks happen only at mined-block boundaries. | A competing mined block can invalidate the micro-blocks of the losing leader, so rollback is needed (§4). Leader handover adds latency. |
| **C. Execute on inclusion** (Nakamoto style) | Transactions wait in a mempool and run only when a mined block includes them; results arrive asynchronously. | Textbook security model. | Loses "send SQL, get rows back"; reorgs still need rollback. |

**Recommendation:** stage 1 first, then **B** for an open network, or **A** for a private one
(e.g. just your own servers). Decision D4 in TASKS.md.

With a single producer, a **10 s block time** is harmless, because blocks only pace rewards and
checkpoints. With open PoW competition (B or C), 10 s blocks across the internet cause frequent forks;
30–60 s, or a mined block every few minutes with fast micro-blocks in between, is safer. Decision D1.

## 4. Rolling back in Postgres

Ways to undo the last *k* blocks when a fork loses:

1. **Finality depth.** Followers apply a block only once it is *k* blocks deep. This is simple, but
   followers then lag the producer by *k* blocks.
2. **Undo log.** An event trigger attaches a generic row trigger to every user table at creation time.
   The trigger records `(seq, table, op, old_row)` in an undo table. To revert, apply the undo records
   in reverse `seq` order. DDL (`CREATE`/`DROP`/`GRANT`) is the hard part: record it with event
   triggers and either reverse it or refuse to reorg across it (fall back to option 3).
3. **Snapshot and replay.** Take a periodic snapshot (`pg_dump` of user schemas, or a filesystem snapshot
   such as ZFS or btrfs of the data directory) every N blocks. To revert, restore the snapshot and
   replay the log up to the fork point. This is slow but always correct.

A sensible mix: (1) for followers, (3) as the always-correct fallback, (2) later as an optimization.

## 5. Sync protocol sketch

HTTP + JSON to start; switch to a binary encoding only when needed.

```text
GET  /status                          → {chain_id, height, head_hash, difficulty_bits, peers}
GET  /headers?from=h&limit=n          → [header…]               (cheap; verify PoW chain first)
GET  /blocks/{h}                      → {header, entries:[tx_log…]}
POST /tx                              → forward or execute; returns {seq, status, result}
GET  /peers                           → [url…]
WS   /subscribe                       → new heads, new log entries
```

- **Discovery:** a static `seeds` list in config at first, then peer exchange through `/peers`.
- **Fork choice:** the chain with the most cumulative work (`Σ 2^difficulty_bits`), not the longest one.
- **Headers first:** check the proof-of-work chain before downloading and replaying the log entries.

## 6. Fast sync (later)

Replaying from genesis grows linearly with history. Options:

- **Checkpoints with a state hash.** Define a hash over all user data, not just `ledger`. Keeping a
  per-account hash up to date on every write, and combining the account hashes in a Merkle tree, makes
  it cheap to recompute. A new node downloads a snapshot at height H from any peer, checks it against
  the state hash in block H, then replays from H.
- **Postgres logical replication** from a *trusted* peer is a quick way to clone state for your own
  servers. It is not a trustless sync method, because the subscriber cannot check anything.

## 7. Things to fix in genesis before any of this

- `chain_id` (signatures must commit to it; ARCHITECTURE.md §3.3)
- Postgres major version and extension versions
- initial `system_config`, initial accounts, difficulty rules, block-time target
- the canonical encodings of transactions, blocks and the ledger hash
