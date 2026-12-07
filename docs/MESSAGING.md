# Messaging on SQLChain, version 1

Messages between accounts, built only from chain features: a table in the recipient's schema, a
`SECURITY DEFINER` function to write to it, signed transactions, and end-to-end encryption. This
is the protocol the Android app ([ANDROID.md](ANDROID.md)) implements. The references are:
- [`apps/messaging/inbox.sql`](../apps/messaging/inbox.sql): the inbox kit (T70);
- [`sqlchaind/messaging.py`](../sqlchaind/messaging.py): the message format (T71);
- [`tests/vectors/messaging_v1.json`](../tests/vectors/messaging_v1.json): the test vectors.

Tests: `tests/test_06_messaging.py` (the kit, on a producer and a follower) and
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

## 3. Test vectors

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

## 4. Later

- Messages to groups: one body per member, or a shared group key distributed with v1 messages.
- Forward secrecy: prekeys published in a table in the account's schema, as in X3DH.
- Hiding who writes to whom: a shared mailbox and trial decryption.
- Push notifications (ANDROID.md §6).
