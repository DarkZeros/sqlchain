# Android app: SQLChain Messenger

An Android app that holds a SQLChain key and exchanges end-to-end encrypted messages with other
accounts. It uses only chain features: an inbox in the account's schema, written through a
`SECURITY DEFINER` function, signed transactions, and paid queries. The protocol is in
[MESSAGING.md](MESSAGING.md); this document covers the app (`android/`, task T72).

## 1. Structure

```text
android/
  core/   Kotlin/JVM library, no Android code: everything that must match the Python reference
          byte for byte, so it is tested on the JVM against tests/vectors/ and a live node
    Bip39.kt      mnemonics (English word list), seed
    Keys.kt       secp256k1 keys, BIP32 derivation, signatures (RFC 6979, low s), ECDH
    Tx.kt         the signed transaction message (sqlchaind/tx.py)
    MessageV1.kt  the encrypted message format (sqlchaind/messaging.py)
    Api.kt        the node's HTTP API
    Wallet.kt     fees, nonces, exec / query / transfer (sqlchaind/client.py)
    Inbox.kt      the messaging kit: install, send, fetch + decrypt + check, delete, contacts
  app/    the Android app: Jetpack Compose, one activity
    Storage.kt       recovery words in the Android Keystore; contacts, messages and cursors
    AppViewModel.kt  state, chain calls (one at a time, for nonces), sync loop
    ui/              welcome, backup, import, chats, contacts, account, chat
```

Libraries: BouncyCastle (secp256k1, HKDF, PBKDF2), `javax.crypto` (AES-GCM), Android's
`org.json`, ZXing (the address QR code), Compose Material 3. There is no Room or OkHttp: the data
is small, and `HttpURLConnection` is enough.

## 2. Build and run

You need JDK 17 to 21 (Gradle 8.14 does not run on JDK 25) and the Android SDK, platform 34:

```bash
cd android
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64     # or Android Studio's JBR
echo "sdk.dir=$HOME/Android/Sdk" > local.properties     # or set ANDROID_HOME
./gradlew :core:test                    # vectors (no node needed)
./gradlew :app:assembleDebug            # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:installDebug             # onto a running emulator or a phone with USB debugging
```

Android Studio opens `android/` as a project.

**A node to talk to.** Start a local network with `./sqlchain.py local` (README.md). The app's default
node is `http://10.0.2.2:8401`, node 1 of that network as the emulator sees the development
machine. All nodes are equal: any of them serves the app. For a phone on the same Wi-Fi:
1. restart the nodes with `SQLCHAIN_API_HOST=0.0.0.0 ./sqlchain.py start --all`;
2. in the app, set the node (Account → Node) to `http://<computer's IP>:8401`.

The app allows plain HTTP (`network_security_config.xml`) because v1 nodes have no TLS (T45). Use
HTTPS on public networks.

**Checked on an emulator** (Android 12) against a local network of the earlier design (a block
producer and a follower):
- creating a key; funding it from the Python wallet;
- creating the inbox;
- a message from a Python client (`sqlchaind/messaging.py`), and the app's reply, which the Python
  client decrypted and authenticated;
- deletion after download;
- adding a contact; blocking it, which the chain then enforced.

The core library's `LiveNodeTest` was then run again against three equal nodes with a miner
(below).

**Tests against a running network:**

```bash
SQLCHAIN_API=http://127.0.0.1:8402 ./gradlew :core:test   # LiveNodeTest: keys 1 and 2, a new key
```

The test does what the app does, through a node that has no miner of its own:
- activates a new key with a transfer;
- creates an inbox and sends a message;
- finds the message through the free log hint;
- fetches, decrypts, checks and deletes it.

## 3. Keys

- **Create:** 12 BIP39 words (128 bits). The app shows them once, and asks the user to confirm
  they wrote them down.
- **Import:** words and an account number *n*. The key is derived at `m/44'/60'/0'/0/n`, as the
  Python wallet (`--key-index n`) does, so the development keys of `genesis/local.json` work:
  - the words in `sqlchaind/keys.py`;
  - accounts 1 to 4 hold credits.
- **Storage:** the words are encrypted with an AES-256-GCM key that the Android Keystore generates
  and never exports. `allowBackup` is off.
