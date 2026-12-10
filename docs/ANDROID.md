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
    Networks.kt   the main and test networks, their ports and seed; NodeFinder: discovery and ranking
    Wallet.kt     fees, nonces, exec / query / transfer (sqlchaind/client.py)
    Inbox.kt      the messaging kit: install, send, fetch + decrypt + check, delete, contacts
    Vault.kt      the account's own encrypted records on the chain (contacts, notes), §5
  app/    the Android app: Jetpack Compose, one activity
    Storage.kt       recovery words in the Android Keystore; per network: contacts, profile, messages, cursors
    MessengerApp.kt  the process: its one AppViewModel, for the screen and the background service
    AppViewModel.kt  state, chain calls (one at a time, for nonces), sync loop, node search, faucet
    InboxSync.kt     the rules of receiving: intervals, merging messages, what to notify
    MessageService.kt  the background service (§6): keeps the sync running off screen
    Notifier.kt      notifications: a conversation's new messages, the service's own
    VaultSync.kt     how the phone's contacts and profile merge with their copy on the chain
    ui/              Theme (colours, light and dark), Icons, Common (avatars, wallpaper, formats),
                     KeyScreens (welcome, backup, import), HomeScreen (chats, contacts),
                     NetworkScreen, AccountScreen, ChatScreen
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
./gradlew :app:assembleStaging          # app/build/outputs/apk/staging/app-staging.apk
```

**Staging** is the release build signed with the debug key. Both are minified by R8 (shrunk,
optimized, renamed; unused resources removed: about 3 MB instead of 10) and not debuggable, so
they run at full speed. Staging updates a debug install in place, keeping its key and data, with
`adb install -r`. `release` has no signing key in the repository: its APK is unsigned, and a phone
with a debug install would have to uninstall it, and lose its data, to take one signed with
another key. R8's rules are in `app/proguard-rules.pro`. The app needs none of its own so far: it
has no reflection, and the core's resources (`inbox.sql`, the BIP39 word list) are loaded by
absolute path, because R8 moves the classes to other packages. `e2e.sh` tests a minified build
(below).

Android Studio opens `android/` as a project.

**A node to talk to.** The app starts on the main network and finds its nodes from the seed
(§4). To use a local network (`./sqlchain.py local`, README.md) instead, choose *Custom* (on the
welcome screen or in the Network tab) and enter `10.0.2.2:8401`: node 1 of that network as the
emulator sees the development machine (`BuildConfig.DEFAULT_NODE`). All nodes are equal: any of them
serves the app. For a phone on the same Wi-Fi:
1. restart the nodes with `SQLCHAIN_API_HOST=0.0.0.0 ./sqlchain.py start --all`;
2. in the app, choose *Custom* with `<computer's IP>:8401`.

The app allows plain HTTP (`network_security_config.xml`) because v1 nodes have no TLS (T45). Use
HTTPS on public networks.

**Checked on an emulator** (Pixel 9, Android API 37) against three nodes with a miner and a
faucet (version 0.2.0):
- the welcome screen's *Custom* address, then *Create account using faucet*: new words, then the
  account funded by the faucet (1,000,000,000 credits);
- creating the inbox; *New chat* by account number, which opens the conversation;
- two messages to a Python client, which decrypted them, and its two replies, shown in the chat;
- the Network tab (node, latency, peers, faucet), the Contacts and Account tabs, light and dark
  themes.

Earlier (version 0.1.0, Android 12, a local network of the earlier design with a block producer
and a follower):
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
- activates a new key with a transfer, and with the faucet if the node runs one;
- creates an inbox and sends a message;
- finds the message through the free log hint;
- fetches, decrypts, checks and deletes it;
- sends credits to a key that is not a point of the curve;
- finds the network's other nodes.

**End-to-end tests on a device.** `android/e2e.sh` does it all on one emulator or phone:
1. starts a throwaway network (`tests/live_network.py`): three nodes on temporary clusters, a
   faucet, and a miner;
