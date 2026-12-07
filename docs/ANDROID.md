# Android messaging app: design

Goal: an Android app that holds a SQLChain key, sends messages to other addresses and receives
messages, using only the chain's own features (tables, grants, signed transactions). Tasks are
`T60`–`T66` in [../TASKS.md](../TASKS.md). The app depends on the node API (ARCHITECTURE.md §9) and on
the security fixes in milestone M1.

## 1. Overview

```text
┌──────────── phone ────────────┐            ┌──────── node ────────┐
│ Compose UI                    │  HTTPS     │ daemon (JSON API, WS) │
│ keys: BIP39 seed → secp256k1  │ ─────────▶ │        │              │
│ sign transactions & queries   │ ◀───────── │ PostgreSQL            │
│ ECIES encrypt / decrypt       │  WebSocket │  ledger, role_<id>,   │
│ Room cache of messages        │            │  schema_<id>.inbox    │
└───────────────────────────────┘            └───────────────────────┘
```

The app speaks JSON to a node daemon, not the Postgres wire protocol (decision D2).

## 2. Identity and keys

- **Seed:** a BIP39 mnemonic, as `crypto.py` uses. The app shows it once for backup and can import an
  existing one.
- **Key:** secp256k1, the curve `pg_ecdsa_verify` checks. `crypto.py` uses the Ethereum path
  `m/44'/60'/0'/0/0`. Decide whether to keep it, which makes keys interoperable but linkable across
  chains, or to use a SQLChain-specific path (decision D6).
- **Storage:** encrypt the seed with an AES key held in the Android Keystore, unlocked with biometrics
  or the screen lock. The Keystore cannot hold secp256k1 keys itself (it supports P-256, which
  `pg_ecdsa_verify` also accepts, but then there is no mnemonic backup).
- **Address:** the 33-byte compressed public key, shown as a QR code and as text with a checksum
  (bech32 with an `sqc` prefix, for example). The numeric `ledger.id` exists only once the account is funded.

Candidate libraries (check that they are current before using them): `fr.acinq.secp256k1:secp256k1-kmp-jni-android`
for signing and ECDH, `cash.z.ecc.android:kotlin-bip39` for mnemonics, and the JDK's `javax.crypto`
for AES-GCM and HKDF.

## 3. Onboarding: getting credits

An account exists only after someone sends credits to its public key, which creates `role_<id>` and
`schema_<id>`. The app therefore needs:

- **Receive screen:** a QR code of the address ("send me credits to activate").
- **Send credits:** scan a friend's QR code, then submit a `transfer` transaction (T19).
- **Faucet** on test networks: a node endpoint that funds new keys, with rate limits.

## 4. Data model: one inbox per user

Each user owns an `inbox` table in their own schema and chooses who may write to it. The following
was tested on Postgres 18 (with `sent_at` left out, because `sqlchain.block_height()` does not exist yet):

```sql
-- Run once by account 42, as a signed exec transaction
CREATE TABLE schema_42.inbox (
  id       bigserial PRIMARY KEY,
  sender   name    NOT NULL DEFAULT current_user,            -- role_<id> of the sender
  sent_at  bigint  NOT NULL DEFAULT sqlchain.block_height(), -- proposed function
  body     bytea   NOT NULL CHECK (octet_length(body) <= 4096) -- ciphertext only
);
GRANT USAGE  ON SCHEMA schema_42 TO PUBLIC;
GRANT INSERT (body) ON schema_42.inbox TO PUBLIC;        -- open inbox
--   …or contacts only:  GRANT INSERT (body) ON schema_42.inbox TO role_7, role_9;
GRANT USAGE  ON SEQUENCE schema_42.inbox_id_seq TO PUBLIC;
```

- Senders have `INSERT` only on `body`, so `sender` always comes from its default, `current_user`.
  **A sender cannot fake their identity**; an attempt to set `sender` fails with
  `permission denied`. Row-level security is not needed.
