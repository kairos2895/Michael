#!/usr/bin/env python3
"""Automated daily Drive sync, encrypted cross-device merge, Kaggle GPU trigger,
and ECDSA-P256 / SHA-256-verified adapter updater with strictly 1 backup copy.

Security guarantees:
- Credentials are sealed with Windows DPAPI (CryptProtectData, bound to your Windows user)
  at orchestrator/.state/creds.dpapi — never plaintext JSON on disk.
- Generates an asymmetric ECDSA P-256 keypair once during `oauth-setup`:
  Android receives ONLY the public SPKI key (zero passphrase-derived bits on Drive or phone).
- OS advisory locking (msvcrt.locking / fcntl.flock) prevents overlapping runs without
  stale-unlink races.
- Atomic outbox claim prevents TOCTOU loss when Web PWA stages a newer snapshot mid-sync.
- Verifies ECDSA P-256 manifest signature + 24h clock-skew cap + anti-rollback + encSha256 +
  every MCA1 chunk tag + adapterSha256 before rotating active.gguf <-> backup.gguf.
"""

from __future__ import annotations

import argparse
import base64
import ctypes
import hashlib
import hmac
import http.server
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import webbrowser
from contextlib import contextmanager
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any

ROOT_DIR = Path(__file__).resolve().parent.parent
TRAINING_DIR = ROOT_DIR / "training"
KAGGLE_DIR = TRAINING_DIR / "kaggle"
STATE_DIR = Path(__file__).resolve().parent / ".state"
ADAPTERS_DIR = ROOT_DIR / "adapters"
CREDS_FILE = STATE_DIR / "creds.dpapi"
STATUS_FILE = STATE_DIR / "status.json"
LOCK_FILE = STATE_DIR / "run.lock"

sys.path.insert(0, str(TRAINING_DIR))
import crypto_envelope as ce  # noqa: E402
import dataset_builder as db  # noqa: E402

try:
    from orchestrator import bundle_kaggle, drive_client
except ImportError:
    import bundle_kaggle  # type: ignore[no-redef]
    import drive_client  # type: ignore[no-redef]

HEX16_RE = re.compile(r"\A[a-f0-9]{16}\Z")
HEX64_RE = re.compile(r"\A[a-f0-9]{64}\Z")
VERSION_RE = re.compile(r"\A[a-zA-Z0-9._-]{1,32}\Z")
KERNEL_SLUG_RE = re.compile(r"\A[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}/[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}\Z")
ALLOWED_BASE_MODEL = "Qwen3-4B"
MIN_TRAIN_ANSWERS = 10
MIN_NEW_ANSWERS_FOR_AUTO_TRAIN = 10
MAX_CREDS_FILE_BYTES = 16 * 1024
DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file"
AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
TOKEN_URL = "https://oauth2.googleapis.com/token"
MAX_MANIFEST_BYTES = 256 * 1024

_running_local = threading.Event()


# ---------------------------------------------------------------------------
# Windows DPAPI secret storage (zero extra deps, bound to current OS user)
# ---------------------------------------------------------------------------
if os.name == "nt":
    import msvcrt
    from ctypes import wintypes

    class _DATA_BLOB(ctypes.Structure):
        _fields_ = [("cbData", wintypes.DWORD), ("pbData", ctypes.POINTER(ctypes.c_char))]

    _crypt32 = ctypes.windll.crypt32
    _kernel32 = ctypes.windll.kernel32
    _crypt32.CryptProtectData.argtypes = [
        ctypes.POINTER(_DATA_BLOB),
        wintypes.LPCWSTR,
        ctypes.POINTER(_DATA_BLOB),
        ctypes.c_void_p,
        ctypes.c_void_p,
        wintypes.DWORD,
        ctypes.POINTER(_DATA_BLOB),
    ]
    _crypt32.CryptProtectData.restype = wintypes.BOOL
    _crypt32.CryptUnprotectData.argtypes = [
        ctypes.POINTER(_DATA_BLOB),
        ctypes.POINTER(wintypes.LPWSTR),
        ctypes.POINTER(_DATA_BLOB),
        ctypes.c_void_p,
        ctypes.c_void_p,
        wintypes.DWORD,
        ctypes.POINTER(_DATA_BLOB),
    ]
    _crypt32.CryptUnprotectData.restype = wintypes.BOOL
    _kernel32.LocalFree.argtypes = [ctypes.c_void_p]
    _kernel32.LocalFree.restype = ctypes.c_void_p
else:
    import fcntl


def _dpapi_protect(plaintext: bytes) -> bytes:
    if os.name != "nt":
        raise RuntimeError(
            "DPAPI secret storage is Windows-only. Supply MICHAEL_* environment variables instead."
        )
    buf = ctypes.create_string_buffer(plaintext, len(plaintext))
    blob_in = _DATA_BLOB(len(plaintext), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))
    blob_out = _DATA_BLOB()
    if not _crypt32.CryptProtectData(ctypes.byref(blob_in), "MichaelSync", None, None, None, 0x1, ctypes.byref(blob_out)):
        raise RuntimeError("Windows DPAPI CryptProtectData failed.")
    try:
        return ctypes.string_at(blob_out.pbData, blob_out.cbData)
    finally:
        ctypes.memset(blob_out.pbData, 0, blob_out.cbData)
        _kernel32.LocalFree(blob_out.pbData)
        ctypes.memset(buf, 0, len(plaintext))


def _dpapi_unprotect(ciphertext: bytes) -> bytes:
    if os.name != "nt":
        raise RuntimeError("DPAPI secret storage is Windows-only.")
    buf = ctypes.create_string_buffer(ciphertext, len(ciphertext))
    blob_in = _DATA_BLOB(len(ciphertext), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))
    blob_out = _DATA_BLOB()
    if not _crypt32.CryptUnprotectData(ctypes.byref(blob_in), None, None, None, None, 0x1, ctypes.byref(blob_out)):
        raise RuntimeError("Windows DPAPI CryptUnprotectData failed (wrong Windows account or corrupted file).")
    try:
        return ctypes.string_at(blob_out.pbData, blob_out.cbData)
    finally:
        ctypes.memset(blob_out.pbData, 0, blob_out.cbData)
        _kernel32.LocalFree(blob_out.pbData)
        ctypes.memset(buf, 0, len(ciphertext))


def _atomic_write_bytes(target: Path, data: bytes) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix="mcl_", suffix=".tmp", dir=str(target.parent))
    tmp = Path(tmp_name)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.replace(str(tmp), str(target))
        try:
            os.chmod(str(target), 0o600)
        except OSError:
            pass
    except Exception:
        tmp.unlink(missing_ok=True)
        raise


