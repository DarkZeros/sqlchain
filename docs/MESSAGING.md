# Messaging on SQLChain, version 1

Messages between accounts, built only from chain features: a table in the recipient's schema, a
`SECURITY DEFINER` function to write to it, signed transactions, and end-to-end encryption. This
is the protocol the Android app ([ANDROID.md](ANDROID.md)) implements. The references are:
- [`apps/messaging/inbox.sql`](../apps/messaging/inbox.sql): the inbox kit (T70);
- [`sqlchaind/messaging.py`](../sqlchaind/messaging.py): the message format (T71);
- [`tests/vectors/messaging_v1.json`](../tests/vectors/messaging_v1.json): the test vectors.

Tests: `tests/test_06_messaging.py` (the kit, replayed on a second node) and
`tests/test_07_message_crypto.py` (the format, the vectors, and a message sent end to end).

## 1. The inbox kit

An account that wants to receive messages runs `inbox.sql` once, as an `exec` transaction. That
creates, in its own schema `schema_<id>`:

| Object | Who can use it | Purpose |
|---|---|---|
| `inbox(id, sender, height, sent_at, body)` | owner only | received messages. `sender` is an account id, `height` the block, `sent_at` the logged time, `body` the ciphertext. |
| `contacts(acc_id, allowed)` | owner only | accounts explicitly allowed (`true`) or blocked (`false`) |
| `inbox_config(open, max_body_bytes, max_pending)` | owner only | open to everyone or contacts only (default open); body size limit (default 4096); stored messages per sender (default 50) |
| `send(body bytea) → id` | everyone | deliver a message: the only way to write to the inbox |
| `inbox_info() → (version, open, max_body_bytes)` | everyone, free reads included | does this account have an inbox, and may I write to it? |

Operations (`acc` is the recipient's account id, looked up with
`SELECT id FROM sqlchain.ledger WHERE pub = '\x…'`):

| Who | What | Transaction | SQL |
|---|---|---|---|
| anyone | check the inbox | free read or `query` | `SELECT * FROM schema_<acc>.inbox_info()` |
| sender | send | `exec` | `SELECT schema_<acc>.send('\x<body>'::bytea)` |
| owner | read new messages | `query` (paid to the node that serves it) | `SELECT i.id, i.sender, l.pub, i.height, i.sent_at, i.body FROM inbox i LEFT JOIN sqlchain.ledger l ON l.id = i.sender WHERE i.id > $last ORDER BY i.id` |
| owner | delete what it has | `exec` | `DELETE FROM inbox WHERE id <= $n` |
| owner | contacts only | `exec` | `UPDATE inbox_config SET open = false; INSERT INTO contacts VALUES (7, true)` |
| owner | block an account | `exec` | `INSERT INTO contacts VALUES (9, false) ON CONFLICT (acc_id) DO UPDATE SET allowed = false` |

`sqlchaind/messaging.py` has helpers that build these payloads.

**What the chain guarantees**

- **The sender is the signer.** `send()` records `sqlchain.tx_account()`, the account that signed
  the transaction. Calling through another account's function does not change it
  (`test_sender_is_the_signer`).
- **Other accounts cannot read, change or delete the inbox.** There are no grants on the tables,
  and free reads cannot see them either.
- **Code runs as its owner.** `send()` runs as the inbox owner, and so do any triggers the owner
  adds. The sandbox refuses another account's code that would run with the caller's privileges
  (ARCHITECTURE.md §5). Sending a message therefore cannot make the sender run the recipient's
  code as the sender (`test_owner_triggers_run_as_the_owner`).
- **Spam costs the spammer.** Every `send` is a paid transaction, and a failed one still pays.
  The recipient limits the damage with contacts-only mode, blocking, the size limit and the
  per-sender quota.

**What it does not hide.** Node operators can read every table, and the log is public. A
message's sender, recipient, time and size are visible to them, so only the body is private: the
body must be encrypted (§2). The recipient pays storage rent for stored messages, so the app
deletes messages once it has them.

## 2. Message format `SQLCHAIN/msg/v1`

ECIES over secp256k1 (the curve of account keys), with HKDF-SHA256 and AES-256-GCM. All
integers are big-endian.

```text
body       = 0x01 ‖ ephemeral_pub (33) ‖ nonce (12) ‖ ciphertext ‖ tag (16)

ephemeral  = a fresh random secp256k1 key for every message
nonce      = 12 fresh random bytes
shared     = x coordinate of ephemeral_priv · recipient_pub                      (32 bytes)
key        = HKDF-SHA256(ikm  = shared,
                         salt = ephemeral_pub ‖ recipient_pub,
                         info = "SQLCHAIN/msg/v1", length = 32)
aad        = 0x01 ‖ ephemeral_pub ‖ recipient_pub
ciphertext ‖ tag = AES-256-GCM(key, nonce, plaintext, aad)

plaintext  = sender_pub (33) ‖ int8 sent_ms ‖ kind (1) ‖ uint16 length ‖ content (length bytes)
             ‖ zero bytes up to the size below
```

- `recipient_pub` is the compressed key that the ledger holds for the recipient's account.
- `kind` 1 is UTF-8 text. Other values are reserved: attachments, receipts, contact cards.
- **Padding:** the body is exactly 256, 512, 1024, 2048 or 4096 bytes, the smallest that fits. The
  overhead is 106 bytes, so content is at most 3990 bytes, and at most 150 in the smallest size.

