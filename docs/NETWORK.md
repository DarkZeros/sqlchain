# Multi-node SQLChain

How several nodes form one chain: open proof of work between equal nodes, fork choice by chain
work, and checkpoint copies of the database to undo blocks. The single-node design is in
[ARCHITECTURE.md](ARCHITECTURE.md), and the tasks are in [../TASKS.md](../TASKS.md). The code:
- `db/40_blocks.sql`: building, sealing and importing blocks;
- `sqlchaind/consensus.py`: block store and fork choice;
- `sqlchaind/checkpoint.py`: checkpoint databases;
- `sqlchaind/net.py`: the network daemon;
- `sqlchaind/api.py`: the endpoints.

## 1. Why this is harder than a normal blockchain

1. **Execution is arbitrary SQL.** Undoing a block means undoing arbitrary `INSERT`, `DROP TABLE` or
   `GRANT` statements, and Postgres cannot roll back a committed transaction. SQLChain undoes blocks
   by going back to an older copy of the database and replaying (§5).
2. **Replay must be bit-exact.** Every node replays every block and must reach the same state
   hash (ARCHITECTURE.md §9).
3. **Transactions run when a block includes them**, as in Nakamoto-style chains. A node answers a
   write with a *dry run* (what it will probably do) and the client waits for the block (§3).

## 2. Equal nodes, open proof of work (D4)

```text
 client ──POST /tx──▶ any node ──gossip /p2p/tx──▶ every node's pool
 miner ──GET /mining/template──▶ a node builds a block from its pool and signs it
 miner ──POST /mining/submit──▶ that node stores and imports the mined block ──push /p2p/block──▶ peers
```

Every node runs PostgreSQL and `sqlchaind node` (API and network daemon), and has its own key
(`node_pub`). No node has a special role:

- **Any node builds blocks.** `GET /mining/template?miner_pub=…` makes the node build the next block
  on its own tip from its pool (`sqlchain.build_block`). It applies the transactions that can apply,
  adds the coinbase and seals the block, all in a transaction that it then rolls back. It keeps the
  result in `node.templates`, signs `seal_message(block_hash)` with its key, and returns the header.
- **Any key mines.** A miner polls a template and searches for a nonce. A new `block_hash` means the
  tip or the pool changed, so the miner starts over. It submits `{block_hash, nonce}` to the node
  that built the template.
- **Every node checks everything.** A block is imported only if replaying it gives the same
  entries, outcomes and state hash (§4.2).

```text
block_hash   = sha256('SQLCHAIN/block/v3' ‖ int8 height ‖ prev_hash ‖ tx_root ‖ ledger_hash
                      ‖ int8 ts ‖ int8 difficulty ‖ server_pub ‖ miner_pub)
server_sig   = ECDSA(server key, sha256('SQLCHAIN/seal/v2' ‖ block_hash))
pow_hash     = sha256(block_hash ‖ int8 nonce)        valid if pow_hash × difficulty < 2^256
chain_work   = chain_work(parent) + difficulty         (difficulty: expected hashes per block)
```

`ledger_hash` is the state hash after the block: balances, nonces, rent and the content hash of
every account's tables and functions (ARCHITECTURE.md §7.2). The server signs it, so a block also
says which node vouched for that state. `pow_hash` is the block's id: the next block's
`prev_hash` points to it.

**Coinbase.** The last entries of each block pay:
- output 0: `block_reward` to `miner_pub`;
- output 1: `server_fee_share_bp / 10000` of the block's `exec` and `transfer` fees to `server_pub`,
  the node that built the block (50 % on the local chain).

The rest of those fees is burned. A paid `query` is different: its whole fee goes to the node
that served it (`fee_to`), when its receipt is included in a block.

## 3. Transactions

`POST /tx` on any node:

| Transaction | What the node does |
|---|---|
| `query` | `fee_to` must be this node's `node_pub` (SQ008 otherwise). It runs the query on its own state at once (`sqlchain.serve_query`) and returns the rows. It keeps the signed receipt in its pool, so the fee is paid when a block includes the receipt. |
| `exec`, `transfer` | checks it and pools it (`sqlchain.submit_tx`). It runs a **dry run** on its state, after the same account's earlier pooled transactions, and rolls it back (skipped, `{"status": "skipped", "pending": n}`, behind more than `dry_run_max_pending` of them). It answers 202 `{"status": "pending", "tx_hash", "accepted", "dry_run": {"status", "result" or "error"}}`. |

