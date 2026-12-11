# Messaging on SQLChain, version 1.1

Chats, profiles and shared documents between accounts, built only from chain features: tables in the
accounts' own schemas, `SECURITY DEFINER` functions that check who calls them
(`sqlchain.caller()`, ARCHITECTURE.md §3), signed transactions, and end-to-end encryption. This is
the protocol the Android app ([ANDROID.md](ANDROID.md)) implements. Version 1.1 replaces version 1
(one inbox per account, one encrypted copy per message) and is not compatible with it.

An account installs only what it uses, each kit once, as an `exec` transaction (the app has a
button for each):

| Kit | For | Who installs it | Storage | Fee to install |
|---|---|---|---|---|
| [`inbox.sql`](../apps/messaging/inbox.sql) | requests: contact requests and invitations (§1, §2) | whoever wants to be found | 3.6 KB | ~5,600 |
| [`posts.sql`](../apps/messaging/posts.sql) | the messages an account writes, in any room (§3) | whoever writes in chats | 0.5 KB | ~2,800 |
| [`rooms.sql`](../apps/messaging/rooms.sql) | chats and shared documents it creates (§3, §5) | whoever creates them | 15.7 KB | ~21,600 |
| [`profile.sql`](../apps/messaging/profile.sql) | its profile, public and for chosen contacts (§4) | whoever shows one | 1 KB | ~2,800 |
| [`data.sql`](../apps/messaging/data.sql) | documents (text, pictures, files) and links, shared read-only (§5) | whoever keeps them | 1 KB | ~2,800 |

Storage pays rent every block (10 credits per KiB per block on the main and test networks), from
the account that owns it. A message costs its writer a fee (~1,800 credits for a short one) and
316 bytes of storage while it keeps it; the room's owner keeps a 72-byte pointer.

References: [`sqlchaind/messaging.py`](../sqlchaind/messaging.py) (requests),
[`sqlchaind/rooms.py`](../sqlchaind/rooms.py) (rooms and posts),
[`sqlchaind/sharing.py`](../sqlchaind/sharing.py) (profiles and data),
[`sqlchaind/document.py`](../sqlchaind/document.py) (documents), and the vectors
`tests/vectors/messaging_v1.json` (requests) and `tests/vectors/messaging_v1_1.json` (the rest).

Tests, with mock users (`tests/members.py`): `test_06_messaging.py` (the inbox),
`test_13_rooms.py` (chats), `test_14_attacks.py` (trying to read, forge, escalate and break),
`test_15_sharing.py` (profiles, data, documents, requests), `test_07_message_crypto.py` and
`test_16_message_crypto_v1_1.py` (formats and vectors), and in `test_05_daemons.py` the pool and
live updates.

## 1. Requests: the inbox kit

The inbox is the way in for accounts that share no room yet: a contact request, or an invitation
to a room. Conversations happen in rooms (§3). An account that wants to be found runs `inbox.sql`
once, which creates in its schema `schema_<id>`:

| Object | Who can use it | Purpose |
|---|---|---|
| `inbox(id, sender, height, sent_at, body)` | owner only | requests received: `sender` is an account id, `body` the ciphertext (§2) |
| `contacts(acc_id, allowed)` | owner only | accounts explicitly allowed (`true`) or blocked (`false`) |
| `inbox_config(open, max_body_bytes, max_pending, max_total)` | owner only | open to everyone or contacts only (default open); body size limit (4096); stored requests per sender (10) and in all (100) |
| `send(body bytea) → id` | everyone | deliver a request: the only way to write to the inbox |
| `inbox_info() → (version, open, max_body_bytes)` | everyone, free reads included | does this account have an inbox (version `'1.1'`), and may I write to it? |

| Who | What | Transaction | SQL |
|---|---|---|---|
| anyone | check the inbox | free read or `query` | `SELECT * FROM schema_<acc>.inbox_info()` |
| sender | send | `exec` | `SELECT schema_<acc>.send('\x<body>'::bytea)` |
| owner | read new requests | `query` | `SELECT i.id, i.sender, l.pub, i.height, i.sent_at, i.body FROM inbox i LEFT JOIN sqlchain.ledger l ON l.id = i.sender WHERE i.id > $last ORDER BY i.id` |
| owner | delete what it has | `exec` | `DELETE FROM inbox WHERE id <= $n` |
| owner | contacts only | `exec` | `UPDATE inbox_config SET open = false; INSERT INTO contacts VALUES (7, true)` |
| owner | block an account | `exec` | `INSERT INTO contacts VALUES (9, false) ON CONFLICT (acc_id) DO UPDATE SET allowed = false` |

