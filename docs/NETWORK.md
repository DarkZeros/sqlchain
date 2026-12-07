# Multi-node SQLChain

How several nodes form one chain in v1 (one producer, any number of followers), and the plan after
v1. The single-node design is in [ARCHITECTURE.md](ARCHITECTURE.md). The tasks are `T50`–`T56` in
[../TASKS.md](../TASKS.md). The code is in `db/40_blocks.sql` (import), `sqlchaind/net.py` (network
daemon) and `sqlchaind/api.py` (endpoints).

## 1. Why this is harder than a normal blockchain

1. **Execution is arbitrary SQL.** Undoing a block means undoing arbitrary `INSERT`, `DROP TABLE` or
   `GRANT` statements, and Postgres cannot roll back a committed transaction.
2. **Results are synchronous.** A transaction runs the moment it is sent and returns its rows.
   Nakamoto-style chains run transactions only once a mined block includes them.
3. **Replay must be bit-exact.** See ARCHITECTURE.md §9.

v1 keeps (2) by having **one sequencer**, and avoids (1) entirely: blocks are final as soon as they
are mined, so nothing is ever rolled back.

## 2. Roles

```text
            POST /tx                  GET /blocks/{h}
 client ─────────────▶ follower ◀───────────────────── producer ◀── miner
                        │   POST /p2p/tx (pool)            ▲          (template, submit)
                        └──────────────────────────────────┘
```

- **Producer** (`role = producer`). It executes transactions, seals and signs blocks, and hands
  templates to miners. Its key is `producer_pub` in genesis.
- **Follower** (`role = follower`). It imports every mined block and checks it. It serves reads and paid
  queries, and passes writes on to the producer. Its key (`node_pub`) receives the fees of the queries it serves.
- **Miner**: any key. It needs only the producer's API (`/mining/template`, `/mining/submit`).

Every node runs PostgreSQL plus `sqlchaind node` (API and network daemon). The settings are in
`node.settings`: `role`, `node_pub`, `upstream_url`, `public_url`, `seeds`, `free_reads` and
`keep_blocks`. `sqlchain.py init` writes them, and a node shows them in `/status`.

## 3. Block sync

Every round (1 s), a follower's network daemon asks its sources for `GET /blocks/{open_height}` and
imports what it gets, until a source answers 404 (nothing newer).

**Sources**, in order:
1. `upstream_url`;
2. peers known to be on the same chain and failing fewer than 3 times. Producers come first, then
   the highest peers.

`sqlchain.import_block` checks everything and changes nothing unless all of it holds:

1. The block is the next height.
2. Replaying each entry (`replay_entry` → `apply_tx` in replay mode) gives the same outcomes.
   Signatures, nonces, fees and credits are checked as on the producer. An `exec` that failed
   on the producer is run and thrown away. An `exec` that succeeded there must succeed here.
3. The difficulty is the one `next_difficulty` gives for this height and timestamp.
4. Sealing locally gives the same `n_entries`, `tx_root`, `ledger_hash` and `block_hash`.
5. The producer's signature of `seal_message(block_hash, ledger_hash)` is valid.
6. The proof of work is valid.

**When a block is refused:**
- The source is marked bad (`failures = 99`), so it is no longer used as a peer, and the next source
  is tried.
- If no source gives an importable block, the reason is kept in the `sync_error` setting and shown
  by `/status` (and by `sqlchain.py status`).
- The follower does not move past a block it cannot verify. If its own state was changed outside
  the chain, it stops at the first block whose `ledger_hash` differs.

A forger that copies the genesis can mine valid proof of work. It cannot sign as the producer, so
followers refuse its blocks (`test_forged_chain_is_rejected`, `test_bad_peer_is_skipped`).

## 4. Transactions through followers

`POST /tx` on a follower:

| Transaction | What the follower does |
|---|---|
| `query` with `fee_to` = this node | serves it on its own state (`sqlchain.serve_query`), returns the rows, keeps the receipt in its pool |
| anything else | forwards it to its upstream's `/tx` and returns the producer's answer (rows included) |
| anything else, upstream unreachable | checks it (`pool_add`) and pools it: 202 `pooled` |

`GET /account/{ref}` on a follower answers with the upstream's view. A follower is up to a block
behind, so its own `next_nonce` would be stale. It adds its own pooled transactions, and falls back
to its own state only when the upstream is down.

The network daemon forwards the pool to the first source's `POST /p2p/tx`, 200 entries per round:
- accepted, or already known (409): marked as forwarded. It is sent again after 60 s if it is still
  not in an imported block.