Rejected transactions leave no trace (SQ001–SQ009, ARCHITECTURE.md §4.5). A nonce ahead of the
account's next one is pooled, and the dry run says `rejected` with SQ005 until its turn.

The client then polls `GET /tx/{tx_hash}`:
- `{"in": "pool"}`: waiting;
- `{"in": "block", "height", "confirmations", "final", "entry"}`: included, with its outcome;
- `not_found`: never seen, or **dropped**. The dry run is only a forecast: at build time the
  transaction can fail differently, run out of time (SQ013, never included), or become stale.

The wallet CLI waits for inclusion unless given `--no-wait`. In code, the clients wait when asked:
`exec(..., wait=True)` or `wait(tx_hash)` in `sqlchaind.client.Client`, and `wait = true` or
`waitFor(txHash)` in the Android `Wallet`. The waited answer carries the dry run's rows. An `exec`
that fails in its block is still included and still pays (`status: error`).

**Pool rules** (`node.mempool`):
- `build_block` takes transactions by account and nonce, in several passes, so a transfer can
  create the account that sends the next one. Transactions that may apply later stay pooled:
  earlier nonce missing, account not created yet, not enough credits yet. The others are dropped:
  stale, bad, or timed out.
- `pool_prune` (every 10 s, and after each import) removes entries that are in the log, have used
  nonces, or are older than 10 minutes.
- A node counts the credits already promised by its pooled transactions before it serves a paid
  query.
- `GET /mempool?full=true` serves the pool as it is gossiped: each transaction as its client
  signed it, the sender's ledger key, and `ready`. An exec or transfer is ready when each of the
  account's nonces before it is pooled once, no other pooled transaction has its nonce, and the
  account's spendable credits pay for it and those before it: a block built now would take it.
  Apps read messages there before their block (MESSAGING.md §3); `kind`, `acc_id` and `contains`
  (text in the payload, 1 to 256 characters) filter the list.

## 4. Blocks between nodes

### 4.1 Block store

Every block a node hears of goes into `node.block_store` once its **header** checks out
(`Consensus.check_header`, `Consensus.add`), whatever branch it is on:
- the fields and their sizes;
- `block_hash` recomputed from the header;
- the proof of work;
- the server's signature;
- the difficulty within the genesis limits;
- `n_entries` equal to the number of entries;
- a timestamp at most `max_future_ms` ahead of this node's clock. A block dated further ahead is
  not stored and not marked invalid (SQ014): it is too early, and the sender or a pull offers it
  again later.

Once the parent is known: the height is the parent's + 1, and `chain_work` is the parent's plus
the difficulty. Until then the block is an **orphan** (`chain_work` NULL). It is linked when its parent
arrives, and the network daemon pulls when it has orphans.

A block whose import fails is marked `invalid`, with the reason, and so are all its stored
descendants ("ancestor …"). Fork choice never tries them again.

### 4.2 Import

`sqlchain.import_block` applies a block on the live tip, or raises SQ012 if the block does not
extend it. It changes nothing unless all of these hold (SQ011 otherwise):

1. The header hashes, proof of work and signature (cheap checks first).
2. The difficulty is what `next_difficulty` gives for this height; the timestamp is after the
   parent's and at most `max_future_ms` ahead of this node's clock (SQ014 if it is further ahead).
3. Replaying each entry gives the identical entry: outcome, fee receiver, sequence number and
   timestamp. Signatures, nonces, fees and credits are checked as when the block was built. An `exec`
   that failed there is run and thrown away. One that succeeded there must succeed here, with a
   10× longer timeout (`replay_timeout_ms`).
4. The coinbase is exactly the outputs this block owes, after all transactions.
5. Sealing locally gives the same `n_entries`, `tx_root`, `ledger_hash` and `block_hash`.

The builder imports its own mined block the same way: it does not trust its template.

### 4.3 Fork choice

The node follows the valid branch with the **most chain work**. With equal work, it keeps the
chain it has. Every round, the network daemon runs `Consensus.step()`:

1. It links orphans whose parent arrived.
2. It finds the stored valid block with more work than the live tip.
3. If that branch extends the tip, it imports the blocks in order, up to 100 per round.
4. If the branch forks below the tip, it **reorganises** (§5).
5. It moves the final checkpoint along (§5).

