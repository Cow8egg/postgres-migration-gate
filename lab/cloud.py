"""Opt-in connection and transaction probe. Usage: python3 lab/cloud.py --help."""

import argparse
import http.client
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

DB = "gate_disposable"
ROOT = Path(__file__).resolve().parents[1]
AZURE = r"[a-z0-9][a-z0-9-]{1,61}[a-z0-9]\.postgres\.database\.azure\.com"
IAM = r"[a-z][a-z0-9-]{4,28}[a-z0-9]@[a-z][a-z0-9-]{4,28}[a-z0-9]\.iam"


def fixture():
    """Run the actual expand migrations in a transaction with explicit invariants."""
    statements = [
        "BEGIN; SET LOCAL lock_timeout='2s'; SET LOCAL statement_timeout='5s';",
        "CREATE SCHEMA crossing_probe; SET LOCAL search_path=crossing_probe;",
    ]
    for migration in ["V1__ledger.sql", "V2__bridge.sql"]:
        sql = (
            (ROOT / "sql" / migration)
            .read_text()
            .replace("${flyway:defaultSchema}", "crossing_probe")
        )
        statements.append(sql)
    statements.append("""
        UPDATE account SET cents=amount*100;
        UPDATE account SET amount=amount-0.07 WHERE id=16;
        UPDATE account SET cents=cents+99 WHERE id=16;
        SELECT count(*)=257 AND bool_and(cents IS NOT DISTINCT FROM amount*100)
            AND max(cents) FILTER (WHERE id=16)=8
            AND has_column_privilege('gate_v1','account','amount','UPDATE')
            AND NOT has_column_privilege('gate_v1','account','cents','UPDATE')
            AND has_column_privilege('gate_v2','account','cents','UPDATE')
            AND NOT has_column_privilege('gate_v2','account','amount','UPDATE')
        FROM account;
        ROLLBACK;
        SELECT to_regnamespace('crossing_probe') IS NULL;
    """)
    return "\n".join(statements)


def azure_token():
    """Fetch a system-assigned VM identity token directly from IMDS, without proxies."""
    client = http.client.HTTPConnection("169.254.169.254", timeout=5)
    try:
        client.request(
            "GET",
            "/metadata/identity/oauth2/token?api-version=2018-02-01"
            "&resource=https%3A%2F%2Fossrdbms-aad.database.windows.net",
            headers={"Metadata": "true"},
        )
        response = client.getresponse()
        if response.status != 200:
            raise RuntimeError("IMDS refused")
        token = json.loads(response.read(32768))["access_token"]
        if not re.fullmatch(r"[a-zA-Z0-9_.-]{32,32000}", token):
            raise ValueError("token format")
        return token
    finally:
        client.close()


def probe(provider, user, host, ca):
    """Check identity first. Restrict changes to one disposable, rolled-back schema."""
    google = provider == "google"
    if google:
        if host or ca or not re.fullmatch(IAM, user):
            raise ValueError("expected Cloud SQL IAM service account")
        host = "127.0.0.1"
    elif (
        provider != "azure"
        or not re.fullmatch(AZURE, host or "")
        or not re.fullmatch(r"[A-Za-z0-9_-]{1,63}", user)
        or not ca
        or not ca.is_file()
    ):
        raise ValueError("expected Azure host, VM principal and CA")
    with tempfile.TemporaryDirectory() as directory:
        env = {
            "PATH": os.environ["PATH"],
            "HOME": directory,
            "PGDATABASE": DB,
            "PGHOST": host,
            "PGUSER": user,
            "PGCONNECT_TIMEOUT": "5",
            "PGPORT": "15432" if google else "5432",
            "PGSSLMODE": "disable" if google else "verify-full",
        }
        if not google:
            env["PGSSLROOTCERT"] = str(ca.resolve())
            path = Path(directory) / "pass"
            with open(
                path, "x", opener=lambda file, flags: os.open(file, flags, 0o600)
            ) as f:
                f.write(f"{host}:5432:{DB}:{user}:{azure_token()}\n")
            env["PGPASSFILE"] = str(path)

        def query(sql):
            return subprocess.run(
                ["psql", "-X", "-qAtw", "-v", "ON_ERROR_STOP=1"],
                env=env,
                input=sql,
                text=True,
                capture_output=True,
                check=True,
                timeout=30,
            ).stdout.strip()

        identity = query(
            "SELECT current_user,current_database(),rolsuper,rolcreaterole "
            "FROM pg_roles WHERE rolname=current_user;"
        )
        if identity != f"{user}|{DB}|f|f":
            raise ValueError("wrong database identity or elevated role")
        print("PASS connectivity and login")
        if query(fixture()) != "t\nt":
            raise RuntimeError("fixture mismatch")
        print("PASS DDL, column grants, dual writes and rollback")


def main():
    """Run only with an explicit provider and acknowledgement of temporary DDL."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("provider", choices=["google", "azure"])
    parser.add_argument("--user", required=True)
    parser.add_argument("--host", help="Azure PostgreSQL DNS name")
    parser.add_argument("--ca", type=Path, help="Azure TLS CA bundle")
    parser.add_argument("--allow-disposable-ddl", action="store_true", required=True)
    args = parser.parse_args()
    try:
        probe(args.provider, args.user, args.host, args.ca)
    except Exception:
        raise SystemExit(
            "Probe failed. Check identity, endpoint, permissions and fixture prerequisites."
        ) from None


if __name__ == "__main__":
    main()
