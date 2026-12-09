#!/usr/bin/env bash
# End-to-end test of the container (docker/compose.yaml, docker/node.sh) on this machine: a
# throwaway test-network node and its miner.
#
#     docker/e2e.sh            run it; keep the volume with the build for the next run
#     docker/e2e.sh --clean    and delete that volume afterwards
#
# The container runs this checkout's HEAD with the working tree's docker/ on top, and takes the
# submodules from their local copies (their commits need not be pushed). The first run installs
# Rust and builds cargo-pgrx, PostgreSQL and the extensions on every core, some 15 minutes on 8;
# later runs keep them in the volume sqlchain-e2e-data, unless their sources changed. Each run
# makes a new node.
#
# It checks that the node starts, mines and runs a faucet; that `docker stop` shuts PostgreSQL
# down cleanly; that the next start builds nothing and keeps the chain; that a node daemon that
# dies takes the container down and Docker starts it again; and that a new container with
# compose.yaml's CPU limits keeps the chain, mines at a tenth of one core and stays within half a core.
#
# Needs: docker with compose 2.24 or later, git.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
root=$(dirname "$here")
clean=
case ${1:-} in
    --clean) clean=1 ;;
    "") ;;
    *) echo "usage: $0 [--clean]" >&2; exit 2 ;;
esac

c=sqlchain-e2e
export E2E_ROOT=$root
compose() { docker compose -p sqlchain-e2e -f "$here/compose.yaml" -f "$here/e2e.yaml" "$@"; }
say() { echo "e2e: $*"; }
die() {
    echo "e2e: FAILED: $*" >&2
    docker logs --tail 40 "$c" >&2 2>&1 || true
    exit 1
}
cleanup() {
    compose down -t 120 >/dev/null 2>&1 || true
    docker volume rm sqlchain-e2e-src >/dev/null 2>&1 || true
    if [[ -n $clean ]]; then docker volume rm sqlchain-e2e-data >/dev/null 2>&1 || true; fi
}
trap cleanup EXIT

# Python in the container, for its API (published nowhere).
py() { docker exec -w /data/sqlchain "$c" /data/sqlchain/venv/bin/python -c "$1" 2>/dev/null; }
status() { py "import httpx; s = httpx.get('http://127.0.0.1:2010/status', timeout=5).json(); print($1)"; }
height() { status "s['height']" || echo -1; }
restarts() { docker inspect -f '{{.RestartCount}}' "$c"; }
# wait_for SECONDS WHAT COMMAND…: until COMMAND succeeds.
wait_for() {
    local end=$((SECONDS + $1)) what=$2
    shift 2
    until "$@"; do
        ((SECONDS < end)) || die "timed out waiting for $what"
        sleep 5
    done
}
# What the container logged since this start began.
log_since() { docker logs --since "$1" "$c" 2>&1; }
running_since() { log_since "$1" | grep -q "running: API on port"; }
mined_past() { (($(height) > $1)); }
restarted_past() { (($(restarts) > $1)); }

