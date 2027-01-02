"""Headless private Kaggle T4 GPU training job for Michael.

Build a self-contained single-file script for `kaggle kernels push` with:
    python orchestrator/bundle_kaggle.py

Security guarantees:
- Reads secrets exclusively from Kaggle Secrets (`UserSecretsClient`) — never prints/logs them.
- Signs manifest_<personaTag>.json with asymmetric ECDSA P-256 (zero passphrase material on
  Drive or Android!).
- Requires pinned 40-char hex `MICHAEL_LLAMA_CPP_COMMIT` (fails closed without pinning).
- Uses isolated `tempfile.mkdtemp(prefix="mcl_")` + `os.chdir()` so `/kaggle/working` stays empty.
- Uses strict HTTPS-only Google Drive API (`drive.file` scope), host allowlist, manual redirects
  with HTTP 307/308 method/body preservation, relative `Location` resolution, and cross-host
  Authorization header stripping.
- Publishes versioned `adapter_<tag>_<version>.gguf.enc` FIRST, uploads ECDSA-signed manifest
  SECOND, then prunes older adapters keeping strictly active + 1 backup copy.
- Recursively zero-overwrites scratch files with per-item try/except in `finally`.
"""

from __future__ import annotations

import gc
import hashlib
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

os.environ["CUDA_VISIBLE_DEVICES"] = "0"
os.environ["HF_DATASETS_DISABLE_PROGRESS_BARS"] = "1"
os.environ["TOKENIZERS_PARALLELISM"] = "false"

HEX40_RE = re.compile(r"\A[a-f0-9]{40}\Z")
DRIVE_ID_RE = re.compile(r"\A[a-zA-Z0-9_-]{1,128}\Z")
SAFE_NAME_RE = re.compile(r"\A[a-zA-Z0-9._-]{1,128}\Z")
ALLOWED_HOSTS = {"oauth2.googleapis.com", "www.googleapis.com"}
TOKEN_URL = "https://oauth2.googleapis.com/token"
FILES_URL = "https://www.googleapis.com/drive/v3/files"
UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files"
MAX_ENC_DATASET = 20 * 1024 * 1024
MAX_MANIFEST_BYTES = 256 * 1024
MAX_CLOCK_SKEW_MS = 24 * 60 * 60 * 1000
BASE_MODEL = "unsloth/Qwen3-4B"
BASE_MODEL_MANIFEST_ID = "Qwen3-4B"

# === MICHAEL_BUNDLED_MODULES_START ===
# When built via orchestrator/bundle_kaggle.py, crypto_envelope.py and dataset_builder.py
# are inlined right here as plain readable Python (zero exec/eval/base64).
# === MICHAEL_BUNDLED_MODULES_END ===


def _install_deps() -> None:
    # Pin exact versions / hashes via Kaggle dataset constraints in high-security deployments.
    subprocess.check_call([
        sys.executable, "-m", "pip", "install", "-q",
        "cryptography>=44.0.0", "sentencepiece>=0.2.0", "protobuf>=5.0.0",
        "datasets>=2.16.0", "huggingface_hub>=0.34.0",
    ])
    subprocess.check_call([
        sys.executable, "-m", "pip", "install", "-q", "--no-deps",
        "unsloth_zoo", "bitsandbytes", "accelerate", "peft", "trl", "triton", "unsloth",
    ])


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_OPENER = urllib.request.build_opener(_NoRedirect)


def _validate_url(url: str, allow_dl: bool = False) -> str:
    p = urllib.parse.urlsplit(url)
    host = (p.hostname or "").lower()
    if p.scheme != "https" or p.username or p.password or (p.port not in (None, 443)):
        raise ValueError("Blocked non-HTTPS or unsafe URL.")
    if host in ALLOWED_HOSTS or (allow_dl and host.endswith(".googleusercontent.com")):
        return host
    raise ValueError("Blocked disallowed host.")