**What the chain guarantees**

- **The sender is whoever's code sends.** `send()` records `sqlchain.caller()`: the account that
  signed, when its transaction calls `send()`, or the account whose function calls it. A function
  that someone calls cannot send in that someone's name (`test_sender_is_the_caller`,
  `test_a_recipient_cannot_send_requests_in_the_senders_name`).
- **Other accounts cannot read, change or delete the inbox.** There are no grants on the tables,
  and free reads cannot see them either.
- **Code runs as its owner.** `send()` runs as the inbox owner, and so do any triggers the owner
  adds (`test_owner_triggers_run_as_the_owner`).
- **Spam costs the spammer.** Every `send` is a paid transaction, and a failed one still pays.
  Contacts-only mode, blocking, the size limit and the quotas limit the rest; the total quota
  caps the owner's rent.

**What it does not hide.** Node operators can read every table, and the log is public: a
request's sender, recipient, time and size are visible, only the body is private.

## 2. Request format `SQLCHAIN/msg/v1`

ECIES over secp256k1 (the curve of account keys), with HKDF-SHA256 and AES-256-GCM. All
integers are big-endian. Version 1's, with `kind` 3 added.

```text
body       = 0x01 ‖ ephemeral_pub (33) ‖ nonce (12) ‖ ciphertext ‖ tag (16)
shared     = x coordinate of ephemeral_priv · recipient_pub                      (32 bytes)
key        = HKDF-SHA256(ikm = shared, salt = ephemeral_pub ‖ recipient_pub,
                         info = "SQLCHAIN/msg/v1", length = 32)
aad        = 0x01 ‖ ephemeral_pub ‖ recipient_pub
plaintext  = sender_pub (33) ‖ int8 sent_ms ‖ kind (1) ‖ uint16 length ‖ content ‖ zero padding
```

- `kind` 1: a contact request, UTF-8 text. `kind` 2: an invitation to a chat, `int8 owner ‖ int8
  room ‖ UTF-8 note`: the room (owner account, room id, §3) the sender added the recipient to.
  `kind` 3: the same, to a document (a room of kind `doc`, §5), so that the app can say so before
  it reads the room. The room's own kind decides what it is.
- **Padding:** the body is exactly 256, 512, 1024, 2048 or 4096 bytes, the smallest that fits;
  content is at most 3990 bytes.

**Receiving.** For each row: check size and version, decrypt with the account key, check the
padding, and **check that `sender_pub` equals the ledger key of the row's `sender` account**
(`l.pub`): otherwise it is a copy of another account's request, and is dropped. An invitation is
only a hint: the app checks it with `room_state` (§3), which fails unless the recipient is in
the room (`test_contact_requests_and_invitations`).

## 3. Chats: posts and rooms

A room is (owner account, room id). The **messages stay in their writers' accounts**: each
writer keeps its own posts in one table, `posts`, for all its rooms, and pays their rent. The
**room** is kept by its owner (`rooms.sql`): who is in it, their roles, their copies of the room
key, and the history, a list of pointers (author, post id) to the writers' posts. A message whose
writer deleted it, or whose writer's account is gone, reads as *deleted*. Nothing is shared
ownership: every table has one owner.

A direct chat is a room of kind `direct` with two members, for good; a group is a room of kind
`group`; a shared document is a room of kind `doc` (§5).

### 3.1 Tables and functions

`posts.sql`, in each writer's schema:

| Object | Who can use it | Purpose |
|---|---|---|
| `posts(id, owner, room, at, body)` | everyone reads (ciphertext); the writer writes | the writer's posts: `id` chosen by the writer (random, > 0), the room (`owner`, `room`), `body` (§3.3, at most 32 KiB) |

`rooms.sql`, in the owner's schema; the tables are the owner's only, the functions for everyone
(each checks who calls, with `sqlchain.caller()`):

| Function | Who | What |
|---|---|---|
| `my_rooms()` | anyone | the rooms here that the caller is a member of |
| `room_state(room) → jsonb` | members | kind, epoch, settings, members (with their ledger keys) and the caller's copies of the room keys |
| `room_read(room, after, limit)` | members | pointers (seq, author, post, height, at) after position `after`, and after the caller joined |
| `room_post(room, post) → seq` | members | add a pointer to the caller's post `post` |
| `room_leave(room)` | members but the owner | leave; the room needs a new key before the next post |
| `room_add(room, acc, role, epoch, accs, wraps, meta)` | admins | add a member (`admin`: only the owner), with a new key for all |
| `room_remove(room, acc, epoch, accs, wraps, meta)` | admins | remove a member (admins: only members), with a new key for those who stay |
| `room_rekey(room, epoch, accs, wraps, meta)` | admins | a new key, for exactly the members |
| `room_set(room, keep_blocks, max_posts, meta)` | admins | how long pointers are kept (NULL: always), stored posts per member (1000), name |
| `room_create(room, kind, accs, wraps, meta, keep_blocks)` | the owner | a room with an id it chose (random, > 0) and its first members |
| `room_role(room, acc, role)` | the owner | make a member an admin or an admin a member |
| `room_delete(room)` | the owner | delete the room: its pointers, keys and members |

