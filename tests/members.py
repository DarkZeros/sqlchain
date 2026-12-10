"""Mock users of the messaging kits v1.1 (apps/messaging): each holds a key and a wallet and does
what a client does, with the reference code (sqlchaind/rooms.py, sqlchaind/sharing.py). Every
`exec` is mined in its own block (conftest.Wallet)."""

from __future__ import annotations

from conftest import Wallet
from sqlchaind import rooms as R
from sqlchaind import sharing as S
from sqlchaind.keys import Key


def ok(r: dict) -> list:
    assert r["status"] == "ok", r
    return r["result"]["rows"]


class Member:
    def __init__(self, node, key: Key, name: str = ""):
        self.node, self.key, self.name = node, key, name
        self.w = Wallet(node, key)
        self.clock = 1_765_000_000_000

    def __repr__(self) -> str:
        return f"<{self.name} {self.acc}>"

    @property
    def acc(self) -> int:
        if self.w.acc_id is None:                 # funded after the wallet was made
            self.w.acc_id = self.node.account(self.key)["id"]
        return self.w.acc_id

    @property
    def pub(self) -> bytes:
        return self.key.pub

    # transactions --------------------------------------------------------------------------

    def exec(self, sql: str) -> dict:
        self.acc
        return self.w.exec(sql)

    def query(self, sql: str) -> dict:
        self.acc
        return self.w.query(sql)

    def read_only(self, sql: str) -> list | None:
        """As the app reads others' tables: a free read when the node allows them (as nobody),
        otherwise a paid query. None if it fails."""
        from conftest import ChainError
        if self.node.q1("SELECT sqlchain.node_setting('free_reads', 'off')") == "on":
            try:
                return self.node.call("free_read", sql)["rows"]
            except ChainError:
                return None
        r = self.query(sql)
        return r["result"]["rows"] if r["status"] == "ok" else None

    def must(self, sql: str) -> list:
        return ok(self.exec(sql))

    def rows(self, sql: str) -> list:
        return ok(self.query(sql))

    def refused(self, sql: str, match: str, query: bool = False) -> str:
        r = self.query(sql) if query else self.exec(sql)
        assert r["status"] == "error", f"{sql[:200]!r} should fail but returned {r}"
        assert match in r["error"], r["error"]
        return r["error"]

    def install(self, *kits: str) -> None:
        for k in kits:
            self.must(R.kit_sql(k))

    def now_ms(self) -> int:
        self.clock += 1000
        return self.clock

    # rooms ----------------------------------------------------------------------------------

    def state(self, owner: int, room: int) -> dict:
        return self.rows(R.state_sql(owner, room))[0][0]

    def keys(self, owner: int, room: int, state: dict | None = None) -> dict[int, bytes]:
        return R.keys_from_state(self.key, self.acc, owner, room, state or self.state(owner, room))

    def create_room(self, kind: str, *others: "Member", name: str | None = None,
                    keep_blocks: int | None = None) -> int:
        room, key = R.new_id(), R.new_room_key()
        wraps = {m.acc: R.wrap_key(m.pub, self.acc, room, 1, m.acc, key) for m in (self, *others)}
        meta = R.seal_meta(key, self.acc, room, 1, {"name": name}) if name else None
        self.must(R.create_sql(room, kind, wraps, meta, keep_blocks))
        return room

    def _new_key(self, owner: int, room: int, state: dict, pubs: dict[int, bytes]):
        """A new epoch's key for `pubs` (account → key), and the room's name encrypted again."""
        epoch = state["epoch"] + 1
        key = R.new_room_key()
        wraps = {a: R.wrap_key(p, owner, room, epoch, a, key) for a, p in pubs.items()}
        meta = None
        if state.get("meta"):
            old = R.open_meta(self.keys(owner, room, state), owner, room, bytes.fromhex(state["meta"]))
            meta = R.seal_meta(key, owner, room, epoch, old)
        return epoch, wraps, meta

    @staticmethod
    def _pubs(state: dict) -> dict[int, bytes]:
        return {m["acc"]: bytes.fromhex(m["pub"]) for m in state["members"] if m.get("pub")}

    def add(self, owner: int, room: int, member: "Member", role: str = "member") -> dict:
        st = self.state(owner, room)
        pubs = self._pubs(st) | {member.acc: member.pub}
        epoch, wraps, meta = self._new_key(owner, room, st, pubs)
        return self.exec(R.add_sql(owner, room, member.acc, role, epoch, wraps, meta))

    def remove(self, owner: int, room: int, member: "Member") -> dict:
        st = self.state(owner, room)
        pubs = {a: p for a, p in self._pubs(st).items() if a != member.acc}
        epoch, wraps, meta = self._new_key(owner, room, st, pubs)
        return self.exec(R.remove_sql(owner, room, member.acc, epoch, wraps, meta))

    def rekey(self, owner: int, room: int) -> dict:
        st = self.state(owner, room)
        epoch, wraps, meta = self._new_key(owner, room, st, self._pubs(st))
        return self.exec(R.rekey_sql(owner, room, epoch, wraps, meta))

    def leave(self, owner: int, room: int) -> dict:
        return self.exec(R.leave_sql(owner, room))

    def seal(self, owner: int, room: int, post: int, text: str, kind: int = R.KIND_TEXT,
             state: dict | None = None) -> bytes:
        st = state or self.state(owner, room)
        keys = self.keys(owner, room, st)
        return R.seal_post(keys[st["epoch"]], owner, room, st["epoch"], self.acc, post, text, self.now_ms(), kind)

    def post(self, owner: int, room: int, text: str, kind: int = R.KIND_TEXT) -> tuple[int, dict]:
        """Write a post and point the room to it, as one transaction. Returns (post id, result)."""
        pid = R.new_id()
        body = self.seal(owner, room, pid, text, kind)
        return pid, self.exec(R.post_sql(owner, room, pid, body))

    def say(self, owner: int, room: int, text: str) -> int:
        pid, r = self.post(owner, room, text)
        ok(r)
        return pid

    def bodies(self, owner: int, room: int, pointers) -> dict[tuple[int, int], bytes]:
        """As a client reads them: one query for all authors; if an author's table makes it fail,
        one query per author, and the posts of a table that fails read as deleted."""
        def get(ps):
            sql = R.bodies_sql(owner, room, ps)
            if not sql:
                return {}
            rows = self.read_only(sql)
            if rows is None:
                return None
            return {(a, i): bytes.fromhex(b[2:]) for a, i, b in rows
                    if isinstance(b, str) and b.startswith("\\x") and isinstance(i, int)}
        got = get(pointers)
        if got is None:
            got = {}
            for author in sorted({a for a, _ in pointers}):
                got |= get([(a, p) for a, p in pointers if a == author]) or {}
        return got

    def read(self, owner: int, room: int, after: int = 0) -> list[R.Entry]:
        st = self.state(owner, room)
        rows = self.rows(R.read_sql(owner, room, after))
        bodies = self.bodies(owner, room, [(r[1], r[2]) for r in rows if r[5]])
        return R.entries(self.keys(owner, room, st), owner, room, rows, bodies)

    def history(self, owner: int, room: int) -> list[tuple[str, str]]:
        """(author name or id, text or status) of each entry, oldest first."""
        return [(e.author, e.message.text if e.message else e.status) for e in self.read(owner, room)]

    def my_rooms(self, *owners: "Member") -> list:
        return self.rows(R.my_rooms_sql(o.acc for o in owners))

    # profile and data --------------------------------------------------------------------------

    def profile_rows(self, owner: "Member"):
        rows, keys = {}, {}
        for t, level, epoch, blob in self.rows(S.profile_read_sql(owner.acc)):
            b = bytes.fromhex(blob[2:])
            if t == "p":
                rows[level] = (epoch, b)
            else:
                keys[b[:16]] = b[16:]
        return rows, keys

    def profile_of(self, owner: "Member") -> dict:
        rows, keys = self.profile_rows(owner)
        return S.read_profile(self.key, owner.pub, owner.acc, rows, keys)

    def items_of(self, owner: "Member") -> list[S.Item]:
        items, shares = [], {}
        for t, i, version, blob in self.rows(S.items_read_sql(owner.acc)):
            if t == "i":
                items.append((bytes.fromhex(i[2:]), version, bytes.fromhex(blob[2:])))
            else:
                shares[bytes.fromhex(i[2:])] = bytes.fromhex(blob[2:])
        return S.shared_with_me(self.key, owner.pub, owner.acc, items, shares)