def _open_with_redirects(
    url: str,
    headers: dict[str, str],
    method: str = "GET",
    data: Any = None,
    timeout: int = 120,
):
    cur = url
    initial_host = _validate_url(url, allow_dl=False)
    cur_method = method
    cur_data = data
    for hop in range(4):
        host = _validate_url(cur, allow_dl=hop > 0)
        req_headers = {
            k: v for k, v in headers.items()
            if not (k.lower() == "authorization" and host != initial_host)
        }
        req = urllib.request.Request(cur, data=cur_data, headers=req_headers, method=cur_method)
        try:
            return _OPENER.open(req, timeout=timeout)
        except urllib.error.HTTPError as e:
            if e.code in (301, 302, 303, 307, 308):
                loc = e.headers.get("Location")
                code = e.code
                e.close()
                if not loc:
                    raise RuntimeError(f"Drive redirect HTTP {code} missing Location.") from None
                cur = urllib.parse.urljoin(cur, loc)
                if code == 303 or (code in (301, 302) and cur_method not in ("GET", "HEAD")):
                    cur_method = "GET"
                    cur_data = None
                elif hasattr(cur_data, "seek"):
                    cur_data.seek(0)
                continue
            e.close()
            raise RuntimeError(f"Drive HTTP error {e.code}.") from None
    raise RuntimeError("Too many redirects.")


def _get_token(client_id: str, client_secret: str, refresh_token: str) -> str:
    params = {
        "grant_type": "refresh_token",
        "client_id": client_id,
        "refresh_token": refresh_token,
    }
    if client_secret:
        params["client_secret"] = client_secret
    body = urllib.parse.urlencode(params).encode("utf-8")
    with _open_with_redirects(TOKEN_URL, {"Content-Type": "application/x-www-form-urlencoded"}, "POST", body) as resp:
        raw = resp.read(32768)
    tok = json.loads(raw.decode("utf-8")).get("access_token")
    if not isinstance(tok, str) or not tok:
        raise RuntimeError("OAuth token response missing access_token.")
    return tok


def _find_folder(bearer: str, name: str = "Michael") -> str:
    if not SAFE_NAME_RE.fullmatch(name):
        raise ValueError("Unsafe folder name.")
    q = urllib.parse.quote(
        f"name = '{name}' and mimeType = 'application/vnd.google-apps.folder' and 'root' in parents and trashed = false"
    )
    with _open_with_redirects(
        f"{FILES_URL}?q={q}&orderBy=createdTime&fields=files(id)&pageSize=10",
        {"Authorization": f"Bearer {bearer}"},
    ) as r:
        files = json.loads(r.read(65536).decode("utf-8")).get("files", [])
    if not files or not DRIVE_ID_RE.fullmatch(str(files[0].get("id", ""))):
        raise RuntimeError("Michael folder not found in Google Drive.")
    return files[0]["id"]


def _list_files_query(bearer: str, query: str) -> list[dict[str, str]]:
    results: list[dict[str, str]] = []
    page_token: str | None = None
    for _ in range(20):
        q_enc = urllib.parse.quote(query)
        url = f"{FILES_URL}?q={q_enc}&orderBy=modifiedTime%20desc&fields=nextPageToken,files(id,name)&pageSize=50"
        if page_token:
            url += f"&pageToken={urllib.parse.quote(page_token)}"
        with _open_with_redirects(url, {"Authorization": f"Bearer {bearer}"}) as r:
            obj = json.loads(r.read(131072).decode("utf-8"))
        for f in obj.get("files", []):
            fid = str(f.get("id", ""))
            fname = str(f.get("name", ""))
            if DRIVE_ID_RE.fullmatch(fid) and SAFE_NAME_RE.fullmatch(fname):
                results.append({"id": fid, "name": fname})
        page_token = obj.get("nextPageToken")
        if not page_token:
            break
    return results