**Receiving.** For each row from the inbox:

1. Check that the body has a valid size and version 1. Decrypt it with the account key; a failed
   tag check means it is not for this key, or was changed.
2. Check that the padding is all zeros.
3. **Check that `sender_pub` equals the ledger key of the row's `sender` account** (`l.pub` in the
   fetch query). Otherwise someone sent a copy of a message that another account wrote, and the app
   must reject it (`test_end_to_end_through_the_kit`).
4. Show the sender account (its key, or a contact name kept on the phone), `sent_at` or `height`
   (the chain's time), and the content. `sent_ms` is the sender's own clock.

**Properties.**
- Only the recipient key can decrypt.
- The ephemeral key makes every body different, even for equal messages.
- Messages are not signed separately, because the transaction signature already authenticates the
  sender account. Check 3 then binds the content to that account.
- There is **no forward secrecy for the recipient**: a stolen recipient key decrypts every stored
  message. Deleting messages from the inbox promptly limits what an attacker can collect from the
  chain, but nodes may keep history.

## 3. Messages before their block

A `send` writes the inbox only when a block includes it, and blocks can be minutes apart. Every
node has the transaction much sooner: it is pooled where it was sent, and the nodes gossip their
pools every half second. The pool holds the signed transaction, so the recipient can read the
message there, check it the way its block will, and show it at once.

`GET /mempool?full=true&kind=exec&contains=schema_<acc>.send(` lists those transactions (free,
no transaction needed). Each entry has the transaction as its sender signed it (`tx`), the sending
account's ledger key (`pub`), and `ready`: whether a block built now would take it. It is ready
when each of the account's nonces before it is pooled once, no other pooled transaction has its
nonce, and the account's credits pay for it and those before it.

The recipient keeps an entry only if:
1. `ready` is true. A sender could pool many messages with nonces far ahead, or more than its
   credits pay, and pay nothing: a block would never take them;
2. the payload is exactly `SELECT schema_<acc>.send('\x<body>'::bytea)`, to its own account. A
   payload that does more waits for its block;
3. the transaction is an `exec` of the entry's account, its hash is the entry's, and its
   signature verifies with `pub`. The node is not trusted for any of it;
4. the body decrypts, and its `sender_pub` equals `pub` (§2, check 3).

Such a message is still not on the chain. Its block may refuse it: the inbox accepts contacts
only, blocks the sender, or has its quota of the sender's messages. It may be dropped: another
transaction of the sender spent its credits, or its nonce, first. And a node may leave entries
out of the list. So:
- the app applies the inbox's own rules first (open or contacts only, blocked), shows what
  passes, and marks it *not in a block yet*;
- when the transaction leaves the pool, `GET /tx/{hash}` says where it went. In a block with
  status `ok`, its inbox row follows; otherwise the app removes the message;
- the inbox row, once fetched, completes the message (inbox id, block). The two are matched by
  sender account and `sha256(body)`: a copy of the body sent by another account stays a separate
  message, which check 3 makes unreadable.

The sender's app shows one tick once the node has pooled the message and its dry run delivered
it, and two once a block includes it.

**Told as it comes.** `GET /events?kind=exec&contains=schema_<acc>.send(` keeps a connection open
(Server-Sent Events) on which the node says `pool` as each such transaction comes into its pool,
and `block` at each new block. The events carry no message, only its `tx_hash`: the app then reads
the pool and its inbox as above, with the same checks. A message reaches the recipient's node
through gossip, every half second, so it shows about a second after it was sent, without the app
asking every few seconds. The app keeps the connection while closed too, and notifies new messages
(ANDROID.md §6); `ping` sets how often the node sends its keep-alive line (5 to 300 s, default 15),
which a phone in the background asks for once a minute.

References: `pooled_messages` in [`sqlchaind/messaging.py`](../sqlchaind/messaging.py) and
`Inbox.pooled` in the Android core library. Tests:
`test_pool_lists_signed_transactions_and_which_a_block_would_take` and
`test_messages_are_read_from_the_pool_before_their_block` and the `test_events_*` tests
(`tests/test_05_daemons.py`), `PooledTest.kt`, `EventsTest.kt`, `LiveNodeTest.messagesEndToEnd`,
and `InboxLogicTest.kt` in the app.

## 4. Test vectors

`tests/vectors/messaging_v1.json` lists inputs and the exact expected body, for these cases:
- short text;
- empty content;
- non-ASCII text;
- a body in the second size;
- the largest content.

The inputs are the sender, recipient and ephemeral private keys, the nonce, `sent_ms`, `kind` and
`content_hex`; the expected output is `body_hex`. An implementation must reproduce every
`body_hex` from these inputs, and decrypt it back to them. `python tests/test_07_message_crypto.py`
regenerates the file, and the test suite checks that it is current.

## 5. Later

- Messages to groups: one body per member, or a shared group key distributed with v1 messages.
- Forward secrecy: prekeys published in a table in the account's schema, as in X3DH.
- Hiding who writes to whom: a shared mailbox and trial decryption.
- Push without a lasting connection from each phone (ANDROID.md §8).
