#!/usr/bin/env bash
# A SQLChain node and its miner in one container (docker/compose.yaml, e.g. on a Synology NAS).
#
# On every start: pull the latest code of $REPO_BRANCH, install what the build needs, build
# PostgreSQL and the extensions when their sources changed, create the node the first time
# (`sqlchain.py init --network $NETWORK`), then run the node and a miner as hard as $MINER_RATE
# says. It watches both: if the node stops, the container exits and Docker starts it again.
# Root only updates the code and installs packages; the rest runs as the user sqlchain ($NODE_UID,
# 1000), which owns the files in the volume.
#
# Everything is kept under $DATA (the volume):
#   sqlchain/            the code, its build (postgres_build/), the node's database (postgres_data/)
#                        and keys and logs (run/node0/: node.key, faucet.key, miner.key, *.log)
#   toolchain/           Rust and cargo-pgrx
#   home/                $HOME: pgrx's config, the miner's compiled search
#
# Settings (environment), with their defaults:
#   REPO_BRANCH=v1-chain   the branch to run
#   NETWORK=test           main or test
#   MINER_RATE=10%         a share of what one core does at full speed, whatever the machine
#                          (miner --cpu); or hashes a second, e.g. 500k, 2M (--rate); 0: no miner
#   FAUCET=1               the node runs a faucet, and the miner mines to its key
#   PUBLIC_URL=            the URL peers reach this node at (unset: the address they see it at)
#   BUILD_JOBS=1           parallel build jobs
#   LOG_MAX_MB=50          rotate a log past this size
set -euo pipefail

DATA=${DATA:-/data}
SRC=$DATA/sqlchain
REPO_BRANCH=${REPO_BRANCH:-v1-chain}
NETWORK=${NETWORK:-test}
MINER_RATE=${MINER_RATE:-10%}
FAUCET=${FAUCET:-1}
PUBLIC_URL=${PUBLIC_URL:-}
BUILD_JOBS=${BUILD_JOBS:-1}
LOG_MAX_MB=${LOG_MAX_MB:-50}
RETRY_SECONDS=${RETRY_SECONDS:-300}

NODE_UID=${NODE_UID:-1000}

export HOME=$DATA/home RUSTUP_HOME=$DATA/toolchain/rustup CARGO_HOME=$DATA/toolchain/cargo
export PATH=$CARGO_HOME/bin:$PATH CARGO_BUILD_JOBS=$BUILD_JOBS

log() { echo "[node.sh $(date -u +%H:%M:%S)] $*"; }
# Bash runs a trap only once its foreground command is done: long steps run in the background, so
# that `docker stop` does not wait for them. When this script (the container's first process)
# exits, the kernel ends every other process of the container.
bg() { "$@" & wait $!; }
# Wait before exiting, so that Docker's restart does not loop on a failure; each restart pulls
# the code again, which may fix it.
fail() { log "ERROR: $*; trying again in ${RETRY_SECONDS}s"; bg sleep "$RETRY_SECONDS"; exit 1; }
trap 'log "stopped"; exit 143' TERM INT

cd "$SRC"

# 1. As root: the latest code, the build tools, then the rest as the user sqlchain -------------
# PostgreSQL refuses to run as root.
if ((EUID == 0)); then
    getent passwd sqlchain >/dev/null || useradd -u "$NODE_UID" -U -M -d "$HOME" -s /bin/bash sqlchain
    as_user() { setpriv --reuid=sqlchain --regid=sqlchain --init-groups "$@"; }
    mkdir -p "$HOME" "$DATA/toolchain"
    # What root made (the first clone, files copied in) goes to the user.
    find "$SRC" "$DATA/toolchain" "$HOME" -maxdepth 1 ! -user sqlchain -exec chown -R sqlchain:sqlchain {} +
    if [[ ${1:-} != --updated ]]; then
        [[ -n ${REPO_URL:-} ]] && as_user git remote set-url origin "$REPO_URL"
        before=$(as_user git rev-parse --short HEAD)
        if bg as_user git fetch -q --depth 1 origin "$REPO_BRANCH" && as_user git reset -q --hard FETCH_HEAD; then
            now=$(as_user git log -1 --format='%h %s')
            log "code: $REPO_BRANCH at $now$([[ $before != "${now%% *}" ]] && echo " (was $before)")"
        else
            log "cannot fetch $REPO_BRANCH: keeping $before"
        fi
        exec bash "$SRC/docker/node.sh" --updated        # this script as it is now
    fi
    PACKAGES=(build-essential bison flex pkg-config libssl-dev zlib1g-dev libreadline-dev libicu-dev
              libclang-dev python3-dev python3-venv git ca-certificates curl)
    if ! dpkg -s "${PACKAGES[@]}" >/dev/null 2>&1; then
        log "installing build tools"
        export DEBIAN_FRONTEND=noninteractive
        bg apt-get update -qq && bg apt-get install -y -qq --no-install-recommends "${PACKAGES[@]}" >/dev/null \
            || fail "apt-get install failed"
    fi
    exec setpriv --reuid=sqlchain --regid=sqlchain --init-groups bash "$SRC/docker/node.sh" --updated
