"""Copies of the node's database, to undo blocks (NETWORK.md §5).

A node keeps two databases of its chain in its PostgreSQL cluster:
- the live database (`sqlchain`): the state after the tip of the chain it follows. The daemons
  use it.
- the final checkpoint (`sqlchain_final`): the state after block `final_height`, kept
  `confirmations` blocks behind the tip. Only the consensus engine (consensus.py) uses it.

Blocks cannot be undone in place: they run arbitrary SQL. To switch to a branch that forks after
the checkpoint, the engine copies it (CREATE DATABASE … TEMPLATE), imports into the copy the live
chain's blocks up to the fork and then the branch, and swaps the copy in for the live database.
The node's own tables (node.*: settings, pool, peers, block store, templates) are carried over at
the last moment. A fork below the checkpoint rebuilds the checkpoint from genesis first.

All of this needs a superuser connection (`--admin-db`, any database of the cluster).
"""

from __future__ import annotations

import logging
import time
from pathlib import Path

import psycopg
from psycopg import sql
from psycopg.conninfo import conninfo_to_dict, make_conninfo

log = logging.getLogger("sqlchaind.checkpoint")

SCHEMA_DIR = Path(__file__).resolve().parent.parent / "db"
NODE_TABLES = ("settings", "mempool", "peers", "block_store", "templates")


def database_of(dsn: str) -> str:
    return conninfo_to_dict(dsn).get("dbname") or "sqlchain"


class Databases:
    """The live database and its copies, in one cluster."""

    def __init__(self, admin_dsn: str, live: str = "sqlchain", schema_dir: Path = SCHEMA_DIR):
        self.admin_dsn, self.live, self.schema_dir = admin_dsn, live, schema_dir
        self.final, self.next, self.old = f"{live}_final", f"{live}_next", f"{live}_old"

    # connections -----------------------------------------------------------------------------

    def dsn(self, db: str) -> str:
        return make_conninfo(self.admin_dsn, dbname=db)

    def connect(self, db: str) -> psycopg.Connection:
        """A superuser connection to `db`."""
        return psycopg.connect(self.dsn(db), autocommit=True)

    def admin(self) -> psycopg.Connection:
        """A superuser connection to the maintenance database (`postgres`), for CREATE, DROP
        and RENAME DATABASE, which cannot run in the database they change."""
        return psycopg.connect(self.dsn("postgres"), autocommit=True)

    # databases -------------------------------------------------------------------------------

    def exists(self, db: str) -> bool:
        with self.admin() as a:
            return a.execute("SELECT 1 FROM pg_database WHERE datname = %s", [db]).fetchone() is not None

    def drop(self, db: str) -> None:
        with self.admin() as a:
            a.execute(sql.SQL("DROP DATABASE IF EXISTS {} WITH (FORCE)").format(sql.Identifier(db)))

    def rename(self, a_conn: psycopg.Connection, old: str, new: str) -> None:
        a_conn.execute(sql.SQL("ALTER DATABASE {} RENAME TO {}").format(sql.Identifier(old), sql.Identifier(new)))

    def create(self, db: str, genesis_doc: dict) -> None:
        """A new database of the chain at block 0: the schema files, then the genesis."""
        self.drop(db)
        with self.admin() as a:
            a.execute(sql.SQL("CREATE DATABASE {}").format(sql.Identifier(db)))
        with psycopg.connect(self.dsn(db)) as c:            # one transaction
            for f in sorted(self.schema_dir.glob("*.sql")):
                c.execute(f.read_text())
            c.execute("SELECT sqlchain.init_genesis(%s)", [psycopg.types.json.Jsonb(genesis_doc)])
        log.info("created %s at genesis", db)

    def clone(self, src: str, dst: str) -> None:
        """dst = a copy of src. Nobody may be connected to src."""
        self.drop(dst)
        with self.admin() as a:
            a.execute(sql.SQL("CREATE DATABASE {} TEMPLATE {}").format(sql.Identifier(dst), sql.Identifier(src)))
        with self.connect(dst) as c:                        # not copied by CREATE DATABASE
            c.execute("SELECT sqlchain.apply_database_settings()")

    def replace(self, db: str, by: str) -> None:
        """Drop db and rename `by` to it (for the checkpoint, which only this process uses)."""
        self.drop(db)
        with self.admin() as a:
            self.rename(a, by, db)

    def recover(self) -> None:
        """Finish or undo a swap that a crash interrupted."""
        with self.admin() as a:
            names = {r[0] for r in a.execute("SELECT datname FROM pg_database").fetchall()}
            if self.live not in names and self.next in names:
                log.warning("finishing an interrupted swap: %s becomes %s", self.next, self.live)
                self.rename(a, self.next, self.live)
                names.add(self.live)
            if self.live in names:
                a.execute(sql.SQL("ALTER DATABASE {} WITH ALLOW_CONNECTIONS true").format(sql.Identifier(self.live)))
        for db in (self.next, self.old, f"{self.final}_new"):
            self.drop(db)

    def swap(self, db: str, wait: float = 10.0) -> None:
        """Make `db` the live database. The live one stops taking connections, the others are
        closed, its node.* tables are copied into `db`, and the two are renamed. The daemons'
        connection pools reconnect to the new one by name."""
        live = sql.Identifier(self.live)
        with self.admin() as a:
            src = self.connect(self.live)
            a.execute(sql.SQL("ALTER DATABASE {} WITH ALLOW_CONNECTIONS false").format(live))
            try:
                self._close_others(a, src.info.backend_pid, wait)
                with self.connect(db) as dst, dst.transaction():
                    for t in NODE_TABLES:
                        dst.execute(f"TRUNCATE node.{t}")
                        with src.cursor().copy(f"COPY node.{t} TO STDOUT (FORMAT binary)") as out, \
                                dst.cursor().copy(f"COPY node.{t} FROM STDIN (FORMAT binary)") as inp:
                            for data in out:
                                inp.write(data)
                    # The copy's log comes from the checkpoint, which is never pruned: pruning
                    # (sqlchain.prune) starts over.
                    dst.execute("DELETE FROM node.settings WHERE key = 'pruned_below'")
                src.close()
                self._close_others(a, None, wait)
                self.rename(a, self.live, self.old)
            except BaseException:
                src.close()
                a.execute(sql.SQL("ALTER DATABASE {} WITH ALLOW_CONNECTIONS true").format(live))
                raise
            self.rename(a, db, self.live)
            a.execute(sql.SQL("DROP DATABASE {} WITH (FORCE)").format(sql.Identifier(self.old)))
        log.info("%s swapped in as %s", db, self.live)

    def _close_others(self, a: psycopg.Connection, keep: int | None, wait: float) -> None:
        """Terminate the other sessions of the live database and wait until they are gone."""
        deadline = time.monotonic() + wait
        while True:
            pids = [r[0] for r in a.execute(
                "SELECT pid FROM pg_stat_activity WHERE datname = %s AND pid <> pg_backend_pid() "
                "AND pid IS DISTINCT FROM %s", [self.live, keep]).fetchall()]
            if not pids:
                return
            if time.monotonic() > deadline:
                raise RuntimeError(f"sessions of {self.live} do not end: {pids}")
            a.execute("SELECT pg_terminate_backend(pid) FROM unnest(%s::int[]) pid", [pids])
            time.sleep(0.05)
