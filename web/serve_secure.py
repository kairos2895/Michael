#!/usr/bin/env python3
"""Minimal loopback-only server for the Michael Web PWA with HTTP security headers
and out-of-band launch-token-protected local orchestrator endpoints.

Security guarantees:
- Serves ONLY an explicit allowlist of static shell assets (no directory listing, .py, symlinks).
- Overrides do_HEAD() -> 405 so unallowlisted paths cannot be probed.
- Strictly binds to 127.0.0.1 and validates Host header on EVERY request.
- Requires an out-of-band per-launch CSPRNG token (`#token=<launch_token>` printed at startup)
  on ALL `/api/*` endpoints (including `/api/csrf` and `/api/status`) so no unauthenticated
  local process or shared-OS user can steal CSRF tokens, read personaTag, or abuse quotas.
- Enforces `Origin == http://<Host>`, `Sec-Fetch-Site == same-origin`, ASCII Content-Length,
  30s socket timeout, outbox file/byte caps, single-concurrency upload semaphore, and cooldowns.
- `/api/upload-web-outbox` validates the 57-byte `MCL1` header and configured personaTag.
"""

from __future__ import annotations

import functools
import hmac
import http.server
import json
import pathlib
import re
import secrets
import struct
import sys
import threading
import time
import urllib.parse

WEB_DIR = pathlib.Path(__file__).resolve().parent
ROOT_DIR = WEB_DIR.parent
if str(ROOT_DIR) not in sys.path:
    sys.path.insert(0, str(ROOT_DIR))

from orchestrator import sync_and_train as orch  # noqa: E402

CSP = (
    "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self'; "
    "connect-src 'self' http://127.0.0.1:* http://localhost:* http://[::1]:*; "
    "object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'none';"
)
ALLOWED_FILES = {
    "/": "index.html",
    "/index.html": "index.html",
    "/styles.css": "styles.css",
    "/crypto.js": "crypto.js",
    "/prompts.js": "prompts.js",
    "/app.js": "app.js",
    "/manifest.webmanifest": "manifest.webmanifest",
    "/sw.js": "sw.js",
    "/assets/icon.svg": "assets/icon.svg",
    "/assets/icon_maskable.svg": "assets/icon_maskable.svg",
    "/assets/art_mirror_hero.svg": "assets/art_mirror_hero.svg",
    "/assets/art_clone_orbs.svg": "assets/art_clone_orbs.svg",
}

HEX16_RE = re.compile(r"\A[a-f0-9]{16}\Z")
ASCII_DIGITS_RE = re.compile(r"\A[0-9]+\Z")
MCL1_HEADER_FMT = ">4sBI32s12sI"
MCL1_HEADER_SIZE = struct.calcsize(MCL1_HEADER_FMT)  # 57
MCL1_TAG_SIZE = 16
MCL1_MAX_PAYLOAD = 16 * 1024 * 1024
MCL1_MAX_ENVELOPE = 20 * 1024 * 1024
OUTBOX_MAX_FILES = 4
OUTBOX_MAX_TOTAL_BYTES = 25 * 1024 * 1024
SYNC_COOLDOWN_S = 10.0
TRAIN_COOLDOWN_S = 60.0


def validate_mcl1_envelope_header(blob: bytes) -> None:
    if not (MCL1_HEADER_SIZE + MCL1_TAG_SIZE <= len(blob) <= MCL1_MAX_ENVELOPE):
        raise ValueError("Encrypted outbox size is out of bounds.")
    magic, version, iterations, _salt, _iv, payload_len = struct.unpack(
        MCL1_HEADER_FMT, blob[:MCL1_HEADER_SIZE]
    )
    if magic != b"MCL1" or version != 1:
        raise ValueError("Only MCL1 v1 encrypted envelopes are accepted.")
    if not (100_000 <= iterations <= 2_000_000):
        raise ValueError("Unsupported MCL1 KDF iteration count.")
    if payload_len > MCL1_MAX_PAYLOAD or len(blob) != MCL1_HEADER_SIZE + payload_len + MCL1_TAG_SIZE:
        raise ValueError("MCL1 envelope length does not match header.")


class ApiContext:
    def __init__(self, launch_token: str | None = None) -> None:
        self.launch_token = launch_token or secrets.token_urlsafe(32)
        self.csrf_token = secrets.token_urlsafe(32)
        self.job_lock = threading.Lock()
        self.job_running = False
        self.upload_sem = threading.Semaphore(1)
        self.last_sync_req = 0.0
        self.last_train_req = 0.0

    def start_job(self, target_fn) -> bool:
        with self.job_lock:
            if self.job_running:
                return False
            self.job_running = True

        def _runner() -> None:
            try:
                target_fn()
            except Exception:
                pass
            finally:
                with self.job_lock:
                    self.job_running = False

        t = threading.Thread(target=_runner, daemon=True)
        t.start()
        return True