def _find_file(bearer: str, folder_id: str, name: str) -> str | None:
    if not SAFE_NAME_RE.fullmatch(name) or not DRIVE_ID_RE.fullmatch(folder_id):
        raise ValueError("Unsafe Drive lookup parameter.")
    items = _list_files_query(bearer, f"name = '{name}' and '{folder_id}' in parents and trashed = false")
    return items[0]["id"] if items else None


def _download_bounded(bearer: str, file_id: str, max_bytes: int) -> bytes:
    if not DRIVE_ID_RE.fullmatch(file_id):
        raise ValueError("Unsafe Drive fileId.")
    with _open_with_redirects(f"{FILES_URL}/{file_id}?alt=media", {"Authorization": f"Bearer {bearer}"}) as r:
        data = r.read(max_bytes + 1)
    if len(data) > max_bytes:
        raise ValueError("Downloaded object exceeds max size.")
    return data


def _stream_upload_file(bearer: str, folder_id: str, name: str, path: Path) -> str:
    if not SAFE_NAME_RE.fullmatch(name) or not DRIVE_ID_RE.fullmatch(folder_id):
        raise ValueError("Unsafe upload target.")
    size = path.stat().st_size
    existing = _find_file(bearer, folder_id, name)
    if existing:
        with path.open("rb") as f:
            with _open_with_redirects(
                f"{UPLOAD_URL}/{existing}?uploadType=media",
                {
                    "Authorization": f"Bearer {bearer}",
                    "Content-Type": "application/octet-stream",
                    "Content-Length": str(size),
                },
                "PATCH",
                f,
                timeout=300,
            ) as r:
                r.read(4096)
        return existing

    meta = json.dumps({"name": name, "parents": [folder_id]}).encode("utf-8")
    init_headers = {
        "Authorization": f"Bearer {bearer}",
        "Content-Type": "application/json; charset=UTF-8",
        "X-Upload-Content-Type": "application/octet-stream",
        "X-Upload-Content-Length": str(size),
    }
    with _open_with_redirects(f"{UPLOAD_URL}?uploadType=resumable&fields=id", init_headers, "POST", meta) as r:
        upload_uri = r.headers.get("Location")
    if not upload_uri:
        raise RuntimeError("Drive resumable upload did not return Location URI.")
    _validate_url(upload_uri, allow_dl=False)
    with path.open("rb") as f:
        with _open_with_redirects(
            upload_uri,
            {
                "Content-Type": "application/octet-stream",
                "Content-Length": str(size),
            },
            "PUT",
            f,
            timeout=300,
        ) as r:
            resp = json.loads(r.read(65536).decode("utf-8"))
    fid = str(resp.get("id", ""))
    if not DRIVE_ID_RE.fullmatch(fid):
        raise RuntimeError("Upload response missing valid file id.")
    return fid


def _delete_file(bearer: str, file_id: str) -> None:
    if not DRIVE_ID_RE.fullmatch(file_id):
        raise ValueError("Unsafe delete fileId.")
    with _open_with_redirects(f"{FILES_URL}/{file_id}", {"Authorization": f"Bearer {bearer}"}, "DELETE") as r:
        r.read(1024)


def _prune_old_adapters(bearer: str, folder_id: str, persona_tag: str, keep_names: set[str]) -> None:
    """Strictly keeps active + 1 previous backup adapter file on Drive."""
    prefix = f"adapter_{persona_tag}_"
    items = _list_files_query(
        bearer,
        f"name contains '{prefix}' and '{folder_id}' in parents and trashed = false",
    )
    pattern = re.compile(rf"\Aadapter_{persona_tag}_[a-zA-Z0-9._-]{{1,32}}\.gguf\.enc\Z")
    for item in items:
        if pattern.fullmatch(item["name"]) and item["name"] not in keep_names:
            try:
                _delete_file(bearer, item["id"])
            except Exception:
                pass