The API imports at once a block that extends the live tip, such as a miner's block or a peer's
next block, so a miner's block is on the chain before `/mining/submit` returns. Everything else
waits for the daemon's round, which the API wakes up.

### 4.4 Pull, push and gossip

Each round of the network daemon (0.5 s by default):

- **Pull** (every 5 s, and at once when orphans are waiting): `GET /status` of up to 8 peers, those
  with the most work first. From a peer with more `chain_work` than this node knows of:
  1. it finds the last block in common from the peer's `/headers`, in windows that grow 4× (64, 256, …);
  2. it stores the peer's blocks after that (`GET /blocks/{h}`), up to 100 per round.
- **Push**: a new tip goes to every peer's `POST /p2p/block`. A peer that does not know the parent
  stores it as an orphan and pulls.
- **Gossip**: up to 200 pooled transactions and query receipts that the peers have not had from
  this node yet go as one list to every peer's `POST /p2p/tx`. They are sent again after 5 minutes
  if they are still pooled.
- **Housekeeping** (every 10 s):
  - `pool_prune`;
  - block store entries more than 1000 blocks below the checkpoint, and invalid ones older
    than a day, are deleted;
  - `prune(keep_blocks)` if set (§7).

**Refused blocks.** When a block fails its import (state, outcome or signature mismatch), the peer
that sent it is marked bad (`failures = 99`), so it is no longer used. The reason is kept in the
`sync_error` setting, which `/status` and `sqlchain.py status` show, until the node imports a
block again. A node whose own database was changed outside the chain sees every new block refused
this way.

## 5. Checkpoints and reorganisations

Blocks run arbitrary SQL and cannot be undone in place. So a node keeps two databases in its
cluster:

| Database | Holds | Used by |
|---|---|---|
| `sqlchain` (live) | the state after the tip it follows | the API and the daemons |
| `sqlchain_final` (checkpoint) | the state after block `final_height`, `confirmations` (3) blocks behind the tip | only the consensus engine |

**The checkpoint follows the tip.** Each round, the live blocks that are more than `confirmations`
deep are imported into the checkpoint as well (`advance_final`). The checkpoint therefore replays
every block a second time. `GET /tx` says `final: true` once the checkpoint has the transaction.

**Reorganisation** to a branch that forks at height F (`Consensus.reorg`):

1. If F is below `final_height`, the checkpoint is first rebuilt from genesis up to F. This is
   slow, but rare.
2. `sqlchain_final` is copied to `sqlchain_next` (`CREATE DATABASE … TEMPLATE`).
3. Into the copy go the live chain's blocks from `final_height + 1` to F, then the new branch.
   A block of the branch that fails is marked invalid, and the import stops there.
4. If the copy has no more work than the live chain, it is dropped and nothing changes.
5. Otherwise the copy is **swapped in** (`Databases.swap`):
   1. the live database stops taking connections, and its sessions are closed;
   2. the node's own tables (`node.settings`, `mempool`, `peers`, `block_store`, `templates`) are
      copied into the copy;
   3. the databases are renamed, and the old one is dropped.

   The daemons' connection pools reconnect by name.
6. The `exec`, `transfer` and query receipts of the undone blocks go back to the pool if they are
   still valid. They are then included again by the next block on the new branch.

A crash between the renames is repaired at the next start (`Databases.recover`). The checkpoint
is checked against the live chain at start, and rebuilt if it is not on it.