2. runs `LiveNodeTest` against it;
3. runs the app's `EndToEndTest` on the device, which reaches every node through `adb reverse`,
   twice: on the debug build, then on a minified one, built as staging and release are
   (`-Psqlchain.e2e.minified=true`: R8, not debuggable). A rule R8 is missing breaks the second.
   The test APK runs in the app's process and calls code R8 would remove from the app, so
   `app/e2e-rules.pro` keeps it, in that build only (still renamed): the core library, the app's
   stores, and the libraries the test runner and Compose's test rules share with the app (Kotlin,
   coroutines, AndroidX). The app's own code, BouncyCastle and the QR library are shrunk as in
   staging. `app/e2e-test-rules.pro` is for the test APK, which R8 renames to follow the app.

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
android/e2e.sh                # the Python tests' setup: SQLCHAIN_PG_BIN, and $PYTHON with the requirements
android/e2e.sh --app-only     # only the app's tests
ANDROID_SERIAL=emulator-5554 android/e2e.sh    # with more than one device connected
```

The tests run in their own builds of the app, `org.sqlchain.messenger.e2e` (build type `e2e`),
which the script installs and removes. A messenger installed on the device, and its key, are not
touched: each test starts by clearing the app's data, and refuses to run in any other build.

`EndToEndTest` uses the screens as a user does. Each test starts as a fresh install, and the
other side of a conversation is the core library, run inside the test:
- *Custom* address, *Create account using faucet*, the recovery words, the inbox, *New chat*,
  a message that the other account fetches and decrypts, and its reply, shown in the chat and in
  the chat list;
- restoring an account from its recovery words; sending credits to a key off the curve (accepted)
  and to a malformed one (refused);
- a second address entered while the app still searches the first.

Against another network whose node runs a faucet and has a miner (the test network, for
example):

```bash
android/e2e.sh --node http://<host>:2010
```

A run asks the faucet for three accounts, and the faucet serves 20 requests an hour to one
address. On a Pixel 9 emulator (API 37) the app's tests take about a minute and a half. There,
Espresso 3.6 fails: it calls `InputManager.getInstance()`, which that Android version no longer
has. The app uses Espresso 3.7, which works.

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
- **Sending credits** takes any address the chain takes: 33 bytes that start with 02 or 03, even
  if they are not a point of the curve (`Secp256k1.isAddress`, docs/ARCHITECTURE.md §3). A
  contact must be a point of the curve, because messages are encrypted for it.

## 4. Networks

The Network tab chooses where the app works:

| Choice | Nodes | Port |
|---|---|---|
| Main | found from the seed `sqlchain.darkzeros.mooo.com` | 2009 |
| Test | the same seed, test network port; its credits are worth nothing | 2010 |
| Custom | an address you enter: a host name or IP address, `:port` optional (2009) | any |

2009 and 2010 come from the project's hidden message: "will" and "win" are words 2009 and 2010 of
the BIP39 list (`sqlchaind/networks.py`).

**Finding nodes** (`NodeFinder` in `core/Networks.kt`): the app asks the seeds, the node it uses
and the nodes it found last time for `/status` and for the nodes they know (`GET /p2p/nodes`),
in parallel, up to 24 nodes. It keeps the nodes on the network's chain (the first `chain_id` it
saw on that network) and ranks them: the nodes within one block of the highest, by latency, then
the others by height. It uses the first. The search runs when the app starts without a node, every
10 minutes, after two failed refreshes in a row (it then moves to the best other node), and from
*Search* in the Network tab. A node on another chain is refused.

**One space per network.** Contacts, messages, cursors, the chain id and the nodes found are kept
per network (main, test, and each custom address), so switching networks does not mix them. The
key is the same on every network: the same words give the same address, and a different account
(or none) on each chain.

## 5. Using the app

The app has four tabs (Chats, Contacts, Network, Account) under a top bar with the network, a
status dot, the connection and the credits available. The connection reads *online* while the
node answers; when a check fails, or one is more than 10 s late, it reads *last connected 25 s
ago* (whole seconds, minutes, hours or days). The Network tab shows each node's block height, and
*Updates*: *as they happen* while the node tells the app what changes (§6), or how often the app
asks.

Amounts of credits are shown in the unit that keeps them short, with at most three significant
digits, rounded down: `950 cr`, `1.5 kcr`, `12.3 Mcr`, `1 Gcr` (k, M, G, T, P, E: powers of 1000).
Account shows the exact number below. **Available** is what a new transaction can use: the
credits, less the rent due (`spendable`), less what the account's transactions waiting for a
block will pay (fees and amounts; `GET /account` gives `pending` and `available`). The card also
shows the storage rent a day and how long the available credits pay it, in the largest unit with
one decimal (`1.5y`, `3.2mo`, `12.0d`, `5.5h`), at the chain's `block_rate_ms`. When the credits
run out, the chain deletes the account and its data.

1. **Activate.** A new key has no account. *Create account using faucet* (on the welcome screen,
   or in Chats and Account while the key has no account) creates the key, shows its words, then asks
   a node with a faucet (`POST /faucet`) for credits and waits for the block. Otherwise someone sends
   credits to the address, shown with its QR code in Account, from the app (Account → Send credits)
   or the wallet: `python -m sqlchaind wallet --api … --key-index 1 transfer <address> 1000000`.
2. **Create the inbox.** Account → *Create my inbox* runs `apps/messaging/inbox.sql` as one `exec`
   transaction. Others can then write to this account.
3. **Contacts.** *New chat* (Chats) or *+* (Contacts) adds a contact by account number or public
   key; from Chats, its conversation opens. The app looks the
   account up and warns if the contact has no inbox, or accepts contacts only. Each contact's menu:
   - *Allow* or *Block*: rows in the inbox's `contacts` table;
   - *Name and notes* (also in a conversation's menu);
   - *Remove*.
4. **Inbox mode.** *Anyone can write to me* switches the inbox between open and contacts-only
   (`inbox_config.open`).
5. **Your name and notes.** Tap the name in Account. Others do not see them.
6. **Contacts and notes on the chain.** The contacts (number, key, name, notes) and your name and
   notes are kept encrypted in a table of the account's own schema, so the recovery words bring
   them back on another phone. *Contacts and notes* in Account shows the state; tapping it reads
   the chain again. See below.
7. **Chat.** A message is encrypted to the recipient's ledger key and sent with
   `SELECT schema_<id>.send(…)`. Every bubble shows the time of the message. A sent one also shows
   a clock while sending, one tick once the node pooled it and its dry run delivered it (the
   recipient's app can show it already, §6), then two ticks once a block includes it; or *not
   sent* with the reason: no inbox, not allowed, quota, or credits. A received message read from
   the pool shows a small clock until its block. Bubbles no longer show the block number (`#n`).
   Sent messages are kept on the phone in clear text, because only the recipient can decrypt them
   on the chain.

