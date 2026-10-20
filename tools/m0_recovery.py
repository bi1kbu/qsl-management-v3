"""Cold backup and isolated restore for the fixed M0 Halo/H2 Docker profile."""

import argparse
from datetime import datetime, timezone
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tarfile
import time
import urllib.error
import urllib.request
import uuid


ROOT = Path(__file__).resolve().parents[1]
RECOVERY = ROOT / ".dev" / "recovery"
SOURCE = "qsl-m0-halo"
SOURCE_VOLUME = "qsl-m0_halo-data"
IMAGE = "halohub/halo:2.23.2@sha256:ebbfc44e6ce0cda4ab2c3cf2c76acc4f9911e380971ba91706695e848d55546f"
TARGET_BASE = "http://127.0.0.1:8092"
POINTER = ROOT / ".dev" / "m0-recovery-run.json"
DATABASE_ARGUMENTS = ["--spring.r2dbc.url=r2dbc:h2:file:////root/.halo2/db/halo?MODE=MySQL&DB_CLOSE_ON_EXIT=FALSE",
                      "--spring.sql.init.platform=h2"]
JAVA_ENTRYPOINT = 'exec java ${JVM_OPTS} org.springframework.boot.loader.launch.JarLauncher "${0}" "${@}"'


def docker(*arguments, binary=False):
    result = subprocess.run(["docker", *arguments], capture_output=True, check=False)
    if result.returncode:
        raise RuntimeError(f"docker {arguments[0]} failed: {result.stderr.decode('utf-8', errors='replace').strip()}")
    return result.stdout if binary else result.stdout.decode("utf-8").strip()


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def files_in_archive(stream):
    files = {}
    with tarfile.open(fileobj=stream, mode="r:gz") as archive:
        for member in archive:
            path = member.name.removeprefix("./")
            if path in ("", ".") and member.isdir():
                continue
            if path.startswith("/") or ".." in path.split("/"):
                raise ValueError(f"Unsafe archive path: {path}")
            if member.isdir():
                continue
            if not member.isfile() or path in files:
                raise ValueError(f"Unsupported or repeated archive entry: {path}")
            with archive.extractfile(member) as content:
                files[path] = {"bytes": member.size, "sha256": hashlib.file_digest(content, "sha256").hexdigest()}
    if "db/halo.mv.db" not in files or not any(name.startswith("plugins/") and name.endswith(".jar") for name in files):
        raise ValueError("Archive must contain the H2 database and installed plugin files")
    return dict(sorted(files.items()))


def ready(base):
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        try:
            with urllib.request.urlopen(base + "/actuator/health/readiness", timeout=5) as response:
                if response.status == 200:
                    print(f"PASS: {base} is ready", flush=True)
                    return
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            pass  # A stopped/starting host is expected; the bounded deadline reports failure.
        time.sleep(3)
    raise RuntimeError(f"Halo did not become ready within 180 seconds: {base}")


def source_profile():
    container = json.loads(docker("inspect", SOURCE))[0]
    if container["Config"]["Image"] != IMAGE or not container["State"]["Running"]:
        raise ValueError("Source must be the running, fixed M0 Halo image")
    if container["Config"]["Labels"].get("com.docker.compose.project") != "qsl-m0":
        raise ValueError("Source is not the isolated qsl-m0 Compose project")
    mounts = [mount for mount in container["Mounts"] if mount["Destination"] == "/root/.halo2"]
    if len(mounts) != 1 or mounts[0].get("Name") != SOURCE_VOLUME or mounts[0]["Type"] != "volume":
        raise ValueError("Source data volume does not match the isolated M0 profile")
    if container["HostConfig"]["PortBindings"] != {"8090/tcp": [{"HostIp": "127.0.0.1", "HostPort": "8091"}]}:
        raise ValueError("Source ports do not match the isolated M0 profile")
    if container["Config"]["Cmd"] != ["--halo.external-url=http://localhost:8091", *DATABASE_ARGUMENTS]:
        raise ValueError("Source startup arguments do not match the fixed H2 profile")
    image_config = json.loads(docker("image", "inspect", IMAGE))[0]["Config"]
    expected_env = {entry.split("=", 1)[0]: entry.split("=", 1)[1] for entry in image_config["Env"]}
    expected_env["JVM_OPTS"] = "-Xms256m -Xmx768m"
    actual_env = {entry.split("=", 1)[0]: entry.split("=", 1)[1] for entry in container["Config"]["Env"]}
    if actual_env != expected_env or container["Config"]["Entrypoint"] != ["sh", "-c", JAVA_ENTRYPOINT]:
        raise ValueError("Source environment or entrypoint differs from the fixed profile")
    return {"container": SOURCE, "volume": SOURCE_VOLUME, "image": IMAGE,
            "imageId": container["Image"], "command": container["Config"]["Cmd"],
            "entrypoint": container["Config"]["Entrypoint"], "jvmOptions": expected_env["JVM_OPTS"],
            "base": "http://127.0.0.1:8091"}