The owner is the room's first admin. Admins add people; members do not. A direct room has its
two members only.

### 3.2 Operations

| Who | What | Transaction | SQL (`rooms.py` builds it) |
|---|---|---|---|
| writer | post | `exec` | `INSERT INTO posts (id, owner, room, body) VALUES (<id>, <owner>, <room>, '\x<body>'); SELECT schema_<owner>.room_post(<room>, <id>)` |
| writer | edit its post | `exec` | `UPDATE posts SET body = '\x<body>' WHERE id = <id>` |
| writer | delete its posts | `exec` | `DELETE FROM posts WHERE id IN (…)` |
| writer | clean up a room that is gone, or that it left | `exec` | `DELETE FROM posts WHERE owner = <owner> AND room = <room>` |
| member | read pointers | `query` | `SELECT … FROM schema_<owner>.room_read(<room>, <after>, 200)` (`read_sql`) |
| member | read bodies | free read or `query` | `SELECT <a> AS author, id, body FROM schema_<a>.posts WHERE owner = … AND room = … AND id IN (…) UNION ALL …` (`bodies_sql`) |

The post and its pointer go in one transaction: the post exactly as above, nothing else, so
that others can show it from the pool before its block (§6).

### 3.3 Formats

Every member holds the room key of each epoch since it joined, encrypted to its account key:

```text
wrapped   = 0x11 ‖ ephemeral_pub (33) ‖ nonce (12) ‖ AES-256-GCM(k, room_key (32), aad)       (94)
k         = HKDF-SHA256(ikm = x of ECDH(ephemeral, member_pub), salt = ephemeral_pub ‖ member_pub,
                        info = "SQLCHAIN/roomkey/v1.1", length = 32)
aad       = "SQLCHAIN/roomkey/v1.1" ‖ int8 owner ‖ int8 room ‖ uint32 epoch ‖ int8 member
```

A post, as its writer stores it:

```text
body      = 0x11 ‖ uint32 epoch ‖ nonce (12) ‖ AES-256-GCM(room_key[epoch], plaintext, aad)
aad       = "SQLCHAIN/post/v1.1" ‖ int8 owner ‖ int8 room ‖ uint32 epoch ‖ int8 author ‖ int8 post
plaintext = kind (1) ‖ int8 sent_ms ‖ uint32 length ‖ content ‖ zero padding
```

- The body is exactly 256, 512, 1 Ki, 2 Ki, 4 Ki, 8 Ki, 16 Ki or 30 KiB, the smallest that fits
  (46 bytes of overhead).
- `kind` 1: text (UTF-8); 2: a document version, whose content is a document (§5); 0: the room's
  metadata.
- `author` is the account whose table holds the body and `post` its id there: a body copied to
  another room, another row or another account's table does not open.
- The room's name is kept in `rooms.meta`: a post of author 0, id 0, kind 0, with JSON content
  (`{"name": …}`), sealed again with each new key.

### 3.4 Reading a room

1. `room_state` gives the caller's key copies; unwrap them.
2. `room_read` gives the pointers, and whether each author still has a posts table.
3. The bodies come from the authors' tables in one read, a free read when the node allows them
   (as nobody: `caller()` is NULL there), otherwise a paid query. A read only reads: a hostile
   table can make it fail, or slow, never act. If it fails, read each author on its own: the
   posts of an author whose table fails read as deleted.