def _zero_overwrite_file(p: Path) -> None:
    if p.is_symlink() or not p.is_file():
        return
    rem = p.stat().st_size
    buf = bytearray(min(65536, max(1, rem)))
    with p.open("r+b") as f:
        while rem > 0:
            n = min(len(buf), rem)
            f.write(buf[:n])
            rem -= n
        f.flush()
        os.fsync(f.fileno())
    p.unlink(missing_ok=True)


def _wipe_path_safe(p: Path) -> None:
    try:
        if p.is_symlink():
            p.unlink(missing_ok=True)
        elif p.is_dir():
            for child in list(p.rglob("*")):
                try:
                    if child.is_symlink():
                        child.unlink(missing_ok=True)
                    elif child.is_file():
                        _zero_overwrite_file(child)
                except Exception:
                    pass
            shutil.rmtree(p, ignore_errors=True)
        elif p.is_file():
            _zero_overwrite_file(p)
    except Exception:
        pass


def _load_helpers():
    if "load_jsonl_records_from_envelope" in globals() and "split_and_build_sft" in globals():
        return sys.modules[__name__], sys.modules[__name__]
    root = Path(__file__).resolve().parent.parent
    sys.path.insert(0, str(root))
    import crypto_envelope as ce  # type: ignore[import-not-found]
    import dataset_builder as db  # type: ignore[import-not-found]
    return ce, db


def _publish_train_status(bearer: str, folder_id: str, persona_tag: str, state: str, run_tmp: Path) -> None:
    """Publishes a tiny non-sensitive status heartbeat to Drive (safe when user's PC is off)."""
    if state not in ("idle", "training", "error"):
        return
    try:
        st_path = run_tmp / "train_status.json"
        st_path.write_text(
            json.dumps({
                "schemaVersion": 1,
                "personaTag": persona_tag,
                "state": state,
                "updatedAtMs": int(time.time() * 1000),
            }),
            encoding="utf-8",
        )
        _stream_upload_file(bearer, folder_id, f"train_status_{persona_tag}.json", st_path)
    except Exception:
        pass


def _fetch_prev_manifest(bearer: str, folder_id: str, manifest_name: str, ce) -> dict[str, Any] | None:
    mid = _find_file(bearer, folder_id, manifest_name)
    if not mid:
        return None
    raw = _download_bounded(bearer, mid, MAX_MANIFEST_BYTES)
    text = raw.decode("utf-8")
    ce._require_safe_json_depth(text, 4)
    obj = json.loads(text)
    return obj if isinstance(obj, dict) else None


def _sanitize_secret_error(exc: Exception, secret_vals: list[str]) -> str:
    msg = str(exc).replace("\r", " ").replace("\n", " ").strip()
    tok = os.environ.get("KAGGLE_USER_SECRETS_TOKEN") or ""
    for sv in (*secret_vals, tok):
        if sv and len(sv) >= 4:
            msg = msg.replace(sv, "[REDACTED]")
    msg = re.sub(r"\?\S+", "?[REDACTED]", msg)
    msg = re.sub(r"(?i)bearer\s+\S+", "Bearer [REDACTED]", msg)
    msg = re.sub(r"[A-Za-z0-9+/=._-]{28,}", "[REDACTED]", msg)
    return msg[:160]


def _read_secret_retry(
    secrets_client: Any,
    name: str,
    required: bool = True,
    attempts: int = 3,
) -> str:
    last_exc: Exception | None = None
    for attempt in range(1, attempts + 1):
        try:
            val = secrets_client.get_secret(name) or ""
            if not isinstance(val, str):
                raise ValueError("Secret value is not text.")
            return val
        except OSError as exc:
            last_exc = exc
            if attempt < attempts:
                time.sleep(2.0)
                continue
            if required:
                raise
            print(
                f"[warn] optional secret '{name}' unavailable after {attempts} attempts: {type(exc).__name__}",
                flush=True,
            )
            return ""
        except Exception as exc:
            if required:
                raise
            print(
                f"[warn] optional secret '{name}' unavailable: {type(exc).__name__}",
                flush=True,
            )
            return ""
    if last_exc and required:
        raise last_exc
    return ""