- refused with another 4xx (spent, stale): dropped.
- 5xx: kept, with the error noted.

On the producer, `/p2p/tx` pools the transaction, and its daemon executes the pool every round
(`process_pool`): a transaction runs once its nonce is next, and invalid ones are dropped.
**Query receipts** go the same way. The producer logs them without running them (it cannot check
another node's result), and the fee moves to the follower in every node's ledger.

`pool_prune` (every 10 s, and after each import) removes pool entries that are in the log, have
used nonces, or are older than 10 minutes.

**Spending through several followers.** A follower counts the credits already promised by its own
pooled transactions before it serves a paid query (`test_follower_counts_pooled_spending`). It cannot
see other followers' pools, so the producer is where overspending is finally refused.

## 5. Peer discovery

Every 30 s, the network daemon:

1. adds `seeds` and `upstream_url` to `node.peers`;
2. for up to 50 known peers: `GET /status`. A peer on another chain is marked bad; otherwise its role,
   `node_pub` and height are stored;
3. learns up to 50 URLs from each peer's `GET /peers` (at most 500 peers in total);
4. announces its own `public_url` with `POST /peers`. The receiver lists it only after its own
   daemon has checked it, and it holds at most 100 unchecked announcements.

A follower without `upstream_url` uses the most recently seen producer among its peers
(`test_peer_discovery`). Peers that keep failing are deleted after a day.

## 6. Pruning (D8)

With `keep_blocks = N`, a node drops the payload and signature of `exec`, `query` and `transfer`
entries more than N blocks old (`sqlchain.prune`). Headers, entry hashes and outcomes stay, so the
chain can still be verified, and the state is unaffected. A pruned node answers 410 for those
blocks. A new follower therefore needs at least one unpruned source to sync from genesis
(`test_pruned_blocks_cannot_be_synced`). Fast sync from a snapshot (§7.3) will remove this need.

## 7. After v1

### 7.1 Who is the producer?

| Option | How | Pros | Cons |
|---|---|---|---|
| **A. Fixed producer / federation** (v1) | Producer key(s) set in genesis; blocks signed by them. PoW only paces blocks and pays miners. | Simplest; no forks. | Centralized; the producer can censor. |
| **B. PoW-elected leader** (like Bitcoin-NG) | Each mined block names the next sequencer, which executes transactions at once and signs micro-blocks until the next mined block. | Keeps synchronous execution; PoW decides who leads. | A competing mined block can invalidate the loser's micro-blocks, so rollback is needed (§7.2). Handover adds latency. |
| **C. Execute on inclusion** (Nakamoto style) | Transactions wait in a mempool and run only when a mined block includes them. | Textbook security model. | Loses "send SQL, get rows back"; reorgs still need rollback. |

A federation of several producer keys (A with k-of-n signatures, or a rotating schedule) is the next
small step. B is the candidate for an open network. Decision D4 in TASKS.md.

With one producer, a 10 s block time is harmless, because blocks only pace rewards and checkpoints.
With open competition (B or C), 10 s blocks across the internet would fork often; 30–60 s is safer.

### 7.2 Rolling back in Postgres

Needed only with B or C:

1. **Finality depth.** Apply a block only once it is k blocks deep. This is simple, but adds lag.
2. **Undo log.** Row triggers record `(seq, table, op, old_row)`, and reverting applies the records in
   reverse order. DDL is the hard part.
3. **Snapshot and replay.** Restore a periodic snapshot (`pg_dump` of the account schemas, or a ZFS
   or btrfs snapshot) and replay the log up to the fork point. This is slow but always correct.

### 7.3 Fast sync

Replaying from genesis grows with history. `ledger_hash` already commits to every account's
content hash (ARCHITECTURE.md §7.2). A new node could therefore load a snapshot of block H from any
peer, check it against the header of H, and replay from H. That needs a snapshot format whose
restore gives the same `state_hash` values (T56).

### 7.4 Other open items

- Followers forward only upstream: there is no gossip between followers. A transaction pooled on
  a follower that cannot reach any producer waits there.
- No TLS, authentication or rate limits between nodes. `POST /peers` lets anyone make a node send
  `GET /status` and `GET /peers` to a URL (limited to `http(s)`, 100 pending).
- Headers-first sync and a binary encoding are not needed yet.
- A `/subscribe` WebSocket for new heads and log entries (for the app, ANDROID.md §6).