- **Address:** the 33-byte compressed public key in hex, also shown as a QR code. The account
  number (`ledger.id`) exists once the account has received credits.

## 4. Using the app

1. **Activate.** A new key has no account. The Account tab shows the address. Someone sends credits
   to it from the app (Account → Send credits) or the wallet:
   `python -m sqlchaind wallet --api … --key-index 1 transfer <address> 1000000`.
2. **Create the inbox.** Account → *Create my inbox* runs `apps/messaging/inbox.sql` as one `exec`
   transaction. Others can then write to this account.
3. **Contacts.** Add a contact with *+*, by account number or public key. The app looks the
   account up and warns if the contact has no inbox, or accepts contacts only. Each contact's menu:
   - *Allow* or *Block*: rows in the inbox's `contacts` table;
   - *Rename*;
   - *Remove*.
4. **Inbox mode.** *Anyone can write to me* switches the inbox between open and contacts-only
   (`inbox_config.open`).
5. **Chat.** A message is encrypted to the recipient's ledger key and sent with
   `SELECT schema_<id>.send(…)`. It shows *sending…*, then *in block n*, or *not sent* with the
   reason: no inbox, not allowed, quota, or credits. Sent messages are kept on the phone in clear
   text, because only the recipient can decrypt them on the chain.

## 5. Receiving

While the app is on screen, every 10 seconds it:

1. reads `/status` and its account (balance, rent);
2. reads the log since the last position (`GET /log?from_seq=…&kind=exec`, free) and looks for
   successful transactions that call its own `send()`. That is a hint only: a message sent through
   another account's function would not match. The app therefore also fetches every 5 minutes, on
   start, and on *Refresh*;
3. on a hint, fetches with a **paid query** served by the node it talks to: the rows after the last
   downloaded id, with each sender's ledger key;
4. decrypts every body. It shows a message only if the key inside matches the sending account
   (MESSAGING.md §2, check 3). Otherwise the message is marked *unreadable*, with the reason;
5. deletes the downloaded rows from the chain (*Delete from the chain after download*, on by
   default). One `exec` stops the storage rent. This is cheaper than keeping a message for more
   than a few minutes with the local genesis's prices.

**Writes wait for a block.** The node pools an `exec` or `transfer` and answers at once with a dry
run (`{"status": "pending", "tx_hash", "dry_run"}`). The transaction takes effect when a block
includes it, built by any node of the network. `Wallet.waitFor(txHash)` polls `GET /tx/{hash}`
until then:
- a message shows *sending…* until its block arrives, and the chain thread stays free meanwhile;
- creating the inbox, deleting, the inbox mode, contacts and transfers return once included.

A node's log and its inbox rows change together, when it imports a block, so the hint and the
fetch agree. After creating the inbox, the app reads it only once its node has that block.
Queries are always served by, and paid to, the node the app talks to (`fee_to` = its `node_pub`).

Whether the account has an inbox is checked once, with a paid query unless the node allows free
reads, and again only on *Refresh*.

**Costs** with `genesis/local.json`:

| Action | Cost in credits |
|---|---|
| Sending a 256-byte body | 1000 plus the bytes of the SQL, about 1600 |
| A fetch | 100 plus the bytes of the SQL, about 300 |
| Deleting downloaded rows | about 1030 |
| Reading the log | free |

## 6. Security notes

- Node operators see who writes to whom, when, and the size bucket of each message, but not the
  content (MESSAGING.md §1).
- The phone trusts its node for the account data and log it reads. A dishonest node can hide
  messages or show wrong balances. It cannot forge messages: those are authenticated by the
  sender's key inside the ciphertext, and by the transaction signature that the chain checks.
- The words are as safe as the phone's app sandbox. Locking them behind the screen lock or
  biometrics is still to do (§7).

## 7. Not done yet

- **Background delivery:** syncing stops when the app leaves the screen. Next steps:
  - `WorkManager` polling;
  - push through a `/subscribe` WebSocket (T44) with a relay;
  - or UnifiedPush.
- Keystore protection with user authentication; biometric unlock.
- Scanning QR codes (the app shows one but cannot read one yet); a checksummed address format (D6).
- Several devices for one account. The `lastInboxId` cursor and deletion assume a single reader.
- Attachments and read receipts (message kinds other than text); groups; forward secrecy
  (MESSAGING.md §4).