### Contacts and notes on the chain

`Vault.kt` (format `SQLCHAIN/vault/v1`) keeps records in `vault(id bytea PRIMARY KEY, body bytea)`,
created in the account's schema by the first write:

```text
enc_key   = HKDF-SHA256(priv, salt = pub, info = "SQLCHAIN/vault/v1 enc", 32)
id_key    = HKDF-SHA256(priv, salt = pub, info = "SQLCHAIN/vault/v1 id", 32)
id        = HMAC-SHA256(id_key, name)[0..16]       name: "profile" or "contact:<account number>"
body      = 0x01 || nonce (12) || AES-256-GCM(enc_key, nonce, plaintext, aad = 0x01 || id) (+16 tag)
plaintext = uint16 length || content || zeros: bodies of 128, 256, … 16384 bytes
content   = UTF-8 JSON with "record": name, and "updated" (ms)
            profile:    "name", "notes"
            contact:42: "acc", "pub", "name", "notes"
```

Only the key reads the records or tells them apart. Other accounts cannot read the table (it is in
the account's schema); nodes, which hold the data, see how many records there are, their size
buckets, and when they change. A body cannot be moved to another id (the id is authenticated), but a
node can serve an older version or leave a record out.

The phone keeps its copy (`Storage.kt`) and writes each change through, in its own `exec`, without
holding up messages. It reads the records (a paid query) when it starts, after a restore, on
*Refresh*, and tries again every few minutes while changes wait (`VaultSync.kt`):

- the newer version of each record wins (`updated`), and the phone stores its newer ones;
- records only on the chain are added; records only on the phone are stored: the phone does not
  delete what a node leaves out (a node that is behind may not have them yet);
- a contact removed on the phone is deleted from the chain, and not brought back by a later read.

Whether a contact is allowed or blocked is not in its record: it is the inbox's `contacts` table.

With `genesis/test.json`'s prices: storing a contact costs about 1,700 credits (its SQL is about
730 bytes); the table and each record pay rent (10 credits per KiB per block): a contact's
256-byte record, about 550 bytes as text, costs about 5 credits a block, 46 kcr a day.

