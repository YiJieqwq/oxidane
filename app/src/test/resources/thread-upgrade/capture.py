"""Regenerate the two portable crash fixtures, optionally from a clean synthetic v65 timeline.db.

Run with Python 3 on a host with SQLite. Normal Android JVM tests only read the captured fixtures.
Without --seed, recover a private copy of the checked-in rollback fixture as the committed seed.
"""
import argparse
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
MODES = {"hot-rollback": "-journal", "uncheckpointed-wal": "-wal"}


def title(db, value):
    header = json.loads(db.execute("SELECT bytes FROM saved_part WHERE owner='thread' AND part=0").fetchone()[0])
    header["title"] = value
    db.execute("UPDATE saved_part SET bytes=? WHERE owner='thread' AND part=0", (json.dumps(header).encode(),))


def terminate_writer(database, mode):
    db = sqlite3.connect(database)
    journal = "WAL" if mode == "uncheckpointed-wal" else "DELETE"
    assert db.execute("PRAGMA journal_mode=" + journal).fetchone()[0].upper() == journal
    db.execute("PRAGMA synchronous=FULL")
    db.execute("PRAGMA wal_autocheckpoint=0")
    db.execute("PRAGMA cache_size=2")
    if journal == "WAL":
        db.execute("BEGIN IMMEDIATE")
        title(db, "committed in WAL")
        db.execute("UPDATE evt SET observed=55 WHERE eid='end'")
        db.commit()
    db.execute("BEGIN IMMEDIATE")
    title(db, "never committed")
    db.execute("UPDATE chat_source SET deleted=0 WHERE source='removed'")
    db.execute("DELETE FROM evt WHERE eid='delete'")
    for n in range(64):
        db.execute("INSERT INTO saved_part VALUES(?,0,zeroblob(4096))", ("uncommitted-spill-" + str(n),))
    # Deliberately skip sqlite3_close() and leave a database just as a killed process did.
    os._exit(65)


def capture(seed):
    with tempfile.TemporaryDirectory() as temp:
        temp = Path(temp)
        if seed is None:
            seed = temp / "seed" / "timeline.db"
            seed.parent.mkdir()
            with zipfile.ZipFile(HERE / "hot-rollback.zip") as z:
                for name in ("timeline.db", "timeline.db-journal"):
                    (seed.parent / name).write_bytes(z.read(name))
            db = sqlite3.connect(seed)
            assert db.execute("PRAGMA quick_check").fetchone() == ("ok",)
            db.close()
        for mode, suffix in MODES.items():
            folder = temp / mode
            folder.mkdir()
            main = folder / "timeline.db"
            shutil.copyfile(seed, main)
            writer = subprocess.run([sys.executable, __file__, "--writer", str(main), mode], check=False)
            assert writer.returncode == 65
            sidecar = folder / ("timeline.db" + suffix)
            assert sidecar.stat().st_size > 512
            if mode == "hot-rollback":
                assert sidecar.read_bytes()[:8] == bytes.fromhex("d9d505f920a163d7")
            # The WAL index is transient. Capture the main and WAL only, on every host.
            with zipfile.ZipFile(HERE / (mode + ".zip"), "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
                for source in (main, sidecar):
                    z.write(source, source.name)


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--writer":
        terminate_writer(sys.argv[2], sys.argv[3])
    else:
        parser = argparse.ArgumentParser()
        parser.add_argument("--seed", type=Path)
        capture(parser.parse_args().seed)