fi

# 2. As sqlchain: the submodules and Python packages ---------------------------------------------
# PostgreSQL wants its data folder (sqlchain/postgres_data) closed to others, mode 700, and
# sqlchain.py sets that with chmod (in a Synology shared folder a new folder takes the share's ACL,
# which chmod replaces): see that it does here before hours of building.
probe=$SRC/.mode-check
rm -rf "$probe"
mode=$(mkdir "$probe" && chmod 700 "$probe" && stat -c %a "$probe") || mode="? (the error above)"
rm -rf "$probe"
[[ $mode == 700 ]] || fail "chmod 700 on a folder in $SRC leaves it at mode $mode, so PostgreSQL cannot" \
    "keep its data there (mount a folder whose permissions chmod can set)"
git submodule sync -q --recursive
bg git submodule update --init --depth 1 --recursive || {
    [[ -f postgres/configure && -f pg_ecdsa_verify/Cargo.toml ]] || fail "cannot fetch the submodules"
    log "cannot update the submodules: keeping them as they are"
}
stamp="$(python3 --version) $(sha256sum requirements.txt)"
if [[ ! -x venv/bin/python || "$(cat venv/.installed 2>/dev/null)" != "$stamp" ]]; then
    log "installing Python packages"
    python3 -m venv venv && bg venv/bin/pip install -q -r requirements.txt || fail "pip install failed"
    echo "$stamp" > venv/.installed
fi
PY=$SRC/venv/bin/python

# 3. Rust, cargo-pgrx, PostgreSQL and the extensions -------------------------------------------
if ! command -v cargo >/dev/null; then
    log "installing Rust"
    bg sh -c "curl -sSf --proto '=https' --tlsv1.2 https://sh.rustup.rs \
        | sh -s -- -y -q --profile minimal --no-modify-path" || fail "cannot install Rust"
fi
pgrx=$(awk '$0 == "name = \"pgrx\"" { getline; gsub(/[^0-9.]/, ""); print; exit }' ext/sqlchain_exec/Cargo.lock)
if [[ "$(cargo pgrx --version 2>/dev/null)" != "cargo-pgrx $pgrx" ]]; then
    log "building cargo-pgrx $pgrx (once; slow on a small CPU)"
    bg nice -n 19 cargo install -q --locked cargo-pgrx --version "$pgrx" || fail "cannot build cargo-pgrx $pgrx"
fi
# Build again only when what goes into the build changed: the PostgreSQL and pg_ecdsa_verify
# commits, ext/, the build steps (sqlchain.py) or the machine.
stamp="$(git rev-parse HEAD:postgres HEAD:pg_ecdsa_verify HEAD:ext HEAD:sqlchain.py) $(uname -m) $pgrx"
if [[ ! -x postgres_build/bin/pg_ctl || "$(cat postgres_build/.built 2>/dev/null)" != "$stamp" ]]; then
    log "building PostgreSQL and the extensions with $BUILD_JOBS job(s): the first time takes long"
    bg nice -n 19 "$PY" sqlchain.py build -j "$BUILD_JOBS" || fail "the build failed"
    echo "$stamp" > postgres_build/.built
fi

# 4. The node -------------------------------------------------------------------------------
NODE=$SRC/run/node0
# A container starts with none of its processes: pid files left by the last one are stale, and
# their numbers may belong to processes of this one.
rm -f "$NODE/sqlchaind.pid" postgres_data/postmaster.pid
if [[ ! -f $NODE/created ]]; then
    # Created only by a first start that finished; an interrupted one left nothing worth keeping.
    args=(init --network "$NETWORK" --force --yes)
    [[ $FAUCET == 1 ]] && args+=(--faucet)
    log "creating a $NETWORK network node"
    bg "$PY" sqlchain.py "${args[@]}" || fail "cannot create the node"
    "$PY" sqlchain.py stop >/dev/null
    touch "$NODE/created"
