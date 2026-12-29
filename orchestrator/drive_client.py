"""Hardened, zero-dependency HTTPS-only Google Drive API client (`drive.file` scope).

Security guarantees:
- Strict HTTPS-only host allowlist (oauth2.googleapis.com, www.googleapis.com, and
  *.googleusercontent.com strictly for validated media redirect hops).
- Manual redirect handling (max 3 hops) with RFC 9110 307/308 method/body preservation,
  relative Location resolution, and cross-host Authorization header stripping.
- Retry-After + exponential backoff for HTTP 429 / 5xx transient failures.
- Bounded streaming downloads (with on-the-fly SHA-256) and resumable/fixed-length uploads.
- Paginated Drive queries, oldest-folder convergence (`'root' in parents`), and rollback-safe
  1-backup rotation.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

ALLOWED_HOSTS = {"oauth2.googleapis.com", "www.googleapis.com"}
TOKEN_URL = "https://oauth2.googleapis.com/token"
FILES_URL = "https://www.googleapis.com/drive/v3/files"
UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files"
FOLDER_NAME = "Michael"

DRIVE_ID_RE = re.compile(r"\A[a-zA-Z0-9_-]{1,128}\Z")
SAFE_NAME_RE = re.compile(r"\A[a-zA-Z0-9._-]{1,128}\Z")
MAX_JSON_BYTES = 256 * 1024
MAX_REDIRECT_HOPS = 3


class DriveError(RuntimeError):
    """Sanitized Drive error (never contains OAuth tokens or secrets)."""


class DriveAuthError(DriveError):
    """Raised when Google rejects OAuth credentials (401/403/invalid_grant)."""


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_OPENER = urllib.request.build_opener(_NoRedirect)


def validate_url(url: str, allow_dl: bool = False) -> str:
    p = urllib.parse.urlsplit(url)
    host = (p.hostname or "").lower()
    if p.scheme != "https" or p.username or p.password or (p.port not in (None, 443)):
        raise DriveError("Blocked non-HTTPS or unsafe URL.")
    if host in ALLOWED_HOSTS or (allow_dl and host.endswith(".googleusercontent.com")):
        return host
    raise DriveError("Blocked disallowed remote host.")


def _parse_retry_after(val: str | None, attempt: int) -> float:
    if val:
        try:
            return min(30.0, max(1.0, float(val)))
        except ValueError:
            pass
    return min(30.0, float(2 ** attempt))


def open_with_redirects(
    url: str,
    headers: dict[str, str],
    method: str = "GET",
    data: Any = None,
    timeout: int = 60,
    retries: int = 3,
):
    """Opens HTTPS URL with host allowlist, cross-host auth stripping, 307/308 preservation, and backoff."""
    initial_host = validate_url(url, allow_dl=False)
    for attempt in range(retries + 1):
        cur = url
        cur_method = method
        cur_data = data
        if hasattr(cur_data, "seek"):
            cur_data.seek(0)
        for hop in range(MAX_REDIRECT_HOPS + 1):
            host = validate_url(cur, allow_dl=hop > 0)
            req_headers = {
                k: v for k, v in headers.items()
                if not (k.lower() == "authorization" and host != initial_host)
            }
            req = urllib.request.Request(cur, data=cur_data, headers=req_headers, method=cur_method)
            try:
                return _OPENER.open(req, timeout=timeout)
            except urllib.error.HTTPError as exc:
                code = exc.code
                loc = exc.headers.get("Location")
                retry_after = exc.headers.get("Retry-After")
                exc.close()
                if code in (301, 302, 303, 307, 308) and loc:
                    cur = urllib.parse.urljoin(cur, loc)
                    if code == 303 or (code in (301, 302) and cur_method not in ("GET", "HEAD")):
                        cur_method = "GET"
                        cur_data = None
                    elif hasattr(cur_data, "seek"):
                        cur_data.seek(0)
                    continue
                if code in (429, 500, 502, 503, 504) and attempt < retries:
                    time.sleep(_parse_retry_after(retry_after, attempt))
                    break
                if code in (401, 403):
                    raise DriveAuthError(f"Drive authorization rejected (HTTP {code}).") from None
                raise DriveError(f"Drive request failed (HTTP {code}).") from None
            except urllib.error.URLError:
                if attempt < retries:
                    time.sleep(_parse_retry_after(None, attempt))
                    break
                raise DriveError("Network error contacting Google Drive.") from None
        else:
            raise DriveError("Too many redirects from Google Drive.")
    raise DriveError("Exhausted retries contacting Google Drive.")


class DriveClient:
    def __init__(self, client_id: str, refresh_token: str, client_secret: str = "") -> None:
        self._client_id = client_id.strip()
        self._client_secret = client_secret.strip()
        self._refresh_token = refresh_token.strip()
        self._access_token: str | None = None
        self._token_expires_at: float = 0.0

    def _bearer(self) -> str:
        now = time.monotonic()
        if self._access_token and now < self._token_expires_at:
            return self._access_token
        params = {
            "grant_type": "refresh_token",
            "client_id": self._client_id,
            "refresh_token": self._refresh_token,
        }
        if self._client_secret:
            params["client_secret"] = self._client_secret
        body = urllib.parse.urlencode(params).encode("utf-8")
        try:
            with open_with_redirects(
                TOKEN_URL,
                {"Content-Type": "application/x-www-form-urlencoded"},
                method="POST",
                data=body,
                retries=2,
            ) as resp:
                raw = resp.read(32 * 1024 + 1)
        except DriveError as exc:
            if "HTTP 400" in str(exc):
                raise DriveAuthError("OAuth refresh token expired or revoked. Run oauth-setup.") from None
            raise
        if len(raw) > 32 * 1024:
            raise DriveError("Token response exceeded size cap.")
        parsed = json.loads(raw.decode("utf-8"))
        tok = parsed.get("access_token")
        exp = parsed.get("expires_in", 3600)
        if not isinstance(tok, str) or not tok:
            raise DriveAuthError("OAuth token response missing access_token.")
        ttl = max(60, int(exp) - 60) if isinstance(exp, (int, float)) else 300
        self._access_token = tok
        self._token_expires_at = now + ttl
        return tok

    def clear_token_cache(self) -> None:
        self._access_token = None
        self._token_expires_at = 0.0

    def _auth_headers(self) -> dict[str, str]:
        return {"Authorization": f"Bearer {self._bearer()}"}

    def find_or_create_folder(self, name: str = FOLDER_NAME) -> str:
        if not SAFE_NAME_RE.fullmatch(name):
            raise ValueError("Unsafe folder name.")
        q = urllib.parse.quote(
            f"name = '{name}' and mimeType = 'application/vnd.google-apps.folder' and 'root' in parents and trashed = false"
        )
        with open_with_redirects(
            f"{FILES_URL}?q={q}&orderBy=createdTime&fields=files(id)&pageSize=10",
            self._auth_headers(),
        ) as resp:
            files = json.loads(resp.read(MAX_JSON_BYTES).decode("utf-8")).get("files", [])
        if files:
            fid = str(files[0].get("id", ""))
            if not DRIVE_ID_RE.fullmatch(fid):
                raise DriveError("Invalid folder ID returned.")
            return fid

        meta = json.dumps({
            "name": name,
            "mimeType": "application/vnd.google-apps.folder",
            "parents": ["root"],
        }).encode("utf-8")
        headers = {**self._auth_headers(), "Content-Type": "application/json"}
        with open_with_redirects(f"{FILES_URL}?fields=id", headers, method="POST", data=meta) as resp:
            fid = str(json.loads(resp.read(MAX_JSON_BYTES).decode("utf-8")).get("id", ""))
        if not DRIVE_ID_RE.fullmatch(fid):
            raise DriveError("Failed to create Michael Drive folder.")
        return fid

    def list_files_named(self, folder_id: str, name: str) -> list[str]:
        if not DRIVE_ID_RE.fullmatch(folder_id) or not SAFE_NAME_RE.fullmatch(name):
            raise ValueError("Unsafe Drive lookup parameter.")
        query = f"name = '{name}' and '{folder_id}' in parents and trashed = false"
        ids: list[str] = []
        page_token: str | None = None
        for _ in range(20):
            q_enc = urllib.parse.quote(query)
            url = f"{FILES_URL}?q={q_enc}&orderBy=modifiedTime%20desc&fields=nextPageToken,files(id)&pageSize=50"
            if page_token:
                url += f"&pageToken={urllib.parse.quote(page_token)}"
            with open_with_redirects(url, self._auth_headers()) as resp:
                obj = json.loads(resp.read(MAX_JSON_BYTES).decode("utf-8"))
            for f in obj.get("files", []):
                fid = str(f.get("id", ""))
                if DRIVE_ID_RE.fullmatch(fid):
                    ids.append(fid)
            page_token = obj.get("nextPageToken")
            if not page_token:
                break
        return ids

    def find_file(self, folder_id: str, name: str) -> str | None:
        ids = self.list_files_named(folder_id, name)
        return ids[0] if ids else None

    def download_bytes(self, file_id: str, max_bytes: int) -> bytes:
        if not DRIVE_ID_RE.fullmatch(file_id):
            raise ValueError("Unsafe Drive fileId.")
        with open_with_redirects(f"{FILES_URL}/{file_id}?alt=media", self._auth_headers()) as resp:
            data = resp.read(max_bytes + 1)
        if len(data) > max_bytes:
            raise DriveError("Remote file exceeded maximum allowed size.")
        return data

    def download_to_file_sha256(self, file_id: str, dst: Path, max_bytes: int) -> str:
        if not DRIVE_ID_RE.fullmatch(file_id):
            raise ValueError("Unsafe Drive fileId.")
        hasher = hashlib.sha256()
        total = 0
        with open_with_redirects(f"{FILES_URL}/{file_id}?alt=media", self._auth_headers(), timeout=180) as resp:
            with dst.open("wb") as out:
                while True:
                    chunk = resp.read(65_536)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > max_bytes:
                        raise DriveError("Downloaded file exceeded size limit.")
                    hasher.update(chunk)
                    out.write(chunk)
                out.flush()
                os.fsync(out.fileno())
        return hasher.hexdigest()

    def upload_bytes_in_place(self, folder_id: str, name: str, data: bytes) -> str:
        if not DRIVE_ID_RE.fullmatch(folder_id) or not SAFE_NAME_RE.fullmatch(name):
            raise ValueError("Unsafe upload target.")
        existing_ids = self.list_files_named(folder_id, name)
        if existing_ids:
            target = existing_ids[0]
            headers = {
                **self._auth_headers(),
                "Content-Type": "application/octet-stream",
                "Content-Length": str(len(data)),
            }
            with open_with_redirects(
                f"{UPLOAD_URL}/{target}?uploadType=media",
                headers,
                method="PATCH",
                data=data,
                timeout=120,
            ) as resp:
                resp.read(4096)
            for dup in existing_ids[1:]:
                self.delete_file(dup)
            return target

        meta = json.dumps({"name": name, "parents": [folder_id]}).encode("utf-8")
        init_headers = {
            **self._auth_headers(),
            "Content-Type": "application/json; charset=UTF-8",
            "X-Upload-Content-Type": "application/octet-stream",
            "X-Upload-Content-Length": str(len(data)),
        }
        with open_with_redirects(
            f"{UPLOAD_URL}?uploadType=resumable&fields=id", init_headers, method="POST", data=meta
        ) as resp:
            upload_uri = resp.headers.get("Location")
        if not upload_uri:
            raise DriveError("Drive resumable upload did not return Location URI.")
        validate_url(upload_uri, allow_dl=False)
        with open_with_redirects(
            upload_uri,
            {"Content-Type": "application/octet-stream", "Content-Length": str(len(data))},
            method="PUT",
            data=data,
            timeout=120,
        ) as resp:
            fid = str(json.loads(resp.read(MAX_JSON_BYTES).decode("utf-8")).get("id", ""))
        if not DRIVE_ID_RE.fullmatch(fid):
            raise DriveError("Upload response missing valid file ID.")
        return fid

    def rename_file(self, file_id: str, new_name: str) -> None:
        if not DRIVE_ID_RE.fullmatch(file_id) or not SAFE_NAME_RE.fullmatch(new_name):
            raise ValueError("Unsafe rename parameters.")
        meta = json.dumps({"name": new_name}).encode("utf-8")
        headers = {**self._auth_headers(), "Content-Type": "application/json"}
        with open_with_redirects(f"{FILES_URL}/{file_id}", headers, method="PATCH", data=meta) as resp:
            resp.read(4096)

    def delete_file(self, file_id: str) -> None:
        if not DRIVE_ID_RE.fullmatch(file_id):
            raise ValueError("Unsafe delete fileId.")
        with open_with_redirects(f"{FILES_URL}/{file_id}", self._auth_headers(), method="DELETE") as resp:
            resp.read(1024)

    def upload_with_single_backup(
        self,
        folder_id: str,
        active_name: str,
        backup_name: str,
        data: bytes,
    ) -> str:
        """Uploads to staging first, then rotates active -> single backup with rollback on failure."""
        staging_name = f"{active_name}.staging"
        if not SAFE_NAME_RE.fullmatch(staging_name):
            staging_name = f"tmp_{os.urandom(4).hex()}_{active_name}"[:120]
        staging_id = self.upload_bytes_in_place(folder_id, staging_name, data)
        old_actives = self.list_files_named(folder_id, active_name)
        promoted_backup_id: str | None = None
        for old_bak in self.list_files_named(folder_id, backup_name):
            self.delete_file(old_bak)
        if old_actives:
            self.rename_file(old_actives[0], backup_name)
            promoted_backup_id = old_actives[0]
            for extra in old_actives[1:]:
                self.delete_file(extra)
        try:
            self.rename_file(staging_id, active_name)
        except Exception:
            if promoted_backup_id:
                try:
                    self.rename_file(promoted_backup_id, active_name)
                except Exception:
                    pass
            raise
        return staging_id
