"""Offline cloud transport and lab lifecycle checks."""

import os
from pathlib import Path
import unittest
from unittest.mock import patch
import select_sql
import cloud
import lab


class LabTest(unittest.TestCase):
    def test_candidate_scope(self):
        for path in ("/tmp/test.sql", "../other.sql", "Dockerfile", "missing.sql"):
            with self.assertRaises(ValueError):
                select_sql.candidate(Path(path))
        self.assertIn(
            b"CREATE TRIGGER", select_sql.candidate(Path("sql/V2__bridge.sql"))
        )

    def test_scoped_cleanup(self):
        for name in (
            "default",
            "crossing-../etc",
            "crossing-0",
            "crossing-" + "a" * 17,
        ):
            with self.assertRaises(ValueError):
                lab.Lab(name)

    def test_foreign_image(self):
        with self.assertRaises(ValueError):
            lab.build("context", "external/other:latest")

    @patch("cloud.azure_token")
    def test_bad_targets_do_not_fetch_tokens(self, fetch):
        with self.assertRaises(ValueError):
            cloud.probe(
                "azure", "vm", "real.postgres.database.azure.com.fake", Path("run")
            )
        with self.assertRaises(ValueError):
            cloud.probe("google", "fake@sample.iam", "remote", None)
        fetch.assert_not_called()

    @patch("cloud.subprocess.run")
    def test_wrong_role_stops_before_ddl(self, invoke):
        invoke.return_value.stdout = "wrong|gate_disposable|t|t"
        with self.assertRaises(ValueError):
            cloud.probe("google", "worker@sample.iam", None, None)
        self.assertEqual(invoke.call_count, 1)
        self.assertEqual(invoke.call_args.kwargs["env"]["PGHOST"], "127.0.0.1")

    @patch("builtins.print")
    @patch("cloud.azure_token", return_value="marker")
    def test_azure_password_lifetime(self, _fetch, _output):
        paths = []

        def execute(cmd, *, input, env, **kwargs):
            path = Path(env["PGPASSFILE"])
            paths.append(path)
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertEqual(env["PGSSLMODE"], "verify-full")
            self.assertNotIn("marker", str(cmd) + str(env))
            self.assertNotIn("PGPASSWORD", env)
            if "BEGIN;" in input:
                self.assertIn("ROLLBACK;", input)
                self.assertNotIn("${flyway:", input)
                raise OSError("offline interruption")
            return cloud.subprocess.CompletedProcess(cmd, 0, "vm|gate_disposable|f|f")

        with (
            patch("cloud.subprocess.run", side_effect=execute),
            patch.dict(os.environ, {"PGPASSWORD": "marker"}),
        ):
            with self.assertRaises(OSError):
                cloud.probe(
                    "azure", "vm", "lab.postgres.database.azure.com", Path("run")
                )
        self.assertEqual(len(paths), 2)
        self.assertFalse(paths[0].exists())