fi
network=$("$PY" -c 'import json, sys; print(json.load(open(sys.argv[1])).get("network", ""))' "$NODE/node.json")
[[ $network == "$NETWORK" ]] || fail "this node is on the $network network, not $NETWORK: set NETWORK=$network, \
or delete $SRC/postgres_data and $NODE (the node's data and keys) to make a $NETWORK node"
port=$("$PY" -c 'import json, sys; print(json.load(open(sys.argv[1]))["api_port"])' "$NODE/node.json")
API=http://127.0.0.1:$port

MINER_PID=
shutdown() {
    log "stopping"
    [[ -n $MINER_PID ]] && kill "$MINER_PID" 2>/dev/null
    "$PY" sqlchain.py stop
    exit 0
}
trap shutdown TERM INT

[[ $FAUCET == 1 ]] && faucet=--faucet || faucet=--no-faucet
"$PY" sqlchain.py start --no-daemon "$faucet" || fail "cannot start PostgreSQL"
if [[ -n $PUBLIC_URL ]]; then
    "$PY" - "$PUBLIC_URL" <<'PYTHON' || fail "cannot set the public URL"
import json, sys
import psycopg
from sqlchain import NodeDir
with psycopg.connect(NodeDir(0).dsn()) as c:
    c.execute("SELECT sqlchain.configure_node(%s)", [json.dumps({"public_url": sys.argv[1]})])
PYTHON
fi
"$PY" sqlchain.py start "$faucet" || fail "cannot start the node"
pid=$(cat "$NODE/sqlchaind.pid")
kill -0 "$pid" 2>/dev/null || fail "the node daemon did not start: $(tail -n 20 "$NODE/sqlchaind.log")"
"$PY" - "$API" <<'EOF' || true
import httpx, sys
s = httpx.get(sys.argv[1] + "/status", timeout=10).json()
print(f"[node.sh] node {s.get('node_pub')} on the {s.get('network')} network, chain "
      f"{s.get('chain_id', '')[:16]}…, height {s.get('height')}, peers {s.get('peers')}", flush=True)
EOF

# 5. The miner ------------------------------------------------------------------------------
if [[ $FAUCET == 1 ]]; then
    MINER_KEY=$NODE/faucet.key
else
    MINER_KEY=$NODE/miner.key
    if [[ ! -f $MINER_KEY ]]; then
        (umask 077; "$PY" -c 'from sqlchaind.keys import Key; print(Key.random().priv.hex())' > "$MINER_KEY")
    fi
fi
start_miner() {
    [[ $MINER_RATE == 0 ]] && return
    if [[ $MINER_RATE == *% ]]; then        # it hashes that share of the time, at full speed
        how=(--cpu "${MINER_RATE%\%}") what="$MINER_RATE of one core"
    else
        how=(--rate "$MINER_RATE") what="$MINER_RATE hashes/s"
    fi
    # The node comes first: within the container's share of the CPU the miner gets what is left.
    nice -n 19 "$PY" -m sqlchaind miner --api "$API" --key-file "$MINER_KEY" "${how[@]}" \
        >> "$NODE/miner.log" 2>&1 &
    MINER_PID=$!
    log "miner: $what, to $("$PY" -m sqlchaind wallet --key-file "$MINER_KEY" address)"
}
if [[ $MINER_RATE != 0 ]]; then
    "$PY" -m sqlchaind miner --benchmark 2>&1 | sed 's/^/[node.sh] benchmark: /' || true
fi
start_miner

# 6. Watch ----------------------------------------------------------------------------------
# The logs are in $NODE; the container log shows them without the requests that went well.
touch "$NODE/sqlchaind.log" "$NODE/miner.log"
tail -q -F -n 0 "$NODE/sqlchaind.log" "$NODE/miner.log" 2>/dev/null \
    | grep --line-buffered -v -E '"(GET|POST) [^"]*" [23][0-9][0-9]' &
log "running: API on port $port, logs in $NODE"
while true; do
    sleep 15 & wait $!
    kill -0 "$pid" 2>/dev/null || { "$PY" sqlchain.py stop; fail "the node daemon exited: $(tail -n 20 "$NODE/sqlchaind.log")"; }
    if [[ -n $MINER_PID ]] && ! kill -0 "$MINER_PID" 2>/dev/null; then
        log "the miner exited: starting it again"
        start_miner
    fi
    for f in "$NODE"/*.log; do         # copy and truncate: the processes write in append mode
        if (( $(stat -c %s "$f") > LOG_MAX_MB * 1048576 )); then
            cp "$f" "$f.1" && : > "$f"
        fi
    done
done