def _atomic_write_json(target: Path, obj: dict[str, Any]) -> None:
    _atomic_write_bytes(target, json.dumps(obj, indent=2).encode("utf-8"))


def _clean_err(exc: Exception) -> str:
    if type(exc).__name__ == "InvalidTag":
        return "Passphrase mismatch (Web/Android snapshot passphrase differs from oauth-setup passphrase)."
    msg = f"{type(exc).__name__}: {str(exc)}"
    return re.sub(r"[\r\n\t]+", " ", msg)[:120]


def save_credentials(creds: dict[str, str]) -> None:
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(creds).encode("utf-8")
    try:
        sealed = _dpapi_protect(payload)
        _atomic_write_bytes(CREDS_FILE, sealed)
    finally:
        del payload


def load_credentials() -> dict[str, str]:
    env_cid = os.environ.get("MICHAEL_GDRIVE_CLIENT_ID", "").strip()
    env_csec = os.environ.get("MICHAEL_GDRIVE_CLIENT_SECRET", "").strip()
    env_rt = os.environ.get("MICHAEL_GDRIVE_REFRESH_TOKEN", "").strip()
    env_pw = os.environ.get("MICHAEL_SYNC_PASSPHRASE", "")
    env_pid = os.environ.get("MICHAEL_PERSONA_ID", "").strip()
    env_pub = os.environ.get("MICHAEL_MANIFEST_PUBLIC_KEY_B64", "").strip()
    env_priv = os.environ.get("MICHAEL_MANIFEST_SIGNING_KEY_B64", "").strip()
    if env_cid and env_rt and env_pw and env_pid and (env_pub or env_priv):
        pub_b64 = env_pub or ce.public_key_b64_from_private(env_priv)
        return {
            "client_id": env_cid,
            "client_secret": env_csec,
            "refresh_token": env_rt,
            "passphrase": env_pw,
            "persona_id": ce.validate_persona_id(env_pid),
            "manifest_public_key_b64": pub_b64,
            "manifest_private_key_b64": env_priv,
        }
    if not CREDS_FILE.exists() or CREDS_FILE.is_symlink():
        raise RuntimeError("Orchestrator not configured. Run `python orchestrator/sync_and_train.py oauth-setup`.")
    size = CREDS_FILE.stat().st_size
    if not (1 <= size <= MAX_CREDS_FILE_BYTES):
        raise RuntimeError("Stored credentials file size is invalid.")
    raw = _dpapi_unprotect(CREDS_FILE.read_bytes())
    try:
        parsed = json.loads(raw.decode("utf-8"))
    finally:
        del raw
    for key in ("client_id", "refresh_token", "passphrase", "persona_id", "manifest_public_key_b64"):
        if not isinstance(parsed.get(key), str) or not parsed[key]:
            raise RuntimeError(f"Stored credentials missing '{key}'. Re-run oauth-setup.")
    if not isinstance(parsed.get("client_secret"), str):
        parsed["client_secret"] = ""
    if not isinstance(parsed.get("manifest_private_key_b64"), str):
        parsed["manifest_private_key_b64"] = ""
    ce.validate_persona_id(parsed["persona_id"])
    ce._load_ec_public_key(parsed["manifest_public_key_b64"])
    return parsed


def is_configured() -> bool:
    if all(
        os.environ.get(k, "").strip()
        for k in ("MICHAEL_GDRIVE_CLIENT_ID", "MICHAEL_GDRIVE_REFRESH_TOKEN", "MICHAEL_SYNC_PASSPHRASE", "MICHAEL_PERSONA_ID")
    ) and (
        os.environ.get("MICHAEL_MANIFEST_PUBLIC_KEY_B64", "").strip()
        or os.environ.get("MICHAEL_MANIFEST_SIGNING_KEY_B64", "").strip()
    ):
        return True
    return CREDS_FILE.exists() and not CREDS_FILE.is_symlink()


# ---------------------------------------------------------------------------
# Status persistence (strictly non-sensitive counts/timestamps/versions only)
# ---------------------------------------------------------------------------
def _default_status() -> dict[str, Any]:
    return {
        "state": "idle",
        "message": "Ready",
        "configured": is_configured(),
        "personaTag": None,
        "lastSyncAtMs": 0,
        "lastTrainAtMs": 0,
        "totalAnswers": 0,
        "nonHoldoutAnswers": 0,
        "holdoutAnswers": 0,
        "dpoPairs": 0,
        "lastMergedContentSha256": None,
        "lastTrainedContentSha256": None,
        "lastTrainedNonHoldoutCount": 0,
        "activeAdapterPersonaTag": None,
        "activeAdapterVersion": None,
        "activeAdapterCreatedAtMs": 0,
        "activeAdapterSha256": None,
        "backupAdapterVersion": None,
        "retryCount": 0,
        "lastScheduledSlotMs": 0,
        "lastScheduledErrorAtMs": 0,
        "scheduledRetryCount": 0,
    }