## 6. Receiving

While the app is on screen, and while it runs in the background (below), it keeps a connection
open to its node, `GET /events` (MESSAGING.md §3): the node says when a transaction that may be a
message to this account comes into its pool, and when a new block comes. Each event has the app
check at once (the steps below); a burst of them makes one check. Meanwhile it asks on its own once
a minute only. Without that connection (a node older than it, a lost connection: opened again after
1 s, doubling to a minute; a node without it is asked again after 10 minutes), it asks every 10
seconds (Account → Inbox → *Check for new messages*: 5 s, 10 s, 30 s, 1 minute or 5 minutes). Each
time it:

1. reads `/status` and its account (balance, rent);
2. reads the log since the last position (`GET /log?from_seq=…&kind=exec`, free) and looks for
   successful transactions that call its own `send()`. That is a hint only: a message sent through
   another account's function would not match. The app therefore also fetches every 5 minutes, on
   start, and on *Refresh*;
3. on a hint, fetches with a **paid query** served by the node it talks to: the rows after the last
   downloaded id, with each sender's ledger key;
4. decrypts every body. It shows a message only if the key inside matches the sending account
   (MESSAGING.md §2, check 3). Otherwise the message is marked *unreadable*, with the reason;
5. saves the messages on the phone, and only then moves its cursor (`lastInboxId`) past them: if
   the app stops in between, the next fetch downloads the rows again, and the app leaves out those
   it has (each message keeps its inbox id);
6. deletes the downloaded rows from the chain later, in the background, with one `exec`
   (`DELETE … WHERE id <= n`) for all those due: after the delay chosen in Account → Inbox →
   *Delete downloaded messages from the chain* (right after download, 1 hour, 1 day (the default),
   7 or 30 days, or never). Until then the rows pay storage rent, and restoring the recovery words
   on another phone downloads them again. The app deletes sooner when 40 rows from one sender are
   stored: the inbox refuses a sender with `max_pending` (50) stored messages;
7. reads the messages to it that wait in the pool for their block (`GET /mempool?full=true`, free;
   MESSAGING.md §3) and shows those a block would take and the inbox would accept, checked like the
   block will (signature, payload, sender key), marked with a small clock. A message shows about
   a second after it was sent (told by the node), or within one check, instead of after its block. When one leaves the pool, `GET /tx/{hash}`
   says where it went: in a block, its inbox row completes it (step 3, matched by sender and
   `sha256(body)`); failed or dropped, the app removes it. A node without `full` lists nothing,
   and messages come with their block as before.

**In the background, and notifications.** When the app leaves the screen it keeps running, so
that new messages are notified as they come (`MessageService`, `Notifier`):

- One state per process (`MessengerApp`): the screen and the service share the key, the messages
  and the sync. It outlives the app's screens: a notice (the bar at the bottom) shows once, taken
  as it shows, and one given while the app was away shows when it comes back.
