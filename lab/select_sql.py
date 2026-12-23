"""Stage one explicitly selected trusted SQL file under its Flyway migration name."""

import hashlib
from pathlib import Path
import sys


def candidate(path):
    """Read a single bounded UTF-8 migration, without traversing links."""
    if path.is_absolute() or ".." in path.parts or path.suffix != ".sql":
        raise ValueError("use a repository-relative .sql file")
    if any(p.is_symlink() for p in (path, *path.parents)) or not path.is_file():
        raise ValueError("expected a regular file without symbolic links")
    with path.open("rb") as stream:
        data = stream.read(65537)
    if not data.strip() or len(data) > 65536 or b"\0" in data:
        raise ValueError("expected 1 to 65536 bytes of SQL")
    data.decode("utf-8")
    return data


if __name__ == "__main__":
    try:
        data = candidate(Path(sys.argv[1]))
    except (ValueError, OSError):
        raise SystemExit(
            "Provide a regular, nonempty repository-relative UTF-8 SQL file up to 64 KiB"
        ) from None
    (Path(sys.argv[2]) / "V2__bridge.sql").write_bytes(data)
    print("Selected V2 SHA-256", hashlib.sha256(data).hexdigest())
