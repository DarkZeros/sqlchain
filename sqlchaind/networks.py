"""The public SQLChain networks: where their nodes listen and where a new node or the app starts.

    main   port 2009   genesis/main.json   the main network
    test   port 2010   genesis/test.json   for trying things out; its credits are worth nothing

Nodes talk to each other and to clients over HTTP on that port (the API), so one open port is all
a node needs. Why 2009 and 2010: the development mnemonic in keys.py is the project's hidden
message ("remember always you liberty human group will win over abuse govern virus"), and its
words "will" and "win" are words 2009 and 2010 of the BIP39 list. 2009 is also the year
Bitcoin's first block was mined.

Every node of a network knows its seeds, and finds the other nodes from there (net.py, docs/NETWORK.md
§6). The genesis config of each network names it ("network": "main"), so its chain_id differs from
any other chain's, and `/status` tells clients which network a node is on.
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

GENESIS_DIR = Path(__file__).resolve().parent.parent / "genesis"
SEED_HOST = "sqlchain.darkzeros.mooo.com"


@dataclass(frozen=True)
class Network:
    name: str
    port: int
    seeds: tuple[str, ...]          # host names (or host:port) of nodes that are always up

    @property
    def genesis_file(self) -> Path:
        return GENESIS_DIR / f"{self.name}.json"

    def seed_urls(self) -> list[str]:
        return [seed_url(h, self.port) for h in self.seeds]


def seed_url(host: str, port: int) -> str:
    """http://host:port for a host name, an IP address (v4 or v6) or a host:port."""
    host = host.strip().rstrip("/")
    if "://" in host:
        return host
    if host.startswith("["):                                # [v6] or [v6]:port
        return f"http://{host}" if "]:" in host else f"http://{host}:{port}"
    if host.count(":") == 1:                                # name:port or v4:port
        return f"http://{host}"
    if ":" in host:                                         # a bare IPv6 address
        return f"http://[{host}]:{port}"
    return f"http://{host}:{port}"


MAIN = Network("main", 2009, (SEED_HOST,))
TEST = Network("test", 2010, (SEED_HOST,))
NETWORKS = {n.name: n for n in (MAIN, TEST)}


def get(name: str) -> Network:
    try:
        return NETWORKS[name]
    except KeyError:
        raise ValueError(f"unknown network {name!r} (known: {', '.join(NETWORKS)})") from None