def main() -> None:
    orig_cwd = os.getcwd()
    run_tmp: Path | None = None
    torch = None
    passphrase = client_id = client_secret = refresh_token = signing_key_b64 = persona_tag = bearer = None
    pinned_llama_commit = base_model_rev = None
    folder_id = None
    manifest = None
    model = tokenizer = trainer = dpo_trainer = None
    train_rows = holdout_rows = dpo_rows = None
    loaded_secrets: list[str] = []
    current_secret = "UserSecretsClient()"
    stage = "reading_secrets"
    try:
        # Read & validate secrets FIRST — before pip install / unsloth / os.chdir — so
        # package upgrades cannot break kaggle_secrets and failures happen in ~2s instead of 75s.
        print(f"[stage] {stage}", flush=True)
        from kaggle_secrets import UserSecretsClient

        secrets = UserSecretsClient()

        def _req(name: str, strip: bool = True) -> str:
            nonlocal current_secret
            current_secret = name
            val = _read_secret_retry(secrets, name, required=True)
            val = val.strip() if strip else val
            if val:
                loaded_secrets.append(val)
            return val

        def _opt(name: str) -> str:
            nonlocal current_secret
            current_secret = name
            val = _read_secret_retry(secrets, name, required=False).strip()
            if val:
                loaded_secrets.append(val)
            return val

        passphrase = _req("MICHAEL_SYNC_PASSPHRASE", strip=False)
        client_id = _req("MICHAEL_GDRIVE_CLIENT_ID")
        client_secret = _opt("MICHAEL_GDRIVE_CLIENT_SECRET")
        refresh_token = _req("MICHAEL_GDRIVE_REFRESH_TOKEN")
        signing_key_b64 = _req("MICHAEL_MANIFEST_SIGNING_KEY_B64")
        persona_tag = _req("MICHAEL_PERSONA_TAG").lower()
        pinned_llama_commit = _req("MICHAEL_LLAMA_CPP_COMMIT").lower()
        base_model_rev = _opt("MICHAEL_BASE_MODEL_REVISION").lower()

        current_secret = "validation"
        if not passphrase:
            raise ValueError("MICHAEL_SYNC_PASSPHRASE is empty.")
        if not client_id:
            raise ValueError("MICHAEL_GDRIVE_CLIENT_ID is empty.")
        if not refresh_token:
            raise ValueError("MICHAEL_GDRIVE_REFRESH_TOKEN is empty.")
        if not signing_key_b64:
            raise ValueError("MICHAEL_MANIFEST_SIGNING_KEY_B64 is empty.")
        if not re.fullmatch(r"\A[a-f0-9]{16}\Z", persona_tag):
            raise ValueError("MICHAEL_PERSONA_TAG must be 16 lowercase hex chars.")
        if not HEX40_RE.fullmatch(pinned_llama_commit):
            raise RuntimeError(
                "MICHAEL_LLAMA_CPP_COMMIT is required (40-char hex git commit SHA of ggml-org/llama.cpp)."
            )
        if base_model_rev and not HEX40_RE.fullmatch(base_model_rev):
            raise ValueError("MICHAEL_BASE_MODEL_REVISION must be a 40-char hex commit SHA.")

        stage = "install_deps"
        print(f"[stage] {stage}", flush=True)
        _install_deps()
        # Rebind cryptography symbols after pip install when running as single-file bundle.
        if "AESGCM" in globals() and globals()["AESGCM"] is None:
            from cryptography.hazmat.primitives import hashes as _h, serialization as _ser
            from cryptography.hazmat.primitives.asymmetric import ec as _ec
            from cryptography.hazmat.primitives.ciphers.aead import AESGCM as _AESGCM
            globals()["hashes"] = _h
            globals()["serialization"] = _ser
            globals()["ec"] = _ec
            globals()["AESGCM"] = _AESGCM
        ce, db = _load_helpers()

        stage = "init_runtime"
        print(f"[stage] {stage}", flush=True)
        ce._load_ec_private_key(signing_key_b64)

        # Import unsloth BEFORE trl/datasets/torch so all memory & speed patches apply cleanly.
        from unsloth import FastLanguageModel, PatchDPOTrainer
        import datasets
        import torch as _torch
        from datasets import Dataset
        from trl import DPOConfig, DPOTrainer, SFTConfig, SFTTrainer

        torch = _torch
        datasets.disable_caching()
        # Fresh unpredictable temp dir; chdir so Unsloth/HF scratch stays OUT of /kaggle/working.
        run_tmp = Path(tempfile.mkdtemp(prefix="mcl_run_"))
        os.chdir(str(run_tmp))
        adapter_dir = run_tmp / "adapter_out"
        adapter_gguf = run_tmp / "lora.gguf"
        adapter_enc = run_tmp / "lora.gguf.enc"
        manifest_tmp = run_tmp / "manifest.json"
        llama_dir = run_tmp / "llama.cpp"
        sft_dir = run_tmp / "sft_out"
        dpo_dir = run_tmp / "dpo_out"

        stage = "oauth_token"
        print(f"[stage] {stage}", flush=True)
        bearer = _get_token(client_id, client_secret, refresh_token)
        stage = "find_folder"
        print(f"[stage] {stage}", flush=True)
        folder_id = _find_folder(bearer)
        merged_name = f"merged_{persona_tag}.jsonl.enc"
        merged_id = _find_file(bearer, folder_id, merged_name)
        if not merged_id:
            raise RuntimeError("Merged encrypted dataset not found in Google Drive/Michael.")

        stage = "download_dataset"
        print(f"[stage] {stage}", flush=True)
        enc_blob = _download_bounded(bearer, merged_id, MAX_ENC_DATASET)
        dataset_digest = hashlib.sha256(enc_blob).hexdigest()

        stage = "decrypt_dataset"
        print(f"[stage] {stage}", flush=True)
        vault = ce.load_jsonl_records_from_envelope(enc_blob, passphrase)
        del enc_blob
        pid = ce.validate_persona_id(vault["meta"]["personaId"])
        if ce.persona_tag(pid) != persona_tag:
            raise ValueError("Decrypted dataset persona does not match MICHAEL_PERSONA_TAG.")

        non_holdout_count = sum(
            1 for a in vault["answers"]
            if a.get("isHoldout") is not True and not db.is_holdout_prompt(pid, str(a.get("promptId") or ""))
        )
        print(f"NonHoldout={non_holdout_count} | RawDPO={len(vault['dpo'])}")
        if non_holdout_count < 10:
            raise RuntimeError("Need at least 10 non-holdout answers before training.")

        _publish_train_status(bearer, folder_id, persona_tag, "training", run_tmp)

        train_rows, holdout_rows = db.split_and_build_sft(
            vault["answers"], persona_id=pid, replay_ratio=0.25
        )
        holdout_prompts = {h["prompt"] for h in holdout_rows}
        dpo_rows = db.build_dpo_rows(vault["dpo"], holdout_prompts=holdout_prompts, persona_id=pid)
        del vault

        print(f"SFT={len(train_rows)} | Holdout={len(holdout_rows)} | DPO={len(dpo_rows)}")

        load_kwargs: dict[str, Any] = {
            "model_name": BASE_MODEL,
            "max_seq_length": 2048,
            "dtype": None,
            "load_in_4bit": True,
        }
        if base_model_rev:
            load_kwargs["revision"] = base_model_rev
        stage = "load_model"
        print(f"[stage] {stage}", flush=True)
        model, tokenizer = FastLanguageModel.from_pretrained(**load_kwargs)
        model = FastLanguageModel.get_peft_model(
            model,
            r=16,
            target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"],
            lora_alpha=16,
            lora_dropout=0.0,
            bias="none",
            use_gradient_checkpointing="unsloth",
            random_state=3407,
        )

        def render_chat(ex):
            return {
                "text": tokenizer.apply_chat_template(
                    ex["messages"], tokenize=False, add_generation_prompt=False, enable_thinking=False
                )
            }

        sft_ds = Dataset.from_list(train_rows).map(render_chat, keep_in_memory=True)
        trainer = SFTTrainer(
            model=model,
            processing_class=tokenizer,
            train_dataset=sft_ds,
            args=SFTConfig(
                dataset_text_field="text",
                max_length=2048,
                per_device_train_batch_size=2,
                gradient_accumulation_steps=4,
                warmup_steps=5,
                num_train_epochs=3,
                learning_rate=2e-4,
                fp16=not torch.cuda.is_bf16_supported(),
                bf16=torch.cuda.is_bf16_supported(),
                logging_steps=10,
                save_strategy="no",
                optim="adamw_8bit",
                weight_decay=0.01,
                lr_scheduler_type="cosine",
                output_dir=str(sft_dir),
                report_to="none",
            ),
        )
        stage = "sft_train"
        print(f"[stage] {stage}", flush=True)
        trainer.train()

        if len(dpo_rows) >= 10:
            PatchDPOTrainer()
            fmt_dpo = [
                {
                    "prompt": tokenizer.apply_chat_template(
                        item["prompt_messages"],
                        tokenize=False,
                        add_generation_prompt=True,
                        enable_thinking=False,
                    ),
                    "chosen": item["chosen"],
                    "rejected": item["rejected"],
                }
                for item in dpo_rows
            ]
            dpo_ds = Dataset.from_list(fmt_dpo)
            dpo_trainer = DPOTrainer(
                model=model,
                ref_model=None,
                processing_class=tokenizer,
                train_dataset=dpo_ds,
                args=DPOConfig(
                    beta=0.1,
                    per_device_train_batch_size=1,
                    gradient_accumulation_steps=4,
                    num_train_epochs=1,
                    learning_rate=5e-5,
                    fp16=not torch.cuda.is_bf16_supported(),
                    bf16=torch.cuda.is_bf16_supported(),
                    logging_steps=10,
                    save_strategy="no",
                    output_dir=str(dpo_dir),
                    report_to="none",
                ),
            )
            stage = "dpo_train"
            print(f"[stage] {stage}", flush=True)
            dpo_trainer.train()

        model.save_pretrained(str(adapter_dir))
        tokenizer.save_pretrained(str(adapter_dir))

        stage = "convert_gguf"
        print(f"[stage] {stage}", flush=True)
        # Mandatory pinned commit SHA checkout (zero unpinned HEAD clone).
        subprocess.check_call(["git", "init", str(llama_dir)])
        subprocess.check_call(["git", "-C", str(llama_dir), "remote", "add", "origin", "https://github.com/ggml-org/llama.cpp.git"])
        subprocess.check_call(["git", "-C", str(llama_dir), "fetch", "--depth", "1", "origin", pinned_llama_commit])
        subprocess.check_call(["git", "-C", str(llama_dir), "checkout", "--detach", "FETCH_HEAD"])

        subprocess.check_call([
            sys.executable, str(llama_dir / "convert_lora_to_gguf.py"),
            "--outtype", "q8_0", "--outfile", str(adapter_gguf), str(adapter_dir),
        ])

        plain_size = adapter_gguf.stat().st_size
        h_plain = hashlib.sha256()
        with adapter_gguf.open("rb") as fin:
            for chunk in iter(lambda: fin.read(1024 * 1024), b""):
                h_plain.update(chunk)
        adapter_sha = h_plain.hexdigest()

        stage = "encrypt_and_upload"
        print(f"[stage] {stage}", flush=True)
        with adapter_gguf.open("rb") as fin, adapter_enc.open("wb") as fout:
            enc_sha = ce.encrypt_stream_mca1(fin, plain_size, fout, passphrase)

        manifest_name = f"manifest_{persona_tag}.json"
        prev_manifest = None
        try:
            prev_manifest = _fetch_prev_manifest(bearer, folder_id, manifest_name, ce)
        except Exception:
            prev_manifest = None

        now_ms = int(time.time() * 1000)
        prev_ts = 0
        prev_enc_name = None
        if prev_manifest:
            ts = prev_manifest.get("createdAtMs")
            if type(ts) is int and 0 < ts <= now_ms + MAX_CLOCK_SKEW_MS:
                prev_ts = ts
            fn = prev_manifest.get("encFileName")
            if isinstance(fn, str) and SAFE_NAME_RE.fullmatch(fn):
                prev_enc_name = fn

        created_ms = max(now_ms, prev_ts + 1)
        version = time.strftime("v%Y%m%d_%H%M%S", time.gmtime(created_ms / 1000))
        enc_file_name = f"adapter_{persona_tag}_{version}.gguf.enc"

        manifest = ce.sign_manifest_ecdsa(signing_key_b64, {
            "schemaVersion": 2,
            "personaTag": persona_tag,
            "version": version,
            "createdAtMs": created_ms,
            "adapterSha256": adapter_sha,
            "encSha256": enc_sha,
            "sizeBytes": plain_size,
            "baseModel": BASE_MODEL_MANIFEST_ID,
            "datasetDigest": dataset_digest,
            "encFileName": enc_file_name,
        })
        manifest_tmp.write_text(json.dumps(manifest), encoding="utf-8")

        # Versioned upload -> signed manifest commit -> prune (strictly active + 1 backup!).
        _stream_upload_file(bearer, folder_id, enc_file_name, adapter_enc)
        _stream_upload_file(bearer, folder_id, manifest_name, manifest_tmp)
        keep_set = {enc_file_name}
        if prev_enc_name:
            keep_set.add(prev_enc_name)
        _prune_old_adapters(bearer, folder_id, persona_tag, keep_set)
        _publish_train_status(bearer, folder_id, persona_tag, "idle", run_tmp)
        print(f"Published encrypted adapter {version} ({round(plain_size / (1024 * 1024), 1)} MB).")
    except Exception as exc:
        if stage == "reading_secrets":
            has_tok = bool(os.environ.get("KAGGLE_USER_SECRETS_TOKEN"))
            has_url = bool(os.environ.get("KAGGLE_URL_BASE"))
            detail = _sanitize_secret_error(exc, loaded_secrets)
            print(
                f"Training job failed safely at stage '{stage}' "
                f"(secret={current_secret}, secrets_token_present={has_tok}, "
                f"url_base_present={has_url}): {type(exc).__name__}: {detail}",
                file=sys.stderr,
                flush=True,
            )
        else:
            print(
                f"Training job failed safely at stage '{stage}': {type(exc).__name__}",
                file=sys.stderr,
                flush=True,
            )
        if bearer and folder_id and persona_tag and run_tmp is not None:
            _publish_train_status(bearer, folder_id, persona_tag, "error", run_tmp)
        raise SystemExit(1) from None
    finally:
        try:
            os.chdir(orig_cwd)
        except Exception:
            pass
        if run_tmp is not None:
            _wipe_path_safe(run_tmp)
        _wipe_path_safe(Path.home() / ".cache" / "huggingface" / "datasets")
        loaded_secrets.clear()
        del loaded_secrets
        del model, tokenizer, trainer, dpo_trainer, train_rows, holdout_rows, dpo_rows
        del passphrase, client_id, client_secret, refresh_token, signing_key_b64, persona_tag, bearer, manifest
        del pinned_llama_commit, base_model_rev
        gc.collect()
        if torch is not None and torch.cuda.is_available():
            torch.cuda.empty_cache()


if __name__ == "__main__":
    main()