def load_status() -> dict[str, Any]:
    st = _default_status()
    if STATUS_FILE.exists() and not STATUS_FILE.is_symlink() and STATUS_FILE.stat().st_size <= 16_384:
        try:
            loaded = json.loads(STATUS_FILE.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                for k in st:
                    if k in loaded:
                        st[k] = loaded[k]
        except Exception:
            pass
    st["configured"] = is_configured()
    return st


def save_status(st: dict[str, Any]) -> None:
    safe = dict(_default_status())
    for k in safe:
        if k in st:
            safe[k] = st[k]
    safe["configured"] = is_configured()
    safe["message"] = str(safe["message"])[:160]
    _atomic_write_json(STATUS_FILE, safe)


def get_safe_status() -> dict[str, Any]:
    st = load_status()
    pt = st.get("personaTag")
    act_v = st.get("activeAdapterVersion")
    bak_v = st.get("backupAdapterVersion")
    return {
        "state": str(st.get("state", "idle"))[:24],
        "message": str(st.get("message", "Ready"))[:160],
        "configured": bool(st.get("configured", False)),
        "personaTag": pt if isinstance(pt, str) and HEX16_RE.fullmatch(pt) else None,
        "lastSyncAtMs": int(st.get("lastSyncAtMs") or 0),
        "lastTrainAtMs": int(st.get("lastTrainAtMs") or 0),
        "totalAnswers": int(st.get("totalAnswers") or 0),
        "nonHoldoutAnswers": int(st.get("nonHoldoutAnswers") or 0),
        "holdoutAnswers": int(st.get("holdoutAnswers") or 0),
        "dpoPairs": int(st.get("dpoPairs") or 0),
        "activeAdapterVersion": act_v if isinstance(act_v, str) and VERSION_RE.fullmatch(act_v) else None,
        "backupAdapterVersion": bak_v if isinstance(bak_v, str) and VERSION_RE.fullmatch(bak_v) else None,
        "running": _running_local.is_set(),
    }


@contextmanager
def single_flight_lock():
    """OS advisory lock (auto-released by kernel on crash — zero stale-unlink race)."""
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    f = LOCK_FILE.open("a+b")
    locked = False
    try:
        if os.name == "nt":
            f.seek(0)
            msvcrt.locking(f.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        locked = True
        _running_local.set()
        yield
    except OSError:
        raise RuntimeError("Another sync or train job is already running.") from None
    finally:
        if locked:
            _running_local.clear()
            try:
                if os.name == "nt":
                    f.seek(0)
                    msvcrt.locking(f.fileno(), msvcrt.LK_UNLCK, 1)
                else:
                    fcntl.flock(f.fileno(), fcntl.LOCK_UN)
            except OSError:
                pass
        f.close()


# ---------------------------------------------------------------------------
# Pure merge & manifest verification helpers (unit-tested in test_orchestrator)
# ---------------------------------------------------------------------------
def merge_vault_records(
    persona_id: str,
    vault_dicts: list[dict[str, Any]],
) -> tuple[list[dict[str, Any]], list[dict[str, Any]], str, int, int]:
    pid = ce.validate_persona_id(persona_id)
    ans_by_id: dict[str, dict[str, Any]] = {}
    dpo_by_id: dict[str, dict[str, Any]] = {}

    for v in vault_dicts:
        meta = v.get("meta")
        if not isinstance(meta, dict) or meta.get("personaId") != pid:
            raise ValueError("Cross-persona record mix rejected during merge.")
        for raw_a in v.get("answers", []):
            a = dict(ce._validate_answer(raw_a, pid))
            is_h = (raw_a.get("isHoldout") is True) or db.is_holdout_prompt(pid, a["promptId"])
            a["isHoldout"] = is_h
            existing = ans_by_id.get(a["id"])
            if existing is None:
                ans_by_id[a["id"]] = a
            else:
                existing["isHoldout"] = bool(existing.get("isHoldout") is True or is_h)
                if not existing.get("followUpAnswer") and a.get("followUpAnswer"):
                    existing["followUpQuestion"] = a.get("followUpQuestion")
                    existing["followUpAnswer"] = a.get("followUpAnswer")
        for raw_d in v.get("dpo", []):
            d = dict(ce._validate_dpo(raw_d, pid))
            if d["id"] not in dpo_by_id:
                dpo_by_id[d["id"]] = d

    if len(ans_by_id) + len(dpo_by_id) > ce.MAX_RECORDS:
        raise ValueError("Merged vault exceeds safe record limit.")

    answers = [ans_by_id[k] for k in sorted(ans_by_id)]
    dpo_pairs = [dpo_by_id[k] for k in sorted(dpo_by_id)]
    holdout_count = sum(1 for a in answers if a.get("isHoldout") is True)
    non_holdout_count = len(answers) - holdout_count

    canonical_payload = json.dumps(
        {"personaId": pid, "answers": answers, "dpo": dpo_pairs},
        sort_keys=True,
        ensure_ascii=False,
        separators=(",", ":"),
    ).encode("utf-8")
    content_sha = hashlib.sha256(canonical_payload).hexdigest()
    return answers, dpo_pairs, content_sha, non_holdout_count, holdout_count


def validate_manifest_for_update(
    public_key_b64: str,
    persona_tag: str,
    manifest: dict[str, Any],
    current_created_at_ms: int,
    now_ms: int | None = None,
) -> dict[str, Any] | None:
    """Validates ECDSA P-256 signature, schema v2, clock bounds, baseModel, hashes, and anti-rollback."""
    if not isinstance(manifest, dict):
        return None
    if type(manifest.get("schemaVersion")) is not int or manifest.get("schemaVersion") != 2:
        return None
    if manifest.get("personaTag") != persona_tag:
        return None
    version = manifest.get("version")
    if not isinstance(version, str) or not VERSION_RE.fullmatch(version):
        return None
    created = manifest.get("createdAtMs")
    size_bytes = manifest.get("sizeBytes")
    if type(created) is not int or type(size_bytes) is not int:
        return None
    ref_now = int(time.time() * 1000) if now_ms is None else int(now_ms)
    if created <= 0 or created > ref_now + ce.MAX_CLOCK_SKEW_MS:
        return None
    if created <= int(current_created_at_ms):
        return None
    if not (1 <= size_bytes <= ce.MAX_ADAPTER_BYTES):
        return None
    if manifest.get("baseModel") != ALLOWED_BASE_MODEL:
        return None
    enc_file_name = manifest.get("encFileName")
    if not ce.is_valid_enc_filename(enc_file_name, persona_tag, version):
        return None
    for hash_field in ("adapterSha256", "encSha256", "datasetDigest"):
        hv = manifest.get(hash_field)
        if not isinstance(hv, str) or not HEX64_RE.fullmatch(hv.lower()):
            return None
    if not ce.verify_manifest_ecdsa(public_key_b64, manifest):
        return None
    return manifest


def rotate_local_adapter(tmp_plain: Path, active_path: Path, backup_path: Path) -> None:
    """Strict 1-backup local rotation — never deletes backup before active is safely moved."""
    moved_prev = False
    if active_path.exists():
        # os.replace atomically swaps active -> backup without a premature unlink window.
        os.replace(str(active_path), str(backup_path))
        moved_prev = True
    try:
        os.replace(str(tmp_plain), str(active_path))
    except Exception:
        if moved_prev and backup_path.exists() and not active_path.exists():
            os.replace(str(backup_path), str(active_path))
        raise


def web_outbox_dir() -> Path:
    d = STATE_DIR / "outbox"
    d.mkdir(parents=True, exist_ok=True)
    if d.is_symlink():
        raise ValueError("Symlink outbox directory rejected.")
    return d


def web_outbox_path(tag: str) -> Path:
    if not HEX16_RE.fullmatch(tag):
        raise ValueError("Invalid personaTag.")
    p = web_outbox_dir() / f"web_outbox_{tag}.jsonl.enc"
    if p.is_symlink():
        raise ValueError("Symlink rejected.")
    return p


def _claim_web_outbox(tag: str) -> Path | None:
    src = web_outbox_path(tag)
    if not src.exists():
        return None
    claimed = web_outbox_dir() / f"web_outbox_{tag}.{os.getpid()}.processing.tmp"
    try:
        os.replace(str(src), str(claimed))
        return claimed
    except OSError:
        return None


def _pull_and_rotate_adapter(
    drive: drive_client.DriveClient,
    folder_id: str,
    tag: str,
    passphrase: str,
    public_key_b64: str,
    status: dict[str, Any],
) -> tuple[bool, str | None]:
    manifest_name = f"manifest_{tag}.json"
    mid = drive.find_file(folder_id, manifest_name)
    if not mid:
        return False, None
    try:
        raw = drive.download_bytes(mid, MAX_MANIFEST_BYTES)
        text = raw.decode("utf-8")
        ce._require_safe_json_depth(text, 4)
        manifest_obj = json.loads(text)
    except Exception:
        return False, "Ignored malformed manifest on Drive."

    cur_ts = int(status.get("activeAdapterCreatedAtMs") or 0) if status.get("activeAdapterPersonaTag") == tag else 0
    valid = validate_manifest_for_update(public_key_b64, tag, manifest_obj, cur_ts)
    if not valid:
        if isinstance(manifest_obj, dict) and manifest_obj.get("createdAtMs") == cur_ts:
            return False, None
        return False, "Skipped unverified or rolled-back manifest on Drive."

    enc_id = drive.find_file(folder_id, valid["encFileName"])
    if not enc_id:
        return False, "Signed manifest points to missing adapter file."

    ADAPTERS_DIR.mkdir(parents=True, exist_ok=True)
    fd_enc, enc_tmp_name = tempfile.mkstemp(prefix="adp_enc_", suffix=".tmp", dir=str(ADAPTERS_DIR))
    os.close(fd_enc)
    enc_tmp = Path(enc_tmp_name)
    fd_plain, plain_tmp_name = tempfile.mkstemp(prefix="adp_plain_", suffix=".tmp", dir=str(ADAPTERS_DIR))
    os.close(fd_plain)
    plain_tmp = Path(plain_tmp_name)

    try:
        actual_enc_sha = drive.download_to_file_sha256(enc_id, enc_tmp, ce.MAX_ADAPTER_CIPHERTEXT_BYTES)
        if not hmac.compare_digest(actual_enc_sha, valid["encSha256"].lower()):
            return False, "Blocked adapter with mismatched encrypted SHA-256."

        with enc_tmp.open("rb") as fin, plain_tmp.open("wb") as fout:
            actual_plain_sha = ce.decrypt_stream_mca1(fin, fout, passphrase)
            os.fsync(fout.fileno())
        if not hmac.compare_digest(actual_plain_sha, valid["adapterSha256"].lower()):
            return False, "Blocked adapter with mismatched decrypted SHA-256."

        prev_ver = status.get("activeAdapterVersion") if status.get("activeAdapterPersonaTag") == tag else None
        rotate_local_adapter(
            plain_tmp,
            ADAPTERS_DIR / "active.gguf",
            ADAPTERS_DIR / "backup.gguf",
        )
        status["activeAdapterPersonaTag"] = tag
        status["backupAdapterVersion"] = prev_ver
        status["activeAdapterVersion"] = valid["version"]
        status["activeAdapterCreatedAtMs"] = valid["createdAtMs"]
        status["activeAdapterSha256"] = valid["adapterSha256"].lower()
        return True, None
    finally:
        enc_tmp.unlink(missing_ok=True)
        plain_tmp.unlink(missing_ok=True)


def _sync_unlocked(creds: dict[str, str], status: dict[str, Any]) -> dict[str, Any]:
    pid = creds["persona_id"]
    passphrase = creds["passphrase"]
    pub_b64 = creds["manifest_public_key_b64"]
    tag = ce.persona_tag(pid)
    status["personaTag"] = tag
    status["state"] = "syncing"
    status["message"] = "Syncing encrypted snapshots with Google Drive..."
    save_status(status)

    drive = drive_client.DriveClient(
        creds["client_id"], creds["refresh_token"], creds.get("client_secret", "")
    )
    try:
        folder_id = drive.find_or_create_folder()
        sources: list[dict[str, Any]] = []
        uploaded_web = False

        # 1. Atomically claim staged local Web outbox so concurrent uploads never get deleted.
        claimed_web = _claim_web_outbox(tag)
        if claimed_web is not None:
            try:
                web_blob = ce.read_envelope_bounded(str(claimed_web))
                decoded_web = ce.load_jsonl_records_from_envelope(web_blob, passphrase)
                if decoded_web["meta"]["personaId"] != pid:
                    raise ValueError("Staged Web outbox belongs to a different persona.")
                drive.upload_bytes_in_place(folder_id, f"outbox_{tag}_web.jsonl.enc", web_blob)
                uploaded_web = True
                sources.append(decoded_web)
            finally:
                claimed_web.unlink(missing_ok=True)

        # 2. Download remaining Drive outboxes + existing merged snapshot strictly in memory.
        merged_name = f"merged_{tag}.jsonl.enc"
        merged_backup_name = f"merged_{tag}_prev.jsonl.enc"
        remote_names = [f"outbox_{tag}_android.jsonl.enc", merged_name]
        if not uploaded_web:
            remote_names.insert(1, f"outbox_{tag}_web.jsonl.enc")
        merged_exists = False
        for rname in remote_names:
            fid = drive.find_file(folder_id, rname)
            if not fid:
                continue
            blob = drive.download_bytes(fid, ce.MAX_ENVELOPE_BYTES)
            decoded = ce.load_jsonl_records_from_envelope(blob, passphrase)
            sources.append(decoded)
            if rname == merged_name:
                merged_exists = True

        # 3. Merge & deduplicate strictly inside this persona.
        if sources:
            answers, dpo_pairs, content_sha, non_holdout, holdouts = merge_vault_records(pid, sources)
            del sources
            if content_sha != status.get("lastMergedContentSha256") or not merged_exists:
                merged_env = ce.dump_jsonl_envelope(pid, answers, dpo_pairs, passphrase)
                drive.upload_with_single_backup(folder_id, merged_name, merged_backup_name, merged_env)
                del merged_env
                status["lastMergedContentSha256"] = content_sha
            status["totalAnswers"] = len(answers)
            status["nonHoldoutAnswers"] = non_holdout
            status["holdoutAnswers"] = holdouts
            status["dpoPairs"] = len(dpo_pairs)

        # 4. Pull newer ECDSA-verified adapter (strictly 1 backup copy).
        updated_adapter, warning = _pull_and_rotate_adapter(drive, folder_id, tag, passphrase, pub_b64, status)
        status["lastSyncAtMs"] = int(time.time() * 1000)
        status["retryCount"] = 0
        status["state"] = "idle"
        if updated_adapter:
            status["message"] = f"Synced • Updated adapter {status['activeAdapterVersion']}"
        elif warning:
            status["message"] = f"Synced • {warning}"[:160]
        else:
            status["message"] = "Synced with Google Drive"
        save_status(status)
        return status
    except Exception as exc:
        status["retryCount"] = min(100, int(status.get("retryCount") or 0) + 1)
        status["state"] = "error"
        status["message"] = f"Sync failed: {_clean_err(exc)}"
        save_status(status)
        raise
    finally:
        drive.clear_token_cache()


def run_sync() -> dict[str, Any]:
    with single_flight_lock():
        creds = load_credentials()
        status = load_status()
        return _sync_unlocked(creds, status)


def _find_kaggle_exe() -> str:
    py_dir = Path(sys.executable).resolve().parent
    for name in ("kaggle.exe", "kaggle"):
        candidate = py_dir / name
        if candidate.is_file():
            return str(candidate)
    # Strip empty / CWD entries from PATH on Windows to avoid CWD hijacking.
    safe_dirs = [
        d for d in os.environ.get("PATH", "").split(os.pathsep)
        if d and Path(d).resolve() != Path.cwd().resolve()
    ]
    found = shutil.which("kaggle", path=os.pathsep.join(safe_dirs))
    if not found:
        raise RuntimeError("Kaggle CLI not found. Install with: pip install kaggle")
    return found


def _read_kaggle_slug() -> str:
    meta_path = KAGGLE_DIR / "kernel-metadata.json"
    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    slug = str(meta.get("id", ""))
    if "REPLACE_WITH_KAGGLE_USERNAME" in slug or not KERNEL_SLUG_RE.fullmatch(slug):
        raise RuntimeError(
            "Configure training/kaggle/kernel-metadata.json with your '<username>/michael-private-trainer' slug."
        )
    if meta.get("is_private") is not True:
        raise RuntimeError("Refusing to push Kaggle kernel unless is_private is true.")
    if meta.get("code_file") != "train_kaggle_bundled.py":
        raise RuntimeError("Refusing to push unexpected code_file in kernel-metadata.json.")
    for src_key in ("dataset_sources", "competition_sources", "kernel_sources"):
        if meta.get(src_key):
            raise RuntimeError(f"Refusing to push kernel with unexpected {src_key}.")
    return slug


def _publish_remote_train_status(creds: dict[str, str], state: str) -> None:
    """Publishes a tiny, strictly non-sensitive training heartbeat to Drive for Android."""
    if state not in ("idle", "training", "error"):
        return
    drive = drive_client.DriveClient(
        creds["client_id"], creds["refresh_token"], creds.get("client_secret", "")
    )
    try:
        tag = ce.persona_tag(creds["persona_id"])
        folder_id = drive.find_or_create_folder()
        payload = json.dumps({
            "schemaVersion": 1,
            "personaTag": tag,
            "state": state,
            "updatedAtMs": int(time.time() * 1000),
        }).encode("utf-8")
        drive.upload_bytes_in_place(folder_id, f"train_status_{tag}.json", payload)
    except Exception:
        # Heartbeat is best-effort; never interrupt training on a transient Drive blip.
        pass
    finally:
        drive.clear_token_cache()


def _train_unlocked(force: bool = False) -> dict[str, Any]:
    creds = load_credentials()
    status = load_status()
    status = _sync_unlocked(creds, status)

    non_holdout = int(status.get("nonHoldoutAnswers") or 0)
    if non_holdout < MIN_TRAIN_ANSWERS:
        status["state"] = "idle"
        status["message"] = f"Need at least {MIN_TRAIN_ANSWERS} non-holdout answers to train (have {non_holdout})."
        save_status(status)
        return status

    last_trained_sha = status.get("lastTrainedContentSha256")
    last_trained_count = int(status.get("lastTrainedNonHoldoutCount") or 0)
    content_sha = status.get("lastMergedContentSha256")
    new_since = max(0, non_holdout - last_trained_count)

    if not force and content_sha == last_trained_sha:
        status["state"] = "idle"
        status["message"] = "No new answers since last trained adapter."
        save_status(status)
        return status
    if not force and last_trained_sha and new_since < MIN_NEW_ANSWERS_FOR_AUTO_TRAIN:
        status["state"] = "idle"
        status["message"] = f"{new_since}/{MIN_NEW_ANSWERS_FOR_AUTO_TRAIN} new non-holdout answers — waiting for batch."
        save_status(status)
        return status

    slug = _read_kaggle_slug()
    kaggle_bin = _find_kaggle_exe()

    bundle_kaggle.build_bundle()
    prev_adapter_ts = int(status.get("activeAdapterCreatedAtMs") or 0)
    status["state"] = "training"
    status["message"] = "Pushing private Kaggle T4 GPU training run..."
    save_status(status)

    try:
        push = subprocess.run(
            [kaggle_bin, "kernels", "push", "-p", str(KAGGLE_DIR)],
            shell=False,
            capture_output=True,
            text=True,
            timeout=120,
        )
        if push.returncode != 0:
            raise RuntimeError(f"kaggle kernels push failed (exit {push.returncode}).")

        _publish_remote_train_status(creds, "training")

        delay = 30
        deadline = time.monotonic() + 45 * 60
        final_state = ""
        while time.monotonic() < deadline:
            status["message"] = "Training on private Kaggle T4 GPU (waiting for completion)..."
            save_status(status)
            time.sleep(delay)
            delay = min(90, delay + 15)
            poll = subprocess.run(
                [kaggle_bin, "kernels", "status", "--", slug],
                shell=False,
                capture_output=True,
                text=True,
                timeout=60,
            )
            if poll.returncode != 0:
                continue
            out_lower = (poll.stdout or "").lower()
            if re.search(r"has status [\"']?complete[\"']?|kernelworkerstatus\.complete", out_lower):
                final_state = "complete"
                break
            if re.search(r"has status [\"']?(error|cancelled|canceled)[\"']?|kernelworkerstatus\.(error|cancel)", out_lower):
                final_state = "failed"
                break

        if final_state != "complete":
            raise RuntimeError("Kaggle training run did not complete cleanly (check your private Kaggle notebook).")

        status = _sync_unlocked(creds, status)
        if int(status.get("activeAdapterCreatedAtMs") or 0) > prev_adapter_ts:
            _publish_remote_train_status(creds, "idle")
            status["lastTrainAtMs"] = int(time.time() * 1000)
            status["lastTrainedContentSha256"] = content_sha
            status["lastTrainedNonHoldoutCount"] = non_holdout
            status["state"] = "idle"
            status["message"] = f"Trained & verified adapter {status['activeAdapterVersion']}"
            save_status(status)
        else:
            _publish_remote_train_status(creds, "error")
            status["state"] = "error"
            status["message"] = "Kaggle finished, but no newer verified adapter was found on Drive."
            save_status(status)
        return status
    except Exception as exc:
        _publish_remote_train_status(creds, "error")
        status["state"] = "error"
        status["message"] = f"Train failed: {_clean_err(exc)}"
        save_status(status)
        raise


def run_train(force: bool = False, scheduled_slot_ms: int | None = None) -> dict[str, Any]:
    with single_flight_lock():
        try:
            res = _train_unlocked(force=force)
        except Exception:
            if scheduled_slot_ms is not None:
                st = load_status()
                st["lastScheduledErrorAtMs"] = int(time.time() * 1000)
                st["scheduledRetryCount"] = min(100, int(st.get("scheduledRetryCount") or 0) + 1)
                save_status(st)
            raise
        if scheduled_slot_ms is not None and res.get("state") != "error":
            res["lastScheduledSlotMs"] = max(int(res.get("lastScheduledSlotMs") or 0), scheduled_slot_ms)
            res["lastScheduledErrorAtMs"] = 0
            res["scheduledRetryCount"] = 0
            save_status(res)
        return res


def _parse_schedule_time(schedule_time: str) -> tuple[int, int]:
    m = re.fullmatch(r"\A([01]\d|2[0-3]):([0-5]\d)\Z", schedule_time.strip())
    if not m:
        raise ValueError("schedule-time must be 24-hour HH:MM (e.g. 21:30).")
    return int(m.group(1)), int(m.group(2))


def evaluate_schedule_window(
    now: datetime,
    schedule_time: str = "21:30",
    last_completed_slot_ms: int = 0,
    min_lead_minutes: int = 60,
    last_error_at_ms: int = 0,
    error_retry_count: int = 0,
) -> tuple[bool, int, str]:
    """Determines whether a scheduled catch-up run should execute right now.

    Runs once per daily slot when online, or catches up later as long as at least
    `min_lead_minutes` remain before the next day's scheduled run.
    """
    hour, minute = _parse_schedule_time(schedule_time)
    if type(min_lead_minutes) is not int or not (1 <= min_lead_minutes <= 720):
        raise ValueError("min-lead-minutes must be an integer between 1 and 720.")
    now_local = now.astimezone() if now.tzinfo is None else now
    tz = now_local.tzinfo
    today = now_local.date()
    today_slot = datetime(today.year, today.month, today.day, hour, minute, tzinfo=tz)
    if now_local >= today_slot:
        last_slot = today_slot
        next_day = today + timedelta(days=1)
        next_slot = datetime(next_day.year, next_day.month, next_day.day, hour, minute, tzinfo=tz)
    else:
        prev_day = today - timedelta(days=1)
        last_slot = datetime(prev_day.year, prev_day.month, prev_day.day, hour, minute, tzinfo=tz)
        next_slot = today_slot

    last_slot_ms = int(last_slot.timestamp() * 1000)
    completed_ms = max(0, int(last_completed_slot_ms or 0))
    if completed_ms >= last_slot_ms:
        return False, last_slot_ms, "Already completed for current daily window."

    cutoff = next_slot - timedelta(minutes=min_lead_minutes)
    if now_local >= cutoff:
        return (
            False,
            last_slot_ms,
            f"Within {min_lead_minutes}m of next scheduled run ({schedule_time}) — skipping catch-up.",
        )

    err_ms = max(0, int(last_error_at_ms or 0))
    retries = max(0, int(error_retry_count or 0))
    if err_ms > 0:
        cooldown_min = min(60, 15 * max(1, retries))
        if int(now_local.timestamp() * 1000) < err_ms + cooldown_min * 60_000:
            return False, last_slot_ms, f"Waiting {cooldown_min}m retry backoff after previous scheduled error."

    return True, last_slot_ms, "Due for scheduled run."


def _has_internet(host: str = "oauth2.googleapis.com", port: int = 443, timeout: float = 3.0) -> bool:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def run_scheduled_train(
    schedule_time: str = "21:30",
    min_lead_minutes: int = 60,
    force: bool = False,
) -> dict[str, Any]:
    _parse_schedule_time(schedule_time)
    if type(min_lead_minutes) is not int or not (1 <= min_lead_minutes <= 720):
        raise ValueError("min-lead-minutes must be an integer between 1 and 720.")
    if not is_configured():
        return {"skipped": True, "reason": "Orchestrator not configured."}

    st = load_status()
    should_run, slot_ms, reason = evaluate_schedule_window(
        datetime.now().astimezone(),
        schedule_time=schedule_time,
        last_completed_slot_ms=int(st.get("lastScheduledSlotMs") or 0),
        min_lead_minutes=min_lead_minutes,
        last_error_at_ms=int(st.get("lastScheduledErrorAtMs") or 0),
        error_retry_count=int(st.get("scheduledRetryCount") or 0),
    )
    if not should_run:
        return {"skipped": True, "reason": reason}
    if not _has_internet():
        return {"skipped": True, "reason": "Offline — will retry when internet is available."}

    try:
        res = run_train(force=force, scheduled_slot_ms=slot_ms)
    except RuntimeError as exc:
        if "already running" in str(exc).lower():
            return {"skipped": True, "reason": "Another sync or train job is already running."}
        raise
    return {"skipped": False, "status": get_safe_status(), "state": res.get("state", "idle")}


# ---------------------------------------------------------------------------
# Interactive OAuth2 PKCE Desktop Loopback Setup + ECDSA P-256 Keypair
# ---------------------------------------------------------------------------
def _pkce_pair() -> tuple[str, str]:
    verifier = secrets.token_urlsafe(48)
    digest = hashlib.sha256(verifier.encode("ascii")).digest()
    challenge = base64.urlsafe_b64encode(digest).rstrip(b"=").decode("ascii")
    return verifier, challenge


def _exchange_auth_code(
    client_id: str,
    client_secret: str,
    code: str,
    redirect_uri: str,
    verifier: str,
) -> str:
    params = {
        "grant_type": "authorization_code",
        "client_id": client_id,
        "code": code,
        "redirect_uri": redirect_uri,
        "code_verifier": verifier,
    }
    if client_secret:
        params["client_secret"] = client_secret
    body = urllib.parse.urlencode(params).encode("utf-8")
    with drive_client.open_with_redirects(
        TOKEN_URL,
        {"Content-Type": "application/x-www-form-urlencoded"},
        method="POST",
        data=body,
        retries=1,
    ) as resp:
        raw = resp.read(32 * 1024 + 1)
    parsed = json.loads(raw.decode("utf-8"))
    rt = parsed.get("refresh_token")
    if not isinstance(rt, str) or not rt:
        raise RuntimeError(
            "Google did not return a refresh_token. Revoke prior grant in your Google Account and retry."
        )
    return rt


def run_oauth_setup() -> None:
    from getpass import getpass

    print("=== Michael Google Drive Sync Setup (drive.file + ECDSA P-256) ===")
    print("Note: Persona ID is NOT a password or username — press Enter to use 'default' (matches your app vault).")
    persona_id = input("Persona ID [press Enter for 'default']: ").strip() or "default"
    try:
        ce.validate_persona_id(persona_id)
    except ValueError as exc:
        raise SystemExit(f"{exc} (Example: press Enter for 'default', or use lowercase like 'work-me'.)") from None
    client_id = input("Google OAuth Desktop Client ID: ").strip()
    if not client_id:
        raise SystemExit("Client ID is required.")
    client_secret = getpass("Google OAuth Desktop Client Secret (required by Google token endpoint): ").strip()
    passphrase = getpass("Dedicated Export/Sync Passphrase (min 10 chars, NOT saved in repo): ")
    ce._validate_passphrase(passphrase)

    mode = input("Use browser PKCE flow (recommended)? [Y/n]: ").strip().lower()
    if mode in ("n", "no"):
        refresh_token = getpass("Paste OAuth Refresh Token: ").strip()
    else:
        verifier, challenge = _pkce_pair()
        expected_state = secrets.token_urlsafe(24)
        got: dict[str, str] = {}
        done = threading.Event()

        class _CbHandler(http.server.BaseHTTPRequestHandler):
            def do_GET(self) -> None:
                parsed_url = urllib.parse.urlsplit(self.path)
                if parsed_url.path != "/cb":
                    self.send_response(404)
                    self.end_headers()
                    return
                params = urllib.parse.parse_qs(parsed_url.query)
                st = (params.get("state") or [""])[0]
                code = (params.get("code") or [""])[0]
                if code and hmac.compare_digest(st, expected_state):
                    got["code"] = code
                    msg = b"Authorization received. You can close this tab."
                    self.send_response(200)
                    done.set()
                else:
                    msg = b"Invalid OAuth callback state."
                    self.send_response(400)
                self.send_header("Content-Type", "text/plain")
                self.send_header("Content-Length", str(len(msg)))
                self.end_headers()
                self.wfile.write(msg)

            def log_message(self, format: str, *args: Any) -> None:
                return

        with http.server.HTTPServer(("127.0.0.1", 0), _CbHandler) as srv:
            port = srv.server_address[1]
            redirect_uri = f"http://127.0.0.1:{port}/cb"
            query = urllib.parse.urlencode({
                "client_id": client_id,
                "redirect_uri": redirect_uri,
                "response_type": "code",
                "scope": DRIVE_SCOPE,
                "access_type": "offline",
                "prompt": "consent",
                "code_challenge": challenge,
                "code_challenge_method": "S256",
                "state": expected_state,
            })
            url = f"{AUTH_URL}?{query}"
            print("\nOpen this URL to authorize Google Drive (`drive.file` only):")
            print(url)
            webbrowser.open(url)
            deadline = time.monotonic() + 180.0
            while not done.is_set() and time.monotonic() < deadline:
                srv.timeout = max(0.1, deadline - time.monotonic())
                srv.handle_request()
        if "code" not in got:
            raise SystemExit("Timed out or OAuth callback state mismatch.")
        refresh_token = _exchange_auth_code(client_id, client_secret, got["code"], redirect_uri, verifier)

    priv_b64, pub_b64 = ce.generate_manifest_keypair()
    save_credentials({
        "client_id": client_id,
        "client_secret": client_secret,
        "refresh_token": refresh_token,
        "passphrase": passphrase,
        "persona_id": persona_id,
        "manifest_private_key_b64": priv_b64,
        "manifest_public_key_b64": pub_b64,
    })
    tag = ce.persona_tag(persona_id)
    st = load_status()
    st["personaTag"] = tag
    st["message"] = "Credentials + ECDSA P-256 keypair sealed with Windows DPAPI."
    save_status(st)

    print("\nSaved encrypted credentials to orchestrator/.state/creds.dpapi (Windows DPAPI).")
    print(f"\n[Android — non-secret PUBLIC verify key only! Paste into Sync tab:]\n{pub_b64}")
    print(f"\n[Non-secret personaTag for Kaggle Secret MICHAEL_PERSONA_TAG:]\n{tag}")
    print("\nSet these 7 REQUIRED secrets in your PRIVATE Kaggle notebook:")
    print("  1. MICHAEL_SYNC_PASSPHRASE          (your sync passphrase)")
    print("  2. MICHAEL_GDRIVE_CLIENT_ID         (your OAuth Desktop Client ID)")
    print("  3. MICHAEL_GDRIVE_CLIENT_SECRET     (your OAuth Desktop Client Secret)")
    print("  4. MICHAEL_GDRIVE_REFRESH_TOKEN     (your OAuth refresh token)")
    print(f"  5. MICHAEL_PERSONA_TAG              ({tag})")
    print("  6. MICHAEL_LLAMA_CPP_COMMIT         (MANDATORY 40-char git SHA of ggml-org/llama.cpp)")
    print("  7. MICHAEL_MANIFEST_SIGNING_KEY_B64 (private ECDSA P-256 key — printed below, copy ONLY to Kaggle!)")
    print(f"\n[PRIVATE Kaggle signing key — DO NOT put on Android or Drive:]\n{priv_b64}")
    print("\nOptional supply-chain pinning secret:")
    print("  8. MICHAEL_BASE_MODEL_REVISION      (40-char HF commit SHA of unsloth/Qwen3-4B)")


def run_show_setup_values() -> None:
    """Interactively displays sealed setup values in a local TTY for Android/Kaggle onboarding.

    Refuses piped/redirected output, requires explicit 'YES', and never prints the passphrase.
    """
    if not sys.stdin.isatty() or not sys.stdout.isatty():
        raise SystemExit("Refusing to print setup secrets to a non-interactive terminal or pipe.")
    confirm = input(
        "This will display your OAuth refresh token and Kaggle signing key in THIS terminal.\n"
        "Make sure nobody is viewing/recording your screen. Type YES to continue: "
    ).strip()
    if confirm != "YES":
        raise SystemExit("Aborted.")

    creds = load_credentials()
    try:
        tag = ce.persona_tag(creds["persona_id"])
        print("\n=== Android Sync Tab Values (Michael -> Sync -> Daily Drive Auto-Sync) ===")
        print(f"Client ID:           {creds['client_id']}")
        print(f"Client Secret:       {creds.get('client_secret', '')}")
        print(f"Refresh Token:       {creds['refresh_token']}")
        print(f"Manifest Public Key: {creds['manifest_public_key_b64']}")
        print("Export Passphrase:   (the passphrase you chose — intentionally NOT printed)")

        print("\n=== Private Kaggle Notebook Secrets (Add-ons -> Secrets) ===")
        print(f"MICHAEL_PERSONA_TAG:          {tag}")
        print(f"MICHAEL_GDRIVE_CLIENT_ID:     {creds['client_id']}")
        print(f"MICHAEL_GDRIVE_CLIENT_SECRET: {creds.get('client_secret', '')}")
        print(f"MICHAEL_GDRIVE_REFRESH_TOKEN: {creds['refresh_token']}")
        if creds.get("manifest_private_key_b64"):
            print(f"MICHAEL_MANIFEST_SIGNING_KEY_B64: {creds['manifest_private_key_b64']}")
        else:
            print("MICHAEL_MANIFEST_SIGNING_KEY_B64: (not stored in creds.dpapi — re-run oauth-setup)")
        print("MICHAEL_SYNC_PASSPHRASE:          (the passphrase you chose — intentionally NOT printed)")
        print("MICHAEL_LLAMA_CPP_COMMIT:         (40-char SHA from github.com/ggml-org/llama.cpp/commits/master)")
        print("\nTip: Close this terminal or run `cls` after copying so secrets don't stay on screen.")
    finally:
        creds.clear()
        del creds


def build_android_sync_config_envelope(creds: dict[str, str], iterations: int = ce.DEFAULT_ITERATIONS) -> bytes:
    """Encrypts ONLY Android's sync setup fields with MCL1 (NO passphrase, NO signing private key)."""
    pid = ce.validate_persona_id(creds["persona_id"])
    tag = ce.persona_tag(pid)
    pub_b64 = creds["manifest_public_key_b64"].strip()
    ce._load_ec_public_key(pub_b64)
    payload = json.dumps({
        "type": "sync_config",
        "schemaVersion": 1,
        "personaId": pid,
        "personaTag": tag,
        "clientId": creds["client_id"].strip(),
        "clientSecret": creds.get("client_secret", "").strip(),
        "refreshToken": creds["refresh_token"].strip(),
        "manifestPublicKeyB64": pub_b64,
    }, separators=(",", ":")).encode("utf-8")
    try:
        return ce.encrypt_bytes(payload, creds["passphrase"], iterations=iterations)
    finally:
        del payload


def run_export_android_config(out_path_str: str | None = None) -> Path:
    creds = load_credentials()
    try:
        out_path = Path(out_path_str) if out_path_str else (STATE_DIR / "michael_sync_config.enc")
        if out_path.is_symlink():
            raise ValueError("Refusing to write to a symlink.")
        blob = build_android_sync_config_envelope(creds)
        _atomic_write_bytes(out_path, blob)
        print(f"Created encrypted Android sync config: {out_path}")
        print("Contains ONLY OAuth token + ECDSA public verify key (NO passphrase, NO Kaggle private key).")
        print("Copy it to your phone (USB or Google Drive), tap 'Import Sync Config (.enc)' in Michael,")
        print("enter your export passphrase once, then delete the .enc file.")
        return out_path
    finally:
        creds.clear()
        del creds


def main() -> None:
    parser = argparse.ArgumentParser(description="Michael automated Drive sync & Kaggle GPU trainer")
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("oauth-setup", help="One-time PKCE Google Drive OAuth + ECDSA P-256 setup")
    sub.add_parser("show-setup-values", help="Interactively print sealed values for Android/Kaggle setup (TTY only)")
    p_exp_cfg = sub.add_parser(
        "export-android-config",
        help="Write MCL1-encrypted michael_sync_config.enc for 1-tap Android import (no typing)",
    )
    p_exp_cfg.add_argument("--out", default=None, help="Optional output path (default: orchestrator/.state/michael_sync_config.enc)")
    sub.add_parser("sync", help="Pull outboxes, merge encrypted snapshot, and update verified adapter")
    p_train = sub.add_parser("train", help="Sync, push private Kaggle T4 run, poll, and download adapter")
    p_train.add_argument("--force", action="store_true", help="Train even if fewer than 10 new answers")
    p_train.add_argument(
        "--scheduled",
        action="store_true",
        help="Run once per daily slot when online; catch up until --min-lead-minutes before next slot",
    )
    p_train.add_argument("--schedule-time", default="21:30", help="Daily 24h local HH:MM target (default: 21:30)")
    p_train.add_argument(
        "--min-lead-minutes",
        type=int,
        default=60,
        help="Skip catch-up if fewer than this many minutes remain before next daily run (default: 60)",
    )
    sub.add_parser("status", help="Print safe non-sensitive sync/training status JSON")
    args = parser.parse_args()

    if args.cmd == "oauth-setup":
        run_oauth_setup()
    elif args.cmd == "show-setup-values":
        run_show_setup_values()
    elif args.cmd == "export-android-config":
        run_export_android_config(args.out)
    elif args.cmd == "sync":
        run_sync()
        print(json.dumps(get_safe_status(), indent=2))
    elif args.cmd == "train":
        if args.scheduled:
            result = run_scheduled_train(
                schedule_time=args.schedule_time,
                min_lead_minutes=args.min_lead_minutes,
                force=args.force,
            )
            print(json.dumps(result, indent=2))
        else:
            run_train(force=args.force)
            print(json.dumps(get_safe_status(), indent=2))
    elif args.cmd == "status":
        print(json.dumps(get_safe_status(), indent=2))


if __name__ == "__main__":
    main()
