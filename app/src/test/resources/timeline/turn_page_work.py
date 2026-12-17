"""Optional host-side VM work probe for TimelinePagingScaleTest's synthetic database."""
import sqlite3
import sys
from pathlib import Path

database, current_sql, watermark, expected_rows = sys.argv[1:]
expected = [int(seq) for seq in expected_rows.split(",")]
legacy_sql = "SELECT * FROM evt WHERE kind='TURN' AND seq<? AND seq<=? ORDER BY seq DESC LIMIT ?"


def count_steps(db, sql, bindings):
    steps = 0

    def on_step():
        nonlocal steps
        steps += 1
        return 0

    db.set_progress_handler(on_step, 1)
    try:
        rows = [row[0] for row in db.execute(sql, bindings)]
    finally:
        db.set_progress_handler(None, 0)
    assert rows == expected, rows
    return steps


with sqlite3.connect(Path(database).as_uri() + "?mode=ro", uri=True) as db:
    # Load the schema before measuring either statement.
    events = db.execute("SELECT max(seq) FROM evt").fetchone()[0]
    limit = str(len(expected))
    legacy = count_steps(db, legacy_sql, (str(2**63 - 1), watermark, limit))
    current = count_steps(db, current_sql, (watermark, limit))
    print(f"SQLite {sqlite3.sqlite_version} events={events} watermark={watermark} "
          f"legacy_steps={legacy} current_steps={current}")
