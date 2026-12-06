#!/usr/bin/env python3
"""
NoteDrop receiver: accepts files from the NoteDrop Android app over the home network.

- Advertises itself on the LAN via Bonjour (_notedrop._tcp) so the phone finds it automatically.
- Requires a shared token (generated on first run, stored in ~/.notedrop/token).
- Saves files into ~/NoteDrop (override with --dir), keeping the folder structure sent by the app.

Usage:
    python3 receiver.py                 # default port 8765, saves to ~/NoteDrop
    python3 receiver.py --dir ~/Notes --port 9000
    python3 receiver.py --show-token
"""
import argparse
import hashlib
import json
import os
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import urllib.parse
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

CONFIG_DIR = Path.home() / ".notedrop"
TOKEN_FILE = CONFIG_DIR / "token"
SERVICE_TYPE = "_notedrop._tcp"
MAX_BYTES = 512 * 1024 * 1024  # 512 MiB per file


def load_token() -> str:
    CONFIG_DIR.mkdir(mode=0o700, exist_ok=True)
    if TOKEN_FILE.exists():
        return TOKEN_FILE.read_text().strip()
    token = secrets.token_hex(4).upper()  # 8 chars: easy to type on the tablet
    TOKEN_FILE.write_text(token)
    TOKEN_FILE.chmod(0o600)
    return token


def safe_relpath(raw: str) -> Path | None:
    """Turn the client-supplied path into a safe relative path (no .., no absolute)."""
    raw = urllib.parse.unquote(raw).replace("\\", "/")
    parts = [p for p in raw.split("/") if p not in ("", ".", "..")]
    if not parts:
        return None
    parts = [p.replace("\x00", "")[:200] for p in parts]
    return Path(*parts)


def sha256_of(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def make_handler(root: Path, token: str):
    class Handler(BaseHTTPRequestHandler):
        server_version = "NoteDrop/1.0"

        def _json(self, code: int, obj: dict):
            body = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _authorized(self) -> bool:
            if secrets.compare_digest(self.headers.get("X-NoteDrop-Token", ""), token):
                return True
            self._json(401, {"error": "bad token"})
            return False

        def do_GET(self):
            if self.path == "/ping":
                if self._authorized():
                    self._json(200, {"ok": True, "host": socket.gethostname()})
            else:
                self._json(404, {"error": "not found"})

        def do_PUT(self):
            if not self.path.startswith("/upload/"):
                return self._json(404, {"error": "not found"})
            if not self._authorized():
                return
            rel = safe_relpath(self.path[len("/upload/"):])
            if rel is None:
                return self._json(400, {"error": "bad path"})
            try:
                length = int(self.headers.get("Content-Length", "-1"))
            except ValueError:
                length = -1
            if length < 0 or length > MAX_BYTES:
                return self._json(411 if length < 0 else 413, {"error": "bad length"})

            dest = (root / rel).resolve()
            if root not in dest.parents:
                return self._json(400, {"error": "bad path"})
            dest.parent.mkdir(parents=True, exist_ok=True)

            tmp = dest.with_name(f".{dest.name}.part")
            h = hashlib.sha256()
            remaining = length
            with tmp.open("wb") as f:
                while remaining > 0:
                    chunk = self.rfile.read(min(1 << 20, remaining))
                    if not chunk:
                        break
                    f.write(chunk)
                    h.update(chunk)
                    remaining -= len(chunk)
            if remaining:
                tmp.unlink(missing_ok=True)
                return self._json(400, {"error": "incomplete upload"})

            digest = h.hexdigest()
            expected = self.headers.get("X-NoteDrop-SHA256")
            if expected and expected.lower() != digest:
                tmp.unlink(missing_ok=True)
                return self._json(400, {"error": "checksum mismatch"})

            # Same content already there: nothing to do. Different content: keep the old one,
            # except for notes made in the app (Notes/...), which are re-exported on every edit.
            if dest.exists():
                if sha256_of(dest) == digest:
                    tmp.unlink()
                    return self._json(200, {"ok": True, "saved": str(rel), "duplicate": True})
            if dest.exists() and rel.parts[0] != "Notes":
                stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
                shutil.move(dest, dest.with_name(f"{dest.stem} (old {stamp}){dest.suffix}"))
            os.replace(tmp, dest)
            print(f"[{datetime.now():%H:%M:%S}] received {rel} ({length:,} bytes) from {self.client_address[0]}", flush=True)
            self._json(200, {"ok": True, "saved": str(rel)})

        def do_DELETE(self):
            """Removed or renamed notes: move the Mac copy into _Deleted/ (never erase it)."""
            if not self.path.startswith("/upload/"):
                return self._json(404, {"error": "not found"})
            if not self._authorized():
                return
            rel = safe_relpath(self.path[len("/upload/"):])
            if rel is None or rel.parts[0] == "_Deleted":
                return self._json(400, {"error": "bad path"})
            src = (root / rel).resolve()
            if root not in src.parents:
                return self._json(400, {"error": "bad path"})
            if not src.is_file():
                return self._json(404, {"error": "not found"})
            dest = root / "_Deleted" / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            if dest.exists():
                stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
                dest = dest.with_name(f"{dest.stem} ({stamp}){dest.suffix}")
            shutil.move(src, dest)
            # Tidy up folders left empty.
            parent = src.parent
            while parent != root and not any(parent.iterdir()):
                parent.rmdir()
                parent = parent.parent
            print(f"[{datetime.now():%H:%M:%S}] moved {rel} to _Deleted/", flush=True)
            self._json(200, {"ok": True, "moved": str(rel)})

        def log_message(self, fmt, *args):
            pass  # keep the console quiet; uploads are logged above

    return Handler


def lan_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def main():
    ap = argparse.ArgumentParser(description="Receive files from the NoteDrop Android app.")
    ap.add_argument("--dir", default=str(Path.home() / "NoteDrop"), help="where to save files")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--show-token", action="store_true", help="print the pairing code and exit")
    ap.add_argument("--no-bonjour", action="store_true", help="don't advertise on the network")
    args = ap.parse_args()

    token = load_token()
    if args.show_token:
        print(token)
        return

    root = Path(args.dir).expanduser().resolve()
    root.mkdir(parents=True, exist_ok=True)

    server = ThreadingHTTPServer(("0.0.0.0", args.port), make_handler(root, token))

    bonjour = None
    if not args.no_bonjour and shutil.which("dns-sd"):
        name = f"NoteDrop on {socket.gethostname().split('.')[0]}"
        bonjour = subprocess.Popen(
            ["dns-sd", "-R", name, SERVICE_TYPE, "local", str(args.port), f"ip={lan_ip()}"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )

    print("NoteDrop receiver running")
    print(f"  Saving to:    {root}")
    print(f"  Address:      {lan_ip()}:{args.port}")
    print(f"  Pairing code: {token}   (enter this in the app)")
    print(f"  Bonjour:      {'advertising ' + SERVICE_TYPE if bonjour else 'off'}")
    print("Press Ctrl+C to stop.", flush=True)

    # Treat kill / closing the terminal like Ctrl+C so the Bonjour advert is always withdrawn.
    def _stop(signum, frame):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, _stop)
    signal.signal(signal.SIGHUP, _stop)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
        if bonjour:
            bonjour.terminate()


if __name__ == "__main__":
    sys.exit(main())
