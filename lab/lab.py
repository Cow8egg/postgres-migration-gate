"""Run one private Docker container or kind cluster. Use ./run help for syntax."""

import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import subprocess
import sys
import time

NODE = "kindest/node:v1.37.0@sha256:a1ed56cfb0e7b93589bdf97c8cd566405a265939e3620fc4f5de89adff580ae5"


def run(*cmd, data=None, timeout=120):
    """Bound child lifetime. No credentials, stdin or config are echoed."""
    result = subprocess.run(
        cmd, text=True, capture_output=True, input=data, timeout=timeout
    )
    if result.returncode:
        if cmd[:2] == ("docker", "run"):
            print(result.stdout[-1600:], file=sys.stderr)
        print(result.stderr[-1200:], file=sys.stderr)
        raise RuntimeError(f"{cmd[0]} {cmd[1]} exited {result.returncode}")
    return result.stdout.strip()


def build(context, tag):
    """Build from the verified jar set and one startup script."""
    if not re.fullmatch("pg-gate:[a-z0-9-]{1,48}", tag):
        raise ValueError("use a local pg-gate:TAG")
    run("docker", "build", "-t", tag, "-f", "Dockerfile", context, timeout=480)


class Lab:
    """Bind all kind operations to a fresh kubeconfig and node identity."""

    def __init__(self, name):
        if not re.fullmatch("crossing-[0-9a-f]{16}", name):
            raise ValueError("expected crossing- followed by 16 hex digits")
        self.name = name
        self.tag = "pg-gate:" + name
        self.root = Path("build", name).absolute()
        if self.root.is_symlink() or self.root.parent.is_symlink():
            raise ValueError("unsafe state directory")
        self.config = self.root / "config"
        os.environ["KUBECONFIG"] = str(self.config)
        self.node = name + "-control-plane"

    def docker(self):
        return run(
            "docker",
            "run",
            "--name",
            self.name,
            "--label",
            "crossing=" + self.name,
            "--rm",
            "--network=none",
            "--read-only",
            "--cap-drop=ALL",
            "--security-opt=no-new-privileges",
            "--pids-limit=180",
            "--memory=1g",
            "--cpus=2",
            "--tmpfs",
            "/tmp:rw,noexec,nosuid,size=384m",
            self.tag,
            timeout=240,
        )

    def identity(self):
        return run(
            "docker",
            "inspect",
            "--format",
            '{{.Id}} {{index .Config.Labels "io.x-k8s.kind.cluster"}}',
            self.node,
        )

    def guard(self):
        if self.identity() != (self.root / "node").read_text():
            raise RuntimeError("kind node changed")
        if (
            hashlib.sha256(self.config.read_bytes()).hexdigest()
            != (self.root / "hash").read_text()
        ):
            raise RuntimeError("unexpected kubeconfig")

    def kube(self, *args, **kwargs):
        self.guard()
        return run(
            "kubectl",
            "--kubeconfig",
            str(self.config),
            "--context",
            "kind-" + self.name,
            "--request-timeout=25s",
            *args,
            **kwargs,
        )

    def kind(self):
        if self.name in run("kind", "get", "clusters").split():
            raise RuntimeError("cluster already exists")
        try:
            run(
                "kind",
                "create",
                "cluster",
                "--name",
                self.name,
                "--image",
                NODE,
                "--kubeconfig",
                str(self.config),
                "--wait",
                "100s",
                timeout=300,
            )
        finally:
            if self.node in run("docker", "ps", "-a", "--format", "{{.Names}}").split():
                node = self.identity()
                if not node.endswith(" " + self.name):
                    raise RuntimeError("node label mismatch")
                (self.root / "node").write_text(node)
        (self.root / "hash").write_text(
            hashlib.sha256(self.config.read_bytes()).hexdigest()
        )
        if self.kube("get", "nodes", "-o", "name") != "node/" + self.node:
            raise RuntimeError("unexpected cluster")
        archive = self.root / "image.tar"
        platform = run(
            "docker", "version", "--format", "{{.Server.Os}}/{{.Server.Arch}}"
        )
        run(
            "docker",
            "save",
            "--platform=" + platform,
            "-o",
            str(archive),
            self.tag,
            timeout=180,
        )
        self.guard()
        run(
            "kind",
            "load",
            "image-archive",
            str(archive),
            "--name",
            self.name,
            timeout=180,
        )
        archive.unlink()
        manifest = Path("lab/job.yaml").read_text().replace("LAB_TAG", self.name)
        self.kube("create", "-f", "-", data=manifest)
        deadline = time.monotonic() + 260
        while time.monotonic() < deadline:
            job = json.loads(self.kube("get", "job/crossing", "-o", "json"))
            status = job.get("status", {})
            if status.get("failed"):
                print(self.kube("logs", "job/crossing"), file=sys.stderr)
                raise RuntimeError("job failed")
            if status.get("succeeded") == 1:
                return self.kube("logs", "job/crossing")
            time.sleep(2)
        raise RuntimeError("job exceeded 260 seconds")

    def clean(self):
        """Remove only matching resources created by this invocation."""
        if not self.root.exists():
            return
        if (self.root / "owner").read_text() != self.name:
            raise RuntimeError("unknown run directory")
        if (self.root / "node").exists():
            if self.identity() != (self.root / "node").read_text():
                raise RuntimeError("wrong cluster")
            run(
                "kind",
                "delete",
                "cluster",
                "--name",
                self.name,
                "--kubeconfig",
                str(self.config),
            )
            (self.root / "node").unlink()
        if (
            self.name
            in run(
                "docker",
                "ps",
                "-a",
                "--filter",
                "label=crossing=" + self.name,
                "--format",
                "{{.Names}}",
            ).split()
        ):
            run("docker", "rm", "-fv", self.name)
        if run("docker", "image", "ls", "-q", self.tag):
            run("docker", "image", "rm", self.tag)
        shutil.rmtree(self.root)


def main(args):
    """Return a measured gate result only after cleanup succeeds."""
    if len(args) == 3 and args[0] == "image":
        build(args[2], args[1])
        return
    if len(args) == 2 and args[0] == "clean":
        Lab(args[1]).clean()
        return
    if len(args) != 2 or args[0] not in ("demo", "kind"):
        raise ValueError("use ./run help")
    start = time.monotonic()
    lab = Lab("crossing-" + secrets.token_hex(8))
    lab.root.mkdir(mode=0o700)
    (lab.root / "owner").write_text(lab.name)
    print("Recovery: ./run clean " + lab.name, flush=True)

    def stop(*_):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, stop)
    try:
        build(args[1], lab.tag)
        report = lab.docker() if args[0] == "demo" else lab.kind()
        print(report, flush=True)
        if "PASS clean rollback" not in report:
            raise RuntimeError("missing terminal verdict")
    finally:
        for sig in (signal.SIGINT, signal.SIGTERM):
            signal.signal(sig, signal.SIG_IGN)
        lab.clean()
    print(f"Lab removed in {time.monotonic() - start:.1f}s total")


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except KeyboardInterrupt:
        raise SystemExit(130) from None
    except (RuntimeError, ValueError) as error:
        raise SystemExit(str(error)) from None
    except subprocess.TimeoutExpired:
        raise SystemExit("Timeout. Check Docker and retry scoped cleanup.") from None
    except OSError:
        raise SystemExit(
            "Check required tools and build directory permissions."
        ) from None
