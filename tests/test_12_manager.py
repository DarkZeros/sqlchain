"""sqlchain.py, which builds, creates and runs the nodes."""
import shutil
from pathlib import Path

import pytest

import sqlchain
from conftest import PG_BIN, free_port


def test_data_folder_mode(tmp_path, monkeypatch):
    """PostgreSQL refuses a data folder that others can open. On a Synology shared folder a new
    folder takes its access from the share's ACL, shown as mode 777, whatever mode mkdir asks for
    (initdb's mkdir too), and chmod replaces the ACL with the mode it sets. So sqlchain.py makes the
    folder and sets its mode before initdb, and sets it again before PostgreSQL starts if it is wrong
    (DSM can give the share's permissions to all its folders again)."""
    if not (PG_BIN / "initdb").exists():
        pytest.skip(f"PostgreSQL binaries not found in {PG_BIN}")
    monkeypatch.setattr(sqlchain, "BIN", PG_BIN)
    monkeypatch.setattr(sqlchain, "ROOT", tmp_path)
    monkeypatch.setattr(sqlchain, "RUN", tmp_path / "run")
    mkdir = Path.mkdir

    def share_mkdir(self, mode=0o777, parents=False, exist_ok=False):
        mkdir(self, mode, parents, exist_ok)
        self.chmod(0o777)                       # what a folder in the share shows
    monkeypatch.setattr(Path, "mkdir", share_mkdir)
    found = []                                  # the mode of the folder initdb is given, None if none
    run = sqlchain.run

    def watch_run(cmd, *args, **kwargs):
        if Path(cmd[0]).name == "initdb":
            data = Path(cmd[cmd.index("-D") + 1])
            found.append(oct(data.stat().st_mode & 0o777) if data.exists() else None)
        return run(cmd, *args, **kwargs)
    monkeypatch.setattr(sqlchain, "run", watch_run)

    nd = sqlchain.NodeDir(1)
    sqlchain.initdb(nd.data, "-U", "root", "--no-locale", "-A", "trust")
    assert found == ["0o700"]                   # initdb does not make the folder itself
    with open(nd.data / "postgresql.conf", "a") as f:
        f.write(f"port = {free_port()}\nlisten_addresses = '127.0.0.1'\nunix_socket_directories = ''\n")
    try:
        sqlchain.pg_start(nd)
        assert nd.pg_running()
        sqlchain.pg_stop(nd)
        nd.data.chmod(0o777)                    # the share's permissions given to its folders again
        sqlchain.pg_start(nd)
        assert nd.pg_running() and oct(nd.data.stat().st_mode & 0o777) == "0o700"
    finally:
        sqlchain.pg_stop(nd)


def test_extension_sql_is_current():
    """Nodes build the extension with a plain `cargo build` and install the SQL in the repository,
    which must be what cargo-pgrx writes from the Rust code (`./sqlchain.py build` writes it again
    where cargo-pgrx is installed)."""
    if not (PG_BIN / "pg_config").exists():
        pytest.skip(f"PostgreSQL binaries not found in {PG_BIN}")
    if shutil.which("cargo") is None or not sqlchain.cargo_pgrx():
        pytest.skip("the cargo-pgrx of the extension's pgrx is not installed")
    ext = sqlchain.EXTENSION
    assert sqlchain.extension_sql(ext, PG_BIN / "pg_config") == sqlchain.extension_sql_file(ext).read_text(), \
        f"{sqlchain.extension_sql_file(ext)} is not current: ./sqlchain.py build writes it again"


def test_extension_install(tmp_path, monkeypatch):
    """`build` installs the library, the control file and the SQL as `cargo pgrx install` did,
    each renamed over the old one: PostgreSQL processes keep the library they loaded."""
    lib, share = tmp_path / "lib", tmp_path / "share"
    lib.mkdir()
    (share / "extension").mkdir(parents=True)
    pg_config = tmp_path / "pg_config"
    pg_config.write_text(f'#!/bin/sh\ncase "$1" in --pkglibdir) echo {lib};; --sharedir) echo {share};; esac\n')
    pg_config.chmod(0o755)
    target = tmp_path / "target"
    (target / "release").mkdir(parents=True)
    (target / "release" / "libsqlchain_exec.so").write_bytes(b"new library")
    monkeypatch.setenv("CARGO_TARGET_DIR", str(target))
    installed = lib / "sqlchain_exec.so"
    installed.write_bytes(b"old library")
    with open(installed, "rb") as loaded:
        sqlchain.install_extension(sqlchain.EXTENSION, pg_config)
        assert loaded.read() == b"old library"
    assert installed.read_bytes() == b"new library"
    version = sqlchain.cargo_field(sqlchain.EXTENSION / "Cargo.toml", r'^version = "([^"]+)"')
    assert (share / "extension" / f"sqlchain_exec--{version}.sql").read_text() == \
        sqlchain.extension_sql_file(sqlchain.EXTENSION).read_text()
    control = (share / "extension" / "sqlchain_exec.control").read_text()
    assert f"default_version = '{version}'" in control and "@" not in control
    assert [p.name for p in tmp_path.rglob(".*")] == []     # no temporary files left