- Only the owner can `SELECT` or `DELETE` (no grant for that), so a user's inbox is private as far as
  the API is concerned. See §5 for what that protects and what it does not.
- Sending a message to account 42:
  `INSERT INTO schema_42.inbox(body) VALUES ($ciphertext)` as a signed exec transaction from the
  sender's account. The sender pays the transaction fee.
- Reading: `SELECT id, sender, sent_at, body FROM schema_42.inbox WHERE id > $last_seen`, sent as an
  **off-chain signed query** (ARCHITECTURE.md §3.2). Polling should not cost on-chain fees.
- Cleanup: the owner deletes messages after the app has cached them locally. This stops the storage rent.

**Cost and spam.** The *recipient* pays storage rent for messages sitting in their inbox. An open
inbox can therefore be spammed at the spammer's fee cost and the victim's rent cost. Mitigations:
contacts-only grants (above); a size `CHECK`; prompt deletion; later, a `SECURITY DEFINER`
"postage" function that charges the sender per message and enforces a quota.

Measured: the empty inbox table with its index takes about **32 KB on disk**, so a first message costs
real rent under the current physical-size pricing. The logical-size rent proposal (ARCHITECTURE.md §7)
fixes this.

**Alternative: an outbox per sender**, with a row-level-security policy that lets the recipient
`SELECT` rows addressed to them. The sender pays storage, which helps against spam. The cost is
discovery: the recipient cannot cheaply find out who has written to them without a shared index
table. Keep the inbox model for the MVP.

## 5. Privacy

- **Node operators see everything.** Every node stores every table, and operators are superusers.
  Grants only control what *other users* can read through the API. Message bodies must be
  **end-to-end encrypted**.
- **Encryption:** ECIES over secp256k1. Make an ephemeral key, do ECDH with the recipient's public key
  (from `ledger.pub`), derive an AES-256-GCM key with HKDF-SHA256, and send
  `ephemeral_pub (33) ‖ nonce (12) ‖ ciphertext ‖ tag (16)`. Inside the plaintext, include the sender's
  address and a timestamp, and pad the message to a fixed size bucket. Write the specification and test
  vectors first, with a Python reference next to `crypto.py`, so the app and scripts agree (T61).
- **Metadata is public.** Who wrote to whom, when, and how much (`sender`, `sent_at`, size) is visible
  on-chain. Hiding it, for example with a shared anonymous mailbox and trial decryption, is a later
  research item.
- **Sender authenticity** comes from the chain: `sender` is the role that signed the transaction.

## 6. Live updates

- While the app is open: a WebSocket to the daemon. The daemon `LISTEN`s and sends an event when a
  committed log entry inserts into `schema_<id>.inbox`.
- In the background: `WorkManager` polls every 15 minutes or more. Push notifications through FCM need
  a server-side relay. UnifiedPush is an alternative that avoids depending on Google.

## 7. Screens (MVP)

1. **Welcome:** create a new key (show the mnemonic and confirm it) or import one.
2. **Activate:** address QR code, balance, "waiting for funds"; once funded, create the inbox in one step.
3. **Chats:** conversations grouped by `sender`, unread counts.
4. **Chat:** messages, compose, send status (pending → in block n).
5. **Contacts:** scan or paste an address, set a nickname, toggle "can message me" (GRANT/REVOKE).
6. **Settings:** node URL, balance and storage used, backup seed, inbox mode (open or contacts only).

Stack: Kotlin, Jetpack Compose, OkHttp or Ktor for HTTP and WebSockets, Room for the local cache,
WorkManager for background polling.

## 8. What the app needs from the node first

| Need | Task |
|---|---|
| Secure execution; signature failures rejected | T10, T11 |
| Canonical signed message with `chain_id` | T15 |
| JSON results and per-transaction status | T17, T18 |
| `transfer` transaction type | T19 |
| Public `SELECT` on `ledger` (to look up public keys) | T14 |
| `block_height()` / `block_time()` | T22 |
| Node API: submit, signed query, account, subscribe | T40–T42 |