Undo and replay need a **superuser connection** to the node's cluster: `sqlchaind node --admin-db
DSN`, which `sqlchain.py` passes. Without it a node can only extend its chain. It logs an error
when a heavier branch forks below its tip.

`test_04_consensus.py` covers these cases: reorganisation, equal work, forks below the
checkpoint, replay after the checkpoint, invalid descendants, no admin access, and an
interrupted swap. In `test_05_daemons.py`, `test_partition_heals_by_reorganisation` does it over
HTTP: two halves of a network mine apart, and when they reconnect, the lighter half undoes its
block and re-pools its transaction.

## 6. Peer discovery

Nodes find each other the way Kademlia does (`sqlchaind/discovery.py`, `net.py`), over the same
HTTP port as the API.

**Networks and seeds.** `sqlchaind/networks.py` names the public networks:

| Network | Port | Genesis | Seed |
|---|---|---|---|
| main | 2009 | `genesis/main.json` | `sqlchain.darkzeros.mooo.com` |
| test | 2010 | `genesis/test.json` | `sqlchain.darkzeros.mooo.com` |

"will" and "win", from the project's hidden message (the development mnemonic in `keys.py`), are
words 2009 and 2010 of the BIP39 list; 2009 is also the year of Bitcoin's first block. Each genesis
names its network, so the two chains have different `chain_id`s. `sqlchain.py init --network main`
uses the network's genesis, port and seeds. A seed without a port gets the network's.

**Node ids.** A node's id is `sha256(node_pub)`. The distance between two nodes is the XOR of their
ids, and a peer belongs in bucket `bit_length(XOR) − 1` (0–255) of this node's table.

**Hello.** A node greets a URL with `POST /p2p/hello {"challenge": 32 random bytes, "url" or
"port"}`. The answer holds the peer's `chain_id`, `node_pub`, height, `chain_work`, tip, version,
the URL it announces, the caller's IP as the peer sees it (`your_ip`), and the signature of
`"SQLCHAIN/hello/v1" ‖ chain_id ‖ challenge` with the peer's node key. The caller checks it:
- another `chain_id`, no signature (a node without a key), or a bad signature: the URL is marked
  bad (failures = 99) and never used;
- its own `node_pub`: the URL is this node under another name, forgotten and not tried again;
- a `node_pub` already known under another URL: one URL is kept, a seed's first, then the one
  the peer announces, then the one known first. The other is not tried again for an hour.

A greeted peer is *verified*: it gets its id, bucket, height and work, and `verified_since` (kept
while it keeps answering, reset after 3 failures in a row). The greeted node, in turn, takes the
caller's `url` (or `port` at the caller's IP) as a candidate, and greets it back before listing it.
At most 100 unverified candidates wait at a time.

**Every round** (every 30 s, every 5 s while the node has fewer than two peers), the daemon:
1. adds the seeds;
2. greets, at most 32 per round: the candidates never greeted, the peers last verified more than
   10 minutes ago, and the peers that failed, after 15 s × 2^failures (at most an hour);
3. looks up an id: its own id one round, a random id the next. A lookup asks the 3 closest known
   peers for the nodes closest to the id (`GET /p2p/nodes?target=<id>`, Kademlia's FIND_NODE), then
   the 3 closest it has not asked yet among those, for 3 rounds. Its own id finds the nodes near
   it; random ids fill the far buckets;
4. greets what the lookup found.

At most 500 URLs are kept. Peers that fail 10 times in a row, and unverified URLs that fail 3 times,
are deleted after a day.

**The table.** A bucket holds at most 8 peers (K = 8): the ones verified the longest
(`verified_since`), as Kademlia prefers old contacts, so a flood of new nodes cannot push out peers
that have been answering for hours. Pull, push and gossip use 8 peers of the table: the longest-lived
of each bucket first (near and far ones), then the next of each, the most work first within a rank.

**Its own address.** With `public_url` set, a node announces it. Without one, a node that listens
on a public interface announces only its port; the peers it greets tell it its IP, and the address
most peers see becomes its `detected_url`. A node that listens on 127.0.0.1 announces nothing.

`GET /peers` lists the peers known (for people and the old protocol), and `POST /peers {"url"}`
still adds a candidate. Clients such as the app use `GET /p2p/nodes` to find more nodes
(docs/ANDROID.md §4).

## 7. Pruning (D8)

With `keep_blocks = N`, a node drops the payload and signature of `exec`, `query` and `transfer`
entries more than N blocks old (`sqlchain.prune`). Headers, entry hashes and outcomes stay, so
the chain can still be verified, and the state is unaffected. The `pruned_below` setting records
where the last run stopped, so each run visits only the blocks that became old enough since. A
reorganisation swaps in a copy of the checkpoint, which is never pruned, and clears the setting:
the next run goes over the old blocks once more.

The blocks after the checkpoint, and at least `confirmations + 1` blocks, are always kept, because
a reorganisation replays them. A checkpoint rebuild that needs a pruned block fetches it from a
peer (`GET /blocks/hash/{pow_hash}`). A pruned node answers 410 for those blocks, so a new node
needs at least one unpruned source to sync from genesis.

## 8. Settings and operation

`node.settings`, written by `sqlchain.py init` and shown in `/status`:

| Setting | Meaning |
|---|---|
| `node_pub` | this node's key: signs the blocks it builds, receives its fee share and the query fees. The daemon refuses to start with another key. |
| `network` | `main` or `test` (`init --network`): the default port of its seeds, shown in `/status` |
| `public_url` | the URL other nodes reach it at (announced) |
| `detected_url` | without a `public_url`: the address its peers see it at (§6), written by the network daemon |
| `seeds` | comma-separated peer URLs or host names to start from (`--seeds`, the `--join` URL, or the network's) |
| `free_reads` | `on` / `off` (D3) |
| `keep_blocks` | pruning (§7) |
| `dry_run_max_pending` | the most earlier pooled transactions of an account a dry run replays (16); past it the dry run is skipped |
| `final_height`, `sync_error`, `pruned_below` | written by the network daemon |

```bash
./sqlchain.py local --nodes 3 --miners 2      # 3 nodes on genesis/local.json, 2 miners
./sqlchain.py status                          # height, tip, checkpoint, pool, peers of each node
```

On another machine: `./sqlchain.py init --join http://host:8400 --public-url http://me:8400`, then
`./sqlchain.py start`, then point a miner at the node: `python -m sqlchaind miner --api … --key-file …`.