4. Open each body as (owner, room, author, post). A body that is not there was deleted; one that
   does not open is *unreadable* (a member's table that lies, or a body copied from elsewhere).

### 3.5 Keys, members and deletion

- Every change of members gives the room a new key (a new epoch), with one copy for **exactly**
  the members: `room_put_keys` refuses a set that leaves one out or adds one. Only each member can
  check its own copy.
- A member who joins reads from its joining position; one who leaves or is removed cannot read
  what follows, nor post.
- When a member leaves, nobody posts until an admin gives the room a new key (the apps of
  admins do it when they see `rekey_needed`). Only admins make keys: a member could give the
  others copies that do not open, and nothing on the chain could tell.
- **Deleting is for storage.** A writer deletes its posts (they read as deleted); the room's
  `keep_blocks` drops old pointers; an account whose rent ran out is deleted with its posts.
- **Deleting a room** deletes its pointers, keys and members. The posts stay in their writers'
  tables: only their writers can change those. Each writer's app deletes its posts of a room
  that is gone with one statement (§3.2), when it notices (`room_state` fails as not a member).
  The owner's transaction could not do it safely: deleting rows of its members' tables would need
  their privileges, or run their code in its transaction, where any of them could make it fail
  (`test_owner_deletes_a_room_and_writers_clean_their_tables`).

### 3.6 What the chain guarantees

- **Only members read a room**: non-members are refused by `room_state` and `room_read`, the room
  tables have no grants, and the posts are ciphertext whose keys only the members' copies hold
  (`test_outsiders_read_nothing_of_a_room`).
- **Nobody writes another's tables** (`test_nobody_writes_to_others_tables`); **roles hold**
  (`test_members_and_admins_keep_to_their_roles`); **keys go to exactly the members**
  (`test_new_keys_are_for_exactly_the_members`).
- **Messages cannot be forged or moved**: a pointer's author is whoever's code called
  `room_post`, and its body is read from that author's own table
  (`test_messages_cannot_be_forged_or_moved`).
- **A bad posts table spoils only its owner's posts** (a view, other types, a policy that fails,
  a table that is gone, thousands of copies: `test_a_bad_posts_table_spoils_only_its_owners_posts`).
- **A room's code cannot act for the members who post in it**: `room_post` of a hostile owner runs
  when members post, but third parties see its owner as the caller, not the member
  (`test_a_room_owner_cannot_act_as_the_members_who_post_in_its_room`).
- **Limits hold**: body size, posts per member, members per room, metadata size.

**What it does not hide or prevent.** The log is public: who posts in which room, when and how
much. The owner keeps the room's history, so it can drop or reorder pointers (not forge posts:
pointers to bodies that are not the author's read as deleted or unreadable). Members can keep
what they read. There is no forward secrecy within an epoch.

## 4. Profile