def backup():
    profile = source_profile()
    snapshot = ROOT / ".dev" / "m0-recovery-snapshot.json"
    if not snapshot.is_file():
        raise ValueError("Run m0_recovery_verify.py snapshot before the cold backup")
    run_id = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ") + "-" + uuid.uuid4().hex[:8]
    directory = RECOVERY / run_id
    directory.mkdir(parents=True, exist_ok=False)
    (directory / "snapshot.json").write_bytes(snapshot.read_bytes())
    (directory / "compose.dev.yaml").write_bytes((ROOT / "compose.dev.yaml").read_bytes())
    stop_attempted = False
    try:
        print("Stopping only the isolated source Halo for a consistent cold backup", flush=True)
        stop_attempted = True
        docker("stop", "--timeout", "30", SOURCE)
        state = json.loads(docker("inspect", SOURCE))[0]["State"]
        stopped_state = {key: state[key] for key in ("Status", "Running", "ExitCode", "OOMKilled", "FinishedAt")}
        write_json(directory / "stopped-state.json", stopped_state)
        if state["Running"]:
            raise RuntimeError("Source remained running; backup refused")
        if state["ExitCode"] not in (0, 143) or state["OOMKilled"]:
            raise RuntimeError("Source did not stop gracefully; inspect stopped-state.json before retrying")
        docker("run", "--rm", "--network", "none", "--entrypoint", "tar",
               "--mount", f"type=volume,source={SOURCE_VOLUME},target=/source,readonly",
               "--mount", f"type=bind,source={directory},target=/backup", IMAGE,
               "-czf", "/backup/halo-home.tar.gz", "-C", "/source", ".")
    finally:
        if stop_attempted:
            try:
                if not json.loads(docker("inspect", SOURCE))[0]["State"]["Running"]:
                    docker("start", SOURCE)
            except Exception as error:
                raise RuntimeError("Cannot confirm source Halo restarted; inspect qsl-m0-halo before continuing") from error
    archive = directory / "halo-home.tar.gz"
    with archive.open("rb") as stream:
        files = files_in_archive(stream)
    manifest = {"createdAt": datetime.now(timezone.utc).isoformat(), "runId": run_id,
                "source": profile, "archiveSha256": digest(archive), "archiveBytes": archive.stat().st_size,
                "stoppedState": stopped_state,
                "snapshotSha256": digest(directory / "snapshot.json"),
                "composeSha256": digest(directory / "compose.dev.yaml"), "files": files}
    write_json(directory / "manifest.json", manifest)
    write_json(POINTER, {"directory": str(directory), "runId": run_id, "stage": "backed-up"})
    ready(profile["base"])
    manifest["sourceReadyAt"] = datetime.now(timezone.utc).isoformat()
    write_json(directory / "manifest.json", manifest)
    print(f"PASS: cold backup saved to {directory}; {len(files)} files; sha256={manifest['archiveSha256']}")


def restore():
    pointer = json.loads(POINTER.read_text(encoding="utf-8"))
    directory = Path(pointer["directory"]).resolve()
    if directory.parent != RECOVERY.resolve() or pointer["stage"] != "backed-up":
        raise ValueError("Restore requires a new backup directly inside this workspace's .dev/recovery")
    manifest = json.loads((directory / "manifest.json").read_text(encoding="utf-8"))
    if manifest["source"]["image"] != IMAGE or manifest["runId"] != pointer["runId"]:
        raise ValueError("Backup profile does not match this experiment")
    for name, field in (("halo-home.tar.gz", "archiveSha256"), ("snapshot.json", "snapshotSha256"),
                        ("compose.dev.yaml", "composeSha256")):
        if digest(directory / name) != manifest[field]:
            raise ValueError(f"Backup checksum mismatch: {name}")
    with (directory / "halo-home.tar.gz").open("rb") as stream:
        if files_in_archive(stream) != manifest["files"]:
            raise ValueError("Archive entries differ from the recorded manifest")
    name = "qsl-m0-restore-" + manifest["runId"].lower()
    if name in docker("volume", "ls", "--format", "{{.Name}}").splitlines():
        raise ValueError("Restore volume already exists; existing data will not be overwritten")
    if name in docker("ps", "-a", "--format", "{{.Names}}").splitlines():
        raise ValueError("Restore container already exists")
    # Mark the allocated target before any write; a failed restore requires a fresh backup/run.
    pointer.update({"container": name, "volume": name, "stage": "restoring", "base": TARGET_BASE})
    write_json(POINTER, pointer)
    docker("volume", "create", "--label", f"qsl.m0.recovery={manifest['runId']}", name)
    docker("run", "--rm", "--network", "none", "--entrypoint", "sh",
           "--mount", f"type=volume,source={name},target=/restore",
           "--mount", f"type=bind,source={directory},target=/backup,readonly", IMAGE,
           "-c", 'test -z "$(ls -A /restore)" && tar -xzf /backup/halo-home.tar.gz -C /restore')
    restored = docker("run", "--rm", "--network", "none", "--entrypoint", "tar",
                      "--mount", f"type=volume,source={name},target=/restore,readonly", IMAGE,
                      "-czf", "-", "-C", "/restore", ".", binary=True)
    if files_in_archive(io.BytesIO(restored)) != manifest["files"]:
        raise ValueError("Restored file hashes differ from the cold backup; Halo was not started")
    docker("run", "-d", "--name", name, "--label", f"qsl.m0.recovery={manifest['runId']}",
           "--publish", "127.0.0.1:8092:8090", "--mount", f"type=volume,source={name},target=/root/.halo2",
           "--env", "JVM_OPTS=-Xms256m -Xmx768m", "--entrypoint", "sh", IMAGE,
           "-c", JAVA_ENTRYPOINT, "--halo.external-url=http://localhost:8092", *DATABASE_ARGUMENTS)
    ready(TARGET_BASE)
    pointer.update({"stage": "restored", "fileHashesMatchBeforeStartup": True,
                    "restoredAt": datetime.now(timezone.utc).isoformat()})
    write_json(POINTER, pointer)
    write_json(directory / "restore.json", pointer)
    print(f"PASS: restored {len(manifest['files'])} identical files into new volume {name}; source volume untouched")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("backup", "restore"))
    args = parser.parse_args()
    {"backup": backup, "restore": restore}[args.command]()


if __name__ == "__main__":
    main()