- The connection to the node stays open, in a foreground service of type `remoteMessaging`:
  Android stops other background work within minutes, and shows such a service with a
  notification of its own, *Receiving messages*, on the quietest channel (*Connection to your
  node*: users can hide it in Android's settings).
- Off screen the app asks the node for a ping every 60 s instead of 15 s (`GET /events?ping=60`),
  checks on its own every 5 minutes at most, and makes no paid download without a hint from the
  log or an event: each line from the node wakes the phone's radio, each download costs credits.
  It listens again with the other ping as it comes on screen or leaves it.
- Each conversation with new incoming messages gets one notification (*Messages* channel), with its
  unread messages (the last 8) and the contact's name; on the lock screen only *New message*,
  unless the user lets Android show everything. Not for what the app shows: on screen, the chat
  list (its *Chats* badge counts them) or that conversation. Tapping one opens the conversation;
  reading it, on this phone, takes the notification away. A swiped notification does not come
  back for the same messages.
- On by default, it runs with a key and while notifications are on in the app (Account → Inbox →
  *Notifications*) and allowed by Android. Android 13 and later ask the user once, when the inbox
  exists; refused, the setting says so and opens Android's settings for the app. Without it, sync
  stops off screen, as before.
- Started when the app comes on screen, and after a reboot or an update of the app
  (`StartReceiver`). Android lets an app start such a service only from the foreground: one that
  Android stopped for good comes back when the app is opened.

A message needs a connection from the phone to its node: Doze, a battery saver or a lost network
delays it until the phone wakes or reconnects (§8 has push without a lasting connection).
`EndToEndTest.aNewUserGetsCreditsAndChats` closes the app, has the other side write, and checks the
notification within 30 s (the app checks every 5 minutes), its text, that tapping it opens the
conversation and takes it away, and that turning the setting off stops the service.

Version 0.3.0 deleted the rows as soon as it downloaded them, moved its cursor first, and showed
the messages only once a block included the delete. With blocks minutes apart, a message
downloaded by an app closed meanwhile was lost.

**Writes wait for a block.** The node pools an `exec` or `transfer` and answers at once with a dry
run (`{"status": "pending", "tx_hash", "dry_run"}`). The transaction takes effect when a block
includes it, built by any node of the network. `Wallet.waitFor(txHash)` polls `GET /tx/{hash}`
until then. A node keeps a pooled write until a block includes it or it becomes invalid
(`waitFor` then reports it *dropped*), so `waitFor` waits up to 30 minutes: blocks can be
minutes apart.

Every call to the node goes through one thread (`ChainThread`), so transactions take their
nonces in order. A write is signed and pooled there, and waits for its block elsewhere
(`ChainThread.included`), so the refresh goes on meanwhile. Version 0.3.0 waited on that thread
for creating the inbox, the inbox mode, allowing and blocking, transfers, deleting downloaded rows
and storing contacts: the refresh stopped, and with it the top bar and new messages, until the
block came.
- a message shows one tick while pooled, and two once its block arrives;
- deleting downloaded rows and storing contacts and notes run in the background;
- creating the inbox, the inbox mode, allowing and blocking accounts, and transfers show a busy
  bar until included.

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
| Deleting downloaded rows (all those due) | about 1030 |
| Keeping a 256-byte message on the chain | about 5 a block, 46 kcr a day |
| Reading the log, or the pool | free |
| Storing a contact or your notes | about 1700 |
| Reading the contacts and notes on the chain | about 140 |

## 7. Security notes

- Node operators see who writes to whom, when, and the size bucket of each message, but not the
  content (MESSAGING.md §1).
- The phone trusts its node for the account data and log it reads. A dishonest node can hide
  messages or show wrong balances. It cannot forge messages: those are authenticated by the
  sender's key inside the ciphertext, and by the transaction signature that the chain checks.
- The words are as safe as the phone's app sandbox. Locking them behind the screen lock or
  biometrics is still to do (§8).

## 8. Not done yet

- **Push without a lasting connection:** in the background the app keeps its own connection to
  its node (§6), with a notification Android requires, and Doze can delay it. A relay or
  UnifiedPush distributor holding `GET /events` for many phones, waking them with a push, would
  do without both.
- Keystore protection with user authentication; biometric unlock.
- Scanning QR codes (the app shows one but cannot read one yet); a checksummed address format (D6).
- Several devices for one account. The `lastInboxId` cursor and deletion assume a single reader. The
  contacts on the chain merge by time, but a contact removed on one phone comes back from another
  phone that still has it.
- Attachments and read receipts (message kinds other than text); groups; forward secrecy
  (MESSAGING.md §5).