Three levels: **public** (level 0, in clear), **contacts** (level 1, encrypted for the contacts the
owner chooses), and **private** (only the owner: in the app's vault, never on the chain).
`profile.sql` creates two tables that only the owner writes and everyone reads:

| Table | Purpose |
|---|---|
| `profile(level, epoch, body)` | level 0: UTF-8 JSON; level 1: encrypted with the key of `epoch` |
| `profile_keys(lookup, epoch, wrapped)` | the level-1 key, one copy per contact |

```text
s           = x of ECDH(owner_priv, reader_pub) = x of ECDH(reader_priv, owner_pub)
lookup_key ‖ wrap_key = HKDF-SHA256(ikm = s, salt = owner_pub ‖ reader_pub, info = "SQLCHAIN/profile/v1.1 share", 64)
key[e]      = HKDF-SHA256(ikm = owner_priv, salt = owner_pub, info = "SQLCHAIN/profile/v1.1 key" ‖ uint32 e, 32)
lookup      = HMAC-SHA256(lookup_key, uint32 e)[:16]
wrapped     = nonce (12) ‖ AES-256-GCM(wrap_key, key[e], aad = lookup)                        (60)
level 1     = 0x11 ‖ nonce (12) ‖ AES-256-GCM(key[e], uint32 length ‖ JSON ‖ zero padding,
                                              aad = "SQLCHAIN/profile/v1.1" ‖ int8 owner ‖ uint32 e)
```

A row's lookup is computed from what only the owner and that contact share, so the table does not
say who the contacts are, only how many. To stop sharing with someone, the owner writes the
profile again with a new epoch for those who stay: what was read stays read, what follows is not
(`test_a_contact_left_out_of_a_new_epoch_reads_only_the_public_level`).

## 5. Data: documents and links

A **document** is text, a picture or any file, in one format, both in a data item and in each
version of a document several accounts edit:

```text
document = uint16 n ‖ header (n bytes) ‖ data
header   = UTF-8 JSON object, keys sorted, no spaces: {"type": MIME type, "name": file name, …}
```

`type` says what the data is; `name`, when there is one, is the file's name. Text is `text/plain`
in UTF-8: a note is a document of text. A reader shows what it can (text, pictures) and offers to
save the rest as a file. The whole document fits in one row: at most 30,687 bytes in an item
(30 KiB less the body's 33 bytes of overhead), 30,674 in a post (46). A picture is shrunk to fit
before it is written; a larger file stays elsewhere, as a link (`test_16`:
`test_a_document_is_its_header_then_its_data`, `test_15`: `test_a_picture_or_file_of_up_to_30_kib_is_one_row`).

`data.sql` creates `items(id, version, body)` and `item_shares(lookup, wrapped)`, written by the
owner, read by everyone (ciphertext). Each item version has its own key, derived from the owner's
key, and is shared with chosen accounts the same way as the profile (`info` "SQLCHAIN/data/v1.1
share", lookups over `id ‖ uint32 version`). Its content is a document whose header also holds the
item's own fields:

- `{"kind": "doc", "title", "updated", "type", "name"}` and the data: a document;
- `{"kind": "link", "title", "updated", "url"}` and no data: the address of something kept
  elsewhere (a large file, with its key if it is encrypted there).

A new version stops the old key; deleting an item deletes its copies
(`test_items_are_shared_with_chosen_accounts`).

**Documents that several accounts edit** are rooms of kind `doc`: each edit is a post of kind 2 by
its writer, holding the whole document (header `{"type", "name"}` and its data: a text, a CSV, a
picture); the latest is the document. The owner chooses who edits, as in any room
(`test_a_document_is_a_room_of_its_editors`).

## 6. Messages before their block

A transaction writes only when a block includes it, and blocks can be minutes apart. Every node
has it much sooner: it is pooled where it was sent, and nodes gossip their pools every half
second. The pool holds the signed transaction, so a recipient can check it the way its block will,
and show it at once, marked *not in a block yet*.

`GET /mempool?full=true&kind=exec&contains=…` lists those transactions with the sending account's
key (`pub`) and `ready` (whether a block built now would take it).

- **Requests:** `contains=schema_<acc>.send(`. Keep an entry only if it is `ready`, its payload
  is exactly `SELECT schema_<acc>.send('\x<body>'::bytea)`, its signature verifies with `pub`,
  and the body opens with `sender_pub` equal to `pub` (`messaging.pooled_messages`).
- **Posts:** `contains=SELECT schema_<owner>.room_post(<room>, ` (`rooms.pool_filter`). Keep an
  entry only if it is `ready`, its payload is exactly the post of §3.2 for this room, its signer
  is a member and signed with the key `room_state` gives for it (not the entry's `pub`), and the
  body opens as that member's post at that id (`rooms.pooled_posts`).

Such a message may still be refused or dropped: the block's own checks (a member removed, a
quota) apply then. When the transaction leaves the pool, `GET /tx/{hash}` says where it went; the
app then shows the block's version or removes the message.

The node that serves these reads is trusted for them, as for every read, until a block settles
them: a client that does not trust its node asks another.

## 7. Told as it comes

`GET /events` keeps a connection open (Server-Sent Events) on which the node says what changed,
not what it contains; the app then reads as above, with the same checks.

- `pool`: a pooled transaction whose payload names one of the places the app follows: `contains`
  up to 64 times (its inbox's `send(`, each room's `room_post(`).
- `rows`: a block imported by the node wrote to tables the app follows: `tables`, up to 256
  `schema_<id>.<table>` separated by commas (`room_log` of each room's owner, `posts` of its
  members, `profile` and `items` of its contacts, its own `inbox`). The node records, for each
  block, the account tables it wrote to (`node.block_tables`, the last 1000 blocks).
- `block`: a new tip.

`ping` sets how often the node sends a keep-alive line (5 to 300 s, default 15); a phone in the
background asks for 60 (ANDROID.md §6). Tests: `test_events_*` in `tests/test_05_daemons.py`.

## 8. Test vectors

`tests/vectors/messaging_v1.json` (requests, §2) and `tests/vectors/messaging_v1_1.json`: room key
copies, posts (text, empty, non-ASCII, a document of text and one of a file, room metadata, the
second size, the largest), profiles, data items (a text, a link, a picture: `header_hex` and
`data_hex` make the document `content_hex`), the post payload and an invitation's content. Each
gives the inputs (keys, nonces, ids, `content_hex`: the exact bytes sealed) and the exact output;
an implementation must
reproduce every output and open it back. `python tests/test_16_message_crypto_v1_1.py` regenerates
the file, and the test suite checks that it is current.

## 9. Later

- Forward secrecy: prekeys published in a table in the account's schema, as in X3DH.
- Hiding who writes to whom: a shared mailbox and trial decryption.
- Documents edited by parts (rows of a CSV) rather than whole versions.
- Push without a lasting connection from each phone (ANDROID.md §8).
