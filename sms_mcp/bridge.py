"""ADB bridge client for the SMS MCP server.

The phone-side companion APK (com.smsmcp.bridge) exposes a ContentProvider that
is callable only by the adb shell user. Requests are base64-encoded JSON in the
"req" extra; results are written to a JSON file under the app's external files
directory and pulled with adb.
"""

from __future__ import annotations

import base64
import json
import os
import re
import shutil
import subprocess
import tempfile
import time
import uuid
from pathlib import Path

BRIDGE_AUTHORITY = "com.smsmcp.bridge"
BRIDGE_PACKAGE = "com.smsmcp.bridge"
REMOTE_BASE = "/storage/emulated/0/Android/data/com.smsmcp.bridge/files"
REMOTE_OUT = REMOTE_BASE + "/out"
REMOTE_IN = REMOTE_BASE + "/in"


class BridgeError(RuntimeError):
    """Raised when adb or the bridge provider cannot complete a request."""


def find_adb() -> str:
    for env_name in ("SMS_ADB", "ADB"):
        value = os.environ.get(env_name)
        if value and Path(value).exists():
            return value

    candidates: list[Path] = []
    for env_name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        base = os.environ.get(env_name)
        if base:
            candidates.append(Path(base) / "platform-tools" / "adb.exe")
    local = os.environ.get("LOCALAPPDATA")
    if local:
        candidates.append(Path(local) / "Android" / "Sdk" / "platform-tools" / "adb.exe")
    for candidate in candidates:
        if candidate.exists():
            return str(candidate)

    found = shutil.which("adb")
    if found:
        return found
    raise BridgeError("adb not found. Set SMS_ADB or ANDROID_HOME.")


def _run(args: list[str], timeout: int = 60) -> subprocess.CompletedProcess:
    try:
        return subprocess.run(args, capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired as exc:
        raise BridgeError(f"command timed out after {timeout}s: {' '.join(args)}") from exc


def detect_serial(adb: str) -> str:
    forced = os.environ.get("SMS_SERIAL")
    if forced:
        return forced

    proc = _run([adb, "devices"], timeout=30)
    devices: list[str] = []
    for line in proc.stdout.decode("utf-8", "replace").splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            devices.append(parts[0])
    if not devices:
        raise BridgeError(
            "No Android device is connected (adb devices shows none). "
            "Connect the phone with USB debugging enabled and authorize this PC."
        )
    return devices[0]


class Bridge:
    def __init__(self) -> None:
        self.adb = find_adb()
        self.serial = detect_serial(self.adb)

    # ------------------------------------------------------------ low level

    def _adb(self, args: list[str], timeout: int = 60) -> subprocess.CompletedProcess:
        return _run([self.adb, "-s", self.serial, *args], timeout=timeout)

    def call(self, method: str, req: dict | None = None, timeout: int = 120) -> dict:
        token = uuid.uuid4().hex
        payload = base64.b64encode(
            json.dumps(req or {}, ensure_ascii=False).encode("utf-8")
        ).decode("ascii")

        proc = self._adb(
            [
                "shell", "content", "call",
                "--uri", f"content://{BRIDGE_AUTHORITY}",
                "--method", method,
                "--arg", token,
                "--extra", f"req:s:{payload}",
            ],
            timeout=timeout,
        )
        output = proc.stdout.decode("utf-8", "replace")
        stderr = proc.stderr.decode("utf-8", "replace")

        if "SecurityException" in output + stderr:
            raise BridgeError("bridge rejected the caller (not the adb shell user)")
        if "does not exist" in output + stderr or "Unable to find provider" in output + stderr:
            raise BridgeError(
                f"bridge provider not installed: {BRIDGE_PACKAGE}. "
                "Run the install script (android/install.ps1)."
            )

        match = re.search(r"path=([^,}\]]+)", output)
        remote = match.group(1).strip() if match else f"{REMOTE_OUT}/{token}.json"

        local = Path(tempfile.gettempdir()) / f"smsmcp_{token}.json"
        pull = self._adb(["pull", remote, str(local)], timeout=timeout)
        if pull.returncode != 0 or not local.exists():
            raise BridgeError(
                "could not read the bridge result file. "
                f"remote={remote} stderr={pull.stderr.decode('utf-8', 'replace').strip()}"
            )

        try:
            data = json.loads(local.read_text(encoding="utf-8"))
        finally:
            local.unlink(missing_ok=True)
            self._adb(["shell", "rm", "-f", remote], timeout=20)

        if not data.get("ok", False):
            raise BridgeError(data.get("error") or f"bridge method failed: {method}")
        return data

    # --------------------------------------------------------------- files

    def push(self, local_path: str | Path, name: str | None = None) -> str:
        path = Path(local_path)
        if not path.exists():
            raise BridgeError(f"file not found: {path}")
        remote_name = name or f"{uuid.uuid4().hex}{path.suffix.lower()}"
        remote = f"{REMOTE_IN}/{remote_name}"
        proc = self._adb(["push", str(path), remote], timeout=300)
        if proc.returncode != 0:
            raise BridgeError(
                f"adb push failed: {proc.stderr.decode('utf-8', 'replace').strip()}"
            )
        return remote

    def pull(self, remote: str, local_path: str | Path) -> Path:
        local = Path(local_path)
        local.parent.mkdir(parents=True, exist_ok=True)
        proc = self._adb(["pull", remote, str(local)], timeout=300)
        if proc.returncode != 0 or not local.exists():
            raise BridgeError(
                f"adb pull failed: {proc.stderr.decode('utf-8', 'replace').strip()}"
            )
        return local

    def remove(self, remote: str) -> None:
        self._adb(["shell", "rm", "-f", remote], timeout=20)

    # -------------------------------------------------------------- results

    def wait_result(self, token: str, expected: int, timeout: int = 60) -> list[dict]:
        """Poll the send-result file until every part reported back."""
        deadline = time.time() + timeout
        events: list[dict] = []
        while time.time() < deadline:
            data = self.call("result", {"token": token}, timeout=60)
            events = data.get("events", [])
            if len(events) >= expected:
                return events
            time.sleep(1.5)
        return events