# 1. The code, and the volumes -------------------------------------------------------------------
gitconfig='[safe]\n\tdirectory = *\n[protocol "file"]\n\tallow = always\n'
for sub in postgres pg_ecdsa_verify; do
    url=$(git -C "$root" config -f .gitmodules "submodule.$sub.url")
    dir=$(git -C "$root/$sub" rev-parse --absolute-git-dir)
    [[ $dir == "$root"/* ]] || die "the git directory of $sub is not in $root"
    gitconfig+="[url \"file:///host${dir#"$root"}\"]\n\tinsteadOf = $url\n"
done
cleanup
docker volume create sqlchain-e2e-src >/dev/null
docker volume create sqlchain-e2e-data >/dev/null
say "copying $(git -C "$root" rev-parse --short HEAD) and the working tree's docker/"
docker run --rm -v sqlchain-e2e-src:/src -v sqlchain-e2e-data:/data -v "$root:/host:ro" \
    -e GITCONFIG="$gitconfig" debian:trixie-slim bash -c '
    set -e
    export DEBIAN_FRONTEND=noninteractive
    apt-get update -qq && apt-get install -y -qq --no-install-recommends git ca-certificates >/dev/null
    git config --global safe.directory "*"
    git clone -q --depth 1 file:///host /src/repo
    cd /src/repo
    git checkout -q -b e2e
    cp -r /host/docker/. docker/
    git add -A docker
    git -c user.name=e2e -c user.email=e2e@localhost commit -qm "e2e: the working tree'"'"'s docker/" || true
    # A new node every run; the tools and the build stay.
    rm -rf /data/sqlchain/postgres_data /data/sqlchain/run
    mkdir -p /data/home
    printf "$GITCONFIG" > /data/home/.gitconfig' || die "cannot copy the code"

# 2. A first start, on every core ----------------------------------------------------------------
start=$(date -u +%FT%TZ)
E2E_CPUS=0 E2E_CPUSET="0-$(($(nproc) - 1))" E2E_JOBS=$(nproc) E2E_MINER_RATE=1G compose up -d
say "first start: installing and building (the first run takes long; docker logs -f $c)"
wait_for 7200 "the node to run" running_since "$start"
wait_for 300 "blocks" mined_past 2
[[ $(status "s['network']") == test ]] || die "not a test-network node"
[[ $(status "bool(s.get('faucet'))") == True ]] || die "no faucet"
faucet=$(py "from sqlchaind.keys import Key; print(Key.from_hex(open('run/node0/faucet.key').read().strip()).pub.hex())") \
    || die "cannot read the faucet's key"
[[ $(py "import httpx; print(httpx.get('http://127.0.0.1:2010/account/$faucet', timeout=5).json()['credits'] > 0)") == True ]] \
    || die "the miner does not fund the faucet"
say "ok: the node mines (height $(height)) and funds its faucet"

# 3. docker stop, docker start -------------------------------------------------------------------
docker stop -t 120 "$c" >/dev/null
[[ $(docker inspect -f '{{.State.ExitCode}}' "$c") == 0 ]] || die "docker stop: exit code $(docker inspect -f '{{.State.ExitCode}}' "$c")"
docker run --rm -v sqlchain-e2e-data:/data debian:trixie-slim tail -n 3 /data/sqlchain/run/node0/postgres.log \
    | grep -q "database system is shut down" || die "PostgreSQL did not shut down cleanly"
say "ok: docker stop shuts PostgreSQL down"
before=$(docker run --rm -v sqlchain-e2e-data:/data debian:trixie-slim cat /data/sqlchain/postgres_build/.built)
start=$(date -u +%FT%TZ)
docker start "$c" >/dev/null
wait_for 600 "the node to run again" running_since "$start"
if log_since "$start" | grep -qE "installing|building"; then die "the second start installed or built again"; fi
h=$(height)
((h >= 2)) || die "the chain was lost (height $h)"
say "ok: the next start builds nothing and keeps the chain (height $h)"

# 4. A node daemon that dies ----------------------------------------------------------------------
n=$(restarts)
start=$(date -u +%FT%TZ)
docker exec "$c" bash -c 'kill -9 "$(cat /data/sqlchain/run/node0/sqlchaind.pid)"'
wait_for 120 "Docker to start the container again" restarted_past "$n"
wait_for 600 "the node to run after its restart" running_since "$start"
(($(height) >= h)) || die "the chain was lost after the restart"
say "ok: the container exits when the node daemon dies, and Docker starts it again"

# 5. A new container, with compose.yaml's limits ---------------------------------------------------
h=$(height)
start=$(date -u +%FT%TZ)
compose up -d --force-recreate
wait_for 1200 "the node to run in the new container" running_since "$start"
[[ $(docker run --rm -v sqlchain-e2e-data:/data debian:trixie-slim cat /data/sqlchain/postgres_build/.built) == "$before" ]] \
    || die "the new container built again"
(($(height) >= h)) || die "the chain was lost in the new container"
log_since "$start" | grep -q "miner: 10% of one core" || die "the miner does not use compose.yaml's MINER_RATE (10%)"
cpu() { docker exec "$c" awk '$1 == "usage_usec" { print $2 }' /sys/fs/cgroup/cpu.stat; }
sleep 20                                                # past the start and the miner's benchmark
u0=$(cpu) t0=$(date +%s%N)
sleep 60
u1=$(cpu) t1=$(date +%s%N)
share=$(( (u1 - u0) * 1000 * 100 / (t1 - t0) ))      # percent of one core
say "the container used ${share}% of one core over a minute (height $(height))"
((share <= 55)) || die "over half a core"
say "ok: a new container keeps the chain and stays within half a core"
say "all passed"