## 9. Known limitations

**Consensus**
- **Block time and forks.** With 10 s blocks and low difficulty, two nodes often build competing
  blocks. Fork choice resolves them, but each reorganisation copies a database and replays up to
  `confirmations` blocks. A public network needs a longer block time (30–60 s) or more
  `confirmations`.
- **Difficulty adjustment** happens every `retarget_blocks` blocks (60), by at most 4×, so the block
  time lags behind a sudden change in hash rate until the next retarget.
- **Timestamps depend on the nodes' clocks.** A block more than `max_future_ms` (60 s) ahead of a
  node's clock waits (SQ014), so nodes need roughly synchronised clocks (NTP). Within that margin, and
  backwards down to the parent's timestamp, a builder still chooses the timestamp.
- **A slow transaction is everyone's cost.** Every node replays every `exec` with a 10× longer
  timeout. A transaction that takes almost `tx_timeout_ms` costs each node that much time per
  replay, and the fee does not scale with it.
- **The builder decides outcomes and order.** Other nodes check them by replaying, but a builder
  can still leave transactions out (censor). Another node's next block includes them.
- **Reorganisations are full copies.** `CREATE DATABASE … TEMPLATE` copies the whole database,
  `block_store` included, so a reorganisation costs O(database size). A fork below the checkpoint
  replays from genesis. Copy-on-write filesystems (ZFS, btrfs), or an undo log, would make this
  cheaper.
- Signatures with a high s are valid, in SQL (`sqlchain.verify_signature`) as in the Python header check,
  so (r, n − s) is a second signature of the same transaction or block. It changes no hash:
  `tx_hash` and `block_hash` do not cover the signature.

**Network**
- **Node ids cost nothing.** Anyone can make many keys, and so many node ids near a target. Buckets
  keep the peers that have answered longest, so new nodes cannot push out old ones, but a node
  that starts with only attackers' seeds sees only them. Ids are not tied to IP addresses or to work.
- A pushed block names its sender only as `push:<IP>`, which is not a peer URL, so a peer that
  pushes bad blocks is not marked bad. Only pulls can mark a peer bad. The in-memory set of
  refused blocks grows until the daemon restarts.
- No TLS, authentication or rate limits between nodes (T45). `POST /peers` lets anyone make a node
  send `GET /status` and `GET /peers` to a URL (limited to `http(s)`, 100 pending).
- No fast sync: a new node replays from genesis (T56). `ledger_hash` already commits to every
  account's content, so a snapshot of block H could be checked against H's header.
- `GET /events` (T44) keeps no events: a client that reconnects reads everything once again. Each
  stream is a connection held open: a phone in the background keeps one (ANDROID.md §6), pinged as
  often as it asks (`ping`, 5 to 300 s). The
  hub reads the pool and the tip every half second while anyone listens, and at once when its
  own process pooled a transaction or stored a block; a row that commits more than 2 s after its
  `received_at` is not announced (the client's own checks find it).