def _check_outbox_quota(target_path: pathlib.Path, incoming_len: int) -> None:
    d = orch.web_outbox_dir()
    files = [p for p in d.iterdir() if p.is_file() and not p.is_symlink()]
    total = sum(p.stat().st_size for p in files if p != target_path) + incoming_len
    distinct_count = len({p.name for p in files} | {target_path.name})
    if distinct_count > OUTBOX_MAX_FILES or total > OUTBOX_MAX_TOTAL_BYTES:
        raise ValueError("Local outbox quota exceeded.")


def make_handler(port: int, api_ctx: ApiContext | None = None):
    allowed_hosts = {f"127.0.0.1:{port}", f"localhost:{port}", f"[::1]:{port}"}
    ctx = api_ctx or ApiContext()

    class SecureHandler(http.server.SimpleHTTPRequestHandler):
        timeout = 30
        _is_api_request = False

        def end_headers(self) -> None:
            self.send_header("Content-Security-Policy", CSP)
            self.send_header("X-Frame-Options", "DENY")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("Permissions-Policy", "camera=(), microphone=(), geolocation=()")
            self.send_header("Cross-Origin-Opener-Policy", "same-origin")
            self.send_header("Cross-Origin-Resource-Policy", "same-origin")
            self.send_header("Cache-Control", "no-store" if self._is_api_request else "no-cache")
            super().end_headers()

        def log_message(self, format: str, *args) -> None:
            return

        def list_directory(self, path):
            self.send_error(403, "Directory listing disabled")
            return None

        def _check_host(self) -> str | None:
            host = (self.headers.get("Host") or "").strip().lower()
            if host not in allowed_hosts:
                self.send_error(403, "Invalid Host header")
                return None
            return host

        def _check_same_origin_get(self, host: str) -> bool:
            sfs = (self.headers.get("Sec-Fetch-Site") or "").strip().lower()
            origin = (self.headers.get("Origin") or "").strip().lower()
            if sfs != "same-origin":
                self._send_json(403, {"error": "Cross-origin API access blocked."})
                return False
            if origin and origin != f"http://{host}":
                self._send_json(403, {"error": "Origin mismatch."})
                return False
            launch = self.headers.get("X-Michael-Launch") or ""
            if not hmac.compare_digest(launch, ctx.launch_token):
                self._send_json(403, {"error": "Open the tokenized URL printed by serve_secure.py."})
                return False
            return True

        def _check_csrf_post(self, host: str) -> bool:
            sfs = (self.headers.get("Sec-Fetch-Site") or "").strip().lower()
            origin = (self.headers.get("Origin") or "").strip().lower()
            if origin != f"http://{host}" or sfs != "same-origin":
                self._send_json(403, {"error": "Blocked cross-origin request."})
                return False
            launch = self.headers.get("X-Michael-Launch") or ""
            token = self.headers.get("X-Michael-Token") or ""
            if not hmac.compare_digest(launch, ctx.launch_token) or not hmac.compare_digest(token, ctx.csrf_token):
                self._send_json(403, {"error": "Invalid launch or CSRF token."})
                return False
            return True

        def _read_exact_body(self, min_bytes: int, max_bytes: int) -> bytes | None:
            cl_raw = self.headers.get("Content-Length")
            te = (self.headers.get("Transfer-Encoding") or "").strip().lower()
            if te:
                self._send_json(400, {"error": "Transfer-Encoding not allowed."})
                return None
            if cl_raw is None or not ASCII_DIGITS_RE.fullmatch(cl_raw):
                self._send_json(411, {"error": "Valid ASCII Content-Length required."})
                return None
            length = int(cl_raw)
            if not (min_bytes <= length <= max_bytes):
                self._send_json(413 if length > max_bytes else 400, {"error": "Invalid request body size."})
                return None
            try:
                body = self.rfile.read(length)
            except (TimeoutError, OSError):
                self._send_json(408, {"error": "Request body timed out."})
                return None
            if len(body) != length:
                self._send_json(400, {"error": "Truncated request body."})
                return None
            return body

        def _send_json(self, code: int, payload: dict) -> None:
            raw = json.dumps(payload).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self) -> None:
            path = urllib.parse.urlsplit(self.path).path
            host = self._check_host()
            if host is None:
                return
            if path.startswith("/api/"):
                self._is_api_request = True
                if not self._check_same_origin_get(host):
                    return
                if path == "/api/csrf":
                    self._send_json(200, {"token": ctx.csrf_token})
                    return
                if path == "/api/status":
                    st = orch.get_safe_status()
                    with ctx.job_lock:
                        st["running"] = bool(st.get("running") or ctx.job_running)
                    self._send_json(200, st)
                    return
                self._send_json(404, {"error": "Unknown API endpoint."})
                return

            rel = ALLOWED_FILES.get(path)
            if rel is None:
                self.send_error(404, "Not found")
                return
            raw_target = WEB_DIR / rel
            if raw_target.is_symlink():
                self.send_error(404, "Not found")
                return
            target = raw_target.resolve()
            if not target.is_file() or WEB_DIR not in target.parents:
                self.send_error(404, "Not found")
                return
            self.path = "/" + rel
            super().do_GET()

        def do_POST(self) -> None:
            path = urllib.parse.urlsplit(self.path).path
            self._is_api_request = True
            host = self._check_host()
            if host is None:
                return
            if not path.startswith("/api/"):
                self.send_error(405, "Method not allowed")
                return
            if not self._check_csrf_post(host):
                return

            if path == "/api/upload-web-outbox":
                if not ctx.upload_sem.acquire(blocking=False):
                    self._send_json(429, {"error": "Another outbox upload is in progress."})
                    return
                try:
                    ct = (self.headers.get("Content-Type") or "").lower()
                    if not ct.startswith("application/octet-stream"):
                        self._send_json(415, {"error": "Expected application/octet-stream."})
                        return
                    tag = (self.headers.get("X-Persona-Tag") or "").strip().lower()
                    if not HEX16_RE.fullmatch(tag):
                        self._send_json(400, {"error": "Invalid X-Persona-Tag header."})
                        return
                    configured_tag = orch.load_status().get("personaTag")
                    if configured_tag and tag != configured_tag:
                        self._send_json(403, {"error": "Browser persona does not match configured orchestrator persona."})
                        return
                    blob = self._read_exact_body(MCL1_HEADER_SIZE + MCL1_TAG_SIZE, MCL1_MAX_ENVELOPE)
                    if blob is None:
                        return
                    try:
                        validate_mcl1_envelope_header(blob)
                        out_path = orch.web_outbox_path(tag)
                        _check_outbox_quota(out_path, len(blob))
                        orch._atomic_write_bytes(out_path, blob)
                    except ValueError as exc:
                        self._send_json(400, {"error": str(exc)})
                        return
                    self._send_json(200, {"ok": True, "bytes": len(blob)})
                    return
                finally:
                    ctx.upload_sem.release()

            if path == "/api/sync":
                body = self._read_exact_body(0, 256)
                if body is None:
                    return
                now = time.monotonic()
                if now - ctx.last_sync_req < SYNC_COOLDOWN_S:
                    self._send_json(429, {"error": "Sync cooldown active — wait a few seconds."})
                    return
                if not orch.is_configured():
                    self._send_json(400, {"error": "Run orchestrator/sync_and_train.py oauth-setup first."})
                    return
                ctx.last_sync_req = now
                if not ctx.start_job(orch.run_sync):
                    self._send_json(409, {"error": "A sync or train job is already running."})
                    return
                self._send_json(202, {"ok": True, "state": "syncing"})
                return

            if path == "/api/train":
                body = self._read_exact_body(0, 256)
                if body is None:
                    return
                force = False
                if body.strip():
                    try:
                        parsed = json.loads(body.decode("utf-8"))
                    except Exception:
                        self._send_json(400, {"error": "Invalid JSON body."})
                        return
                    if not isinstance(parsed, dict) or ("force" in parsed and type(parsed["force"]) is not bool):
                        self._send_json(400, {"error": "Invalid train parameters."})
                        return
                    force = bool(parsed.get("force", False))
                now = time.monotonic()
                if now - ctx.last_train_req < TRAIN_COOLDOWN_S:
                    self._send_json(429, {"error": "Train cooldown active (60s)."})
                    return
                if not orch.is_configured():
                    self._send_json(400, {"error": "Run orchestrator/sync_and_train.py oauth-setup first."})
                    return
                ctx.last_train_req = now
                if not ctx.start_job(lambda: orch.run_train(force=force)):
                    self._send_json(409, {"error": "A sync or train job is already running."})
                    return
                self._send_json(202, {"ok": True, "state": "training"})
                return

            self._send_json(404, {"error": "Unknown API endpoint."})

        def do_HEAD(self) -> None:
            self.send_error(405, "Method not allowed")

        def do_PUT(self) -> None:
            self.send_error(405, "Method not allowed")

        def do_DELETE(self) -> None:
            self.send_error(405, "Method not allowed")

        def do_PATCH(self) -> None:
            self.send_error(405, "Method not allowed")

        def do_OPTIONS(self) -> None:
            self.send_error(405, "Method not allowed")

    return functools.partial(SecureHandler, directory=str(WEB_DIR))


def main() -> None:
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8000
    api_ctx = ApiContext()
    with http.server.ThreadingHTTPServer(("127.0.0.1", port), make_handler(port, api_ctx)) as httpd:
        print("Serving Michael Web PWA (loopback + out-of-band launch token + CSRF).")
        print(f"Open: http://127.0.0.1:{port}/#token={api_ctx.launch_token}")
        httpd.serve_forever()


if __name__ == "__main__":
    main()
