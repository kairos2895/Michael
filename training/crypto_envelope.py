"""Cross-platform MCL1 encrypted envelope (PBKDF2-HMAC-SHA256 + AES-256-GCM).

Byte-for-byte compatible with:
  - Android: app/src/main/java/com/kairos/michael/crypto/CryptoEnvelope.kt
  - Web PWA: web/crypto.js

Header layout (57 bytes, authenticated as AES-GCM AAD):
  [0..3]   Magic "MCL1"
  [4]      Version = 0x01
  [5..8]   PBKDF2 iterations (uint32 big-endian)
  [9..40]  Salt (32 bytes)
  [41..52] AES-GCM IV (12 bytes)
  [53..56] Plaintext payload length (uint32 big-endian)
  [57..]   AES-256-GCM ciphertext + 16-byte tag
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import re
import struct
import sys
import time
from getpass import getpass
from typing import Any, BinaryIO

try:
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except ImportError as exc:  # pragma: no cover - surfaced clearly at CLI runtime
    raise SystemExit(
        "Missing dependency 'cryptography'. Install with: pip install cryptography"
    ) from exc

MAGIC = b"MCL1"
VERSION = 1
HEADER_FMT = ">4sBI32s12sI"
HEADER_SIZE = struct.calcsize(HEADER_FMT)  # 57
SALT_SIZE = 32
IV_SIZE = 12
TAG_SIZE = 16
KEY_SIZE = 32

DEFAULT_ITERATIONS = 600_000
MIN_ITERATIONS = 100_000
MAX_ITERATIONS = 2_000_000
MIN_PASSPHRASE_CODEPOINTS = 10
MAX_PASSPHRASE_CODEPOINTS = 256
MAX_PAYLOAD_BYTES = 16 * 1024 * 1024
MAX_ENVELOPE_BYTES = 20 * 1024 * 1024
MAX_RECORDS = 10_000
MAX_JSON_DEPTH = 16

PERSONA_ID_RE = re.compile(r"\A[a-z0-9][a-z0-9_-]{0,31}\Z")
ID_RE = re.compile(r"\A[a-zA-Z0-9_-]{1,64}\Z")
TAG_RE = re.compile(r"\A[a-z0-9_-]{1,32}\Z")
VALID_AXES = {"voice", "dilemma", "priorities", "social", "heuristics", "taste", "reflection"}
VALID_FORMATS = {"text", "choice", "ranking"}


def validate_persona_id(persona_id: Any) -> str:
    if not isinstance(persona_id, str) or not PERSONA_ID_RE.fullmatch(persona_id):
        raise ValueError("Invalid personaId (must match ^[a-z0-9][a-z0-9_-]{0,31}$).")
    return persona_id


def _validate_passphrase(passphrase: str) -> bytes:
    if not isinstance(passphrase, str):
        raise ValueError("Passphrase must be text.")
    if len(passphrase) < MIN_PASSPHRASE_CODEPOINTS:
        raise ValueError(f"Passphrase must be at least {MIN_PASSPHRASE_CODEPOINTS} characters.")
    if len(passphrase) > MAX_PASSPHRASE_CODEPOINTS:
        raise ValueError(f"Passphrase must be at most {MAX_PASSPHRASE_CODEPOINTS} characters.")
    return passphrase.encode("utf-8")


def _require_safe_json_depth(text: str, max_depth: int = MAX_JSON_DEPTH) -> None:
    depth = 0
    in_string = False
    escaped = False
    for ch in text:
        if in_string:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_string = False
        else:
            if ch == '"':
                in_string = True
            elif ch in "{[":
                depth += 1
                if depth > max_depth:
                    raise ValueError("JSON nesting exceeds safe limit.")
            elif ch in "}]":
                depth -= 1
                if depth < 0:
                    raise ValueError("Malformed JSON structure.")
    if in_string or depth != 0:
        raise ValueError("Malformed JSON structure.")


def _validate_answer(obj: dict[str, Any], expected_persona: str) -> dict[str, Any]:
    if obj.get("personaId") != expected_persona:
        raise ValueError("Answer personaId mismatch.")
    rec_id = obj.get("id")
    if not isinstance(rec_id, str) or not ID_RE.match(rec_id):
        raise ValueError("Invalid answer id.")
    prompt_id = obj.get("promptId")
    if not isinstance(prompt_id, str) or not ID_RE.match(prompt_id):
        raise ValueError("Invalid promptId.")
    axis = obj.get("axis", "reflection")
    if axis not in VALID_AXES:
        raise ValueError("Invalid axis.")
    ctx = obj.get("contextTag", "general")
    if not isinstance(ctx, str) or not TAG_RE.match(ctx):
        raise ValueError("Invalid contextTag.")
    fmt = obj.get("format", "text")
    if fmt not in VALID_FORMATS:
        raise ValueError("Invalid format.")
    question = obj.get("question")
    if not isinstance(question, str) or not (1 <= len(question) <= 600):
        raise ValueError("Invalid question length.")
    answer_text = obj.get("answerText", "")
    if not isinstance(answer_text, str) or len(answer_text) > 4000:
        raise ValueError("Invalid answerText length.")
    opts = obj.get("selectedOptions", [])
    if not isinstance(opts, list) or len(opts) > 16 or any(not isinstance(o, str) or len(o) > 200 for o in opts):
        raise ValueError("Invalid selectedOptions.")
    if not answer_text.strip() and not opts:
        raise ValueError("Answer must contain text or selectedOptions.")
    fu_q = obj.get("followUpQuestion")
    if fu_q is not None and (not isinstance(fu_q, str) or len(fu_q) > 600):
        raise ValueError("Invalid followUpQuestion.")
    fu_a = obj.get("followUpAnswer")
    if fu_a is not None and (not isinstance(fu_a, str) or len(fu_a) > 4000):
        raise ValueError("Invalid followUpAnswer.")
    conf = obj.get("confidence")
    if conf is not None and (type(conf) is not int or not (1 <= conf <= 5)):
        raise ValueError("Invalid confidence value.")
    return obj


def _validate_dpo(obj: dict[str, Any], expected_persona: str) -> dict[str, Any]:
    if obj.get("personaId") != expected_persona:
        raise ValueError("DPO personaId mismatch.")
    rec_id = obj.get("id")
    if not isinstance(rec_id, str) or not ID_RE.match(rec_id):
        raise ValueError("Invalid DPO id.")
    prompt = obj.get("prompt")
    chosen = obj.get("chosen")
    rejected = obj.get("rejected")
    if not isinstance(prompt, str) or not (1 <= len(prompt) <= 600):
        raise ValueError("Invalid DPO prompt length.")
    if not isinstance(chosen, str) or not (1 <= len(chosen) <= 4000):
        raise ValueError("Invalid DPO chosen length.")
    if not isinstance(rejected, str) or not (1 <= len(rejected) <= 4000):
        raise ValueError("Invalid DPO rejected length.")
    if chosen == rejected:
        raise ValueError("DPO chosen and rejected must differ.")
    source = obj.get("source", "manual")
    if not isinstance(source, str) or not TAG_RE.match(source):
        raise ValueError("Invalid DPO source tag.")
    return obj


def _derive_key(passphrase_bytes: bytes, salt: bytes, iterations: int) -> bytearray:
    raw = hashlib.pbkdf2_hmac("sha256", passphrase_bytes, salt, iterations, dklen=KEY_SIZE)
    return bytearray(raw)


def _zeroize(buf: bytearray | None) -> None:
    if buf is None:
        return
    for i in range(len(buf)):
        buf[i] = 0


def read_envelope_bounded(path: str) -> bytes:
    if os.path.islink(path):
        raise ValueError("Symlinks are rejected.")
    size = os.path.getsize(path)
    if not (HEADER_SIZE + TAG_SIZE <= size <= MAX_ENVELOPE_BYTES):
        raise ValueError("Encrypted file size is invalid.")
    with open(path, "rb") as f:
        data = f.read(MAX_ENVELOPE_BYTES + 1)
    if len(data) > MAX_ENVELOPE_BYTES:
        raise ValueError("Encrypted file exceeds maximum allowed size.")
    return data


def encrypt_bytes(
    plaintext: bytes,
    passphrase: str,
    iterations: int = DEFAULT_ITERATIONS,
) -> bytes:
    if len(plaintext) > MAX_PAYLOAD_BYTES:
        raise ValueError("Payload exceeds maximum allowed size.")
    if not (MIN_ITERATIONS <= iterations <= MAX_ITERATIONS):
        raise ValueError("Invalid PBKDF2 iteration count.")

    pw_buf = bytearray(_validate_passphrase(passphrase))
    key_buf: bytearray | None = None
    try:
        salt = os.urandom(SALT_SIZE)
        iv = os.urandom(IV_SIZE)
        key_buf = _derive_key(pw_buf, salt, iterations)
        header = struct.pack(HEADER_FMT, MAGIC, VERSION, iterations, salt, iv, len(plaintext))
        ct = AESGCM(bytes(key_buf)).encrypt(iv, plaintext, header)
        return header + ct
    finally:
        _zeroize(pw_buf)
        _zeroize(key_buf)


def decrypt_bytes(envelope: bytes, passphrase: str) -> bytes:
    if not (HEADER_SIZE + TAG_SIZE <= len(envelope) <= MAX_ENVELOPE_BYTES):
        raise ValueError("Encrypted file size is invalid.")

    pw_buf = bytearray(_validate_passphrase(passphrase))
    key_buf: bytearray | None = None
    try:
        header = envelope[:HEADER_SIZE]
        magic, version, iterations, salt, iv, payload_len = struct.unpack(HEADER_FMT, header)
        if magic != MAGIC:
            raise ValueError("Not a valid MCL1 encrypted file.")
        if version != VERSION:
            raise ValueError("Unsupported MCL1 format version.")
        if not (MIN_ITERATIONS <= iterations <= MAX_ITERATIONS):
            raise ValueError("Unsupported KDF iteration count.")
        if payload_len > MAX_PAYLOAD_BYTES:
            raise ValueError("Declared payload size exceeds limit.")
        if len(envelope) != HEADER_SIZE + payload_len + TAG_SIZE:
            raise ValueError("Encrypted file length does not match authenticated header.")

        key_buf = _derive_key(pw_buf, salt, iterations)
        plaintext = AESGCM(bytes(key_buf)).decrypt(iv, envelope[HEADER_SIZE:], header)
        if len(plaintext) != payload_len:
            raise ValueError("Decrypted payload length mismatch.")
        return plaintext
    finally:
        _zeroize(pw_buf)
        _zeroize(key_buf)


def load_jsonl_records_from_envelope(envelope_bytes: bytes, passphrase: str) -> dict[str, Any]:
    """Decrypts strictly in memory and validates schema, nesting, and single line-0 meta."""
    raw = decrypt_bytes(envelope_bytes, passphrase)
    text = raw.decode("utf-8", errors="strict")
    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    if not lines or len(lines) > MAX_RECORDS + 1:
        raise ValueError("Import contains invalid number of records.")

    meta: dict[str, Any] | None = None
    persona_id: str = ""
    answers: list[dict[str, Any]] = []
    dpo_pairs: list[dict[str, Any]] = []
    seen_ans: set[str] = set()
    seen_dpo: set[str] = set()

    for idx, ln in enumerate(lines):
        _require_safe_json_depth(ln)
        obj = json.loads(ln)
        if not isinstance(obj, dict):
            raise ValueError("Invalid JSONL line object.")
        rec_type = obj.get("type")
        if idx == 0:
            if rec_type != "meta":
                raise ValueError("First line must be a meta header.")
            schema_v = obj.get("schemaVersion")
            if type(schema_v) is not int or schema_v != 1:
                raise ValueError("Unsupported schemaVersion in metadata.")
            persona_id = validate_persona_id(obj.get("personaId"))
            meta = obj
            continue

        if rec_type == "answer":
            _validate_answer(obj, persona_id)
            if obj["id"] not in seen_ans:
                seen_ans.add(obj["id"])
                answers.append(obj)
        elif rec_type == "dpo":
            _validate_dpo(obj, persona_id)
            if obj["id"] not in seen_dpo:
                seen_dpo.add(obj["id"])
                dpo_pairs.append(obj)
        else:
            raise ValueError("Unknown or duplicate record type.")

    if meta is None:
        raise ValueError("Missing required meta header line.")

    return {"meta": meta, "answers": answers, "dpo": dpo_pairs}


def dump_jsonl_envelope(
    persona_id: str,
    answers: list[dict[str, Any]],
    dpo_pairs: list[dict[str, Any]],
    passphrase: str,
    iterations: int = DEFAULT_ITERATIONS,
) -> bytes:
    pid = validate_persona_id(persona_id)
    if len(answers) + len(dpo_pairs) > MAX_RECORDS:
        raise ValueError("Too many records to export.")
    for a in answers:
        _validate_answer(a, pid)
    for d in dpo_pairs:
        _validate_dpo(d, pid)

    meta = {
        "type": "meta",
        "schemaVersion": 1,
        "personaId": pid,
        "exportedAtMs": int(time.time() * 1000),
        "answerCount": len(answers),
        "dpoCount": len(dpo_pairs),
    }
    lines = [json.dumps(meta, ensure_ascii=False)]
    lines.extend(json.dumps(a, ensure_ascii=False) for a in answers)
    lines.extend(json.dumps(d, ensure_ascii=False) for d in dpo_pairs)
    payload = ("\n".join(lines) + "\n").encode("utf-8")
    return encrypt_bytes(payload, passphrase, iterations=iterations)


def _cli() -> None:
    if len(sys.argv) < 3 or sys.argv[1] != "inspect":
        raise SystemExit("Usage: python crypto_envelope.py inspect <file.jsonl.enc>")

    blob = read_envelope_bounded(sys.argv[2])
    pw = getpass("Passphrase: ")
    data = load_jsonl_records_from_envelope(blob, pw)
    del pw
    # Prints counts only — never echoes personal text or personaId to stdout/logs.
    print(
        f"OK | schemaVersion={data['meta']['schemaVersion']} "
        f"| answers={len(data['answers'])} | dpo={len(data['dpo'])}"
    )


# ---------------------------------------------------------------------------
# MCA1 Streaming Chunked Adapter Encryption & ECDSA P-256 Manifest Signing
# Byte-for-byte compatible with Android SyncCrypto.kt
# ---------------------------------------------------------------------------
MCA_MAGIC = b"MCA1"
MCA_VERSION = 1
MCA_HEADER_FMT = ">4sBI32sIIQ"
MCA_HEADER_SIZE = struct.calcsize(MCA_HEADER_FMT)  # 57 bytes
DEFAULT_CHUNK_SIZE = 1024 * 1024  # 1 MB
MAX_CHUNK_SIZE = 4 * 1024 * 1024
MAX_ADAPTER_BYTES = 250 * 1024 * 1024
MAX_ADAPTER_CIPHERTEXT_BYTES = MAX_ADAPTER_BYTES + 4 * 1024 * 1024
MAX_CLOCK_SKEW_MS = 24 * 60 * 60 * 1000
ENC_FILE_RE = re.compile(r"\Aadapter_[a-f0-9]{16}_[a-zA-Z0-9._-]{1,32}\.gguf\.enc\Z")


def persona_tag(persona_id: str) -> str:
    """Privacy-preserving 16-hex identifier so raw personaId never appears on Drive."""
    validate_persona_id(persona_id)
    return hashlib.sha256(f"michael-sync-tag-v1:{persona_id}".encode("utf-8")).hexdigest()[:16]


def is_valid_enc_filename(enc_file_name: Any, tag: str, version: str) -> bool:
    if not isinstance(enc_file_name, str) or not isinstance(tag, str) or not isinstance(version, str):
        return False
    if not re.fullmatch(r"\A[a-f0-9]{16}\Z", tag) or not re.fullmatch(r"\A[a-zA-Z0-9._-]{1,32}\Z", version):
        return False
    return bool(ENC_FILE_RE.fullmatch(enc_file_name)) and enc_file_name == f"adapter_{tag}_{version}.gguf.enc"


def generate_manifest_keypair() -> tuple[str, str]:
    """Generates an ECDSA P-256 keypair returning (private_pkcs8_b64, public_spki_b64).

    Zero passphrase material is embedded — Android holds ONLY public_spki_b64.
    """
    priv = ec.generate_private_key(ec.SECP256R1())
    priv_der = priv.private_bytes(
        encoding=serialization.Encoding.DER,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    )
    pub_der = priv.public_key().public_bytes(
        encoding=serialization.Encoding.DER,
        format=serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    return base64.b64encode(priv_der).decode("ascii"), base64.b64encode(pub_der).decode("ascii")


def public_key_b64_from_private(private_key_b64: str) -> str:
    priv = _load_ec_private_key(private_key_b64)
    pub_der = priv.public_key().public_bytes(
        encoding=serialization.Encoding.DER,
        format=serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    return base64.b64encode(pub_der).decode("ascii")


def _load_ec_private_key(private_key_b64: str):
    if not isinstance(private_key_b64, str) or not (100 <= len(private_key_b64.strip()) <= 512):
        raise ValueError("Invalid ECDSA private key length.")
    der = base64.b64decode(private_key_b64.strip(), validate=True)
    key = serialization.load_der_private_key(der, password=None)
    if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError("Manifest signing key must be ECDSA P-256 (SECP256R1).")
    return key


def _load_ec_public_key(public_key_b64: str):
    if not isinstance(public_key_b64, str) or not (80 <= len(public_key_b64.strip()) <= 256):
        raise ValueError("Invalid ECDSA public key length.")
    der = base64.b64decode(public_key_b64.strip(), validate=True)
    if not (64 <= len(der) <= 160):
        raise ValueError("Invalid ECDSA SPKI DER size.")
    key = serialization.load_der_public_key(der)
    if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError("Manifest verify key must be ECDSA P-256 (SECP256R1).")
    return key


def canonical_manifest_string(
    tag: str,
    version: str,
    created_at_ms: int,
    adapter_sha256: str,
    enc_sha256: str,
    size_bytes: int,
    base_model: str,
    dataset_digest: str,
    enc_file_name: str,
) -> str:
    if not isinstance(tag, str) or not re.fullmatch(r"\A[a-f0-9]{16}\Z", tag):
        raise ValueError("Invalid personaTag in manifest.")
    if not isinstance(version, str) or not re.fullmatch(r"\A[a-zA-Z0-9._-]{1,32}\Z", version):
        raise ValueError("Invalid version in manifest.")
    if type(created_at_ms) is not int or created_at_ms <= 0:
        raise ValueError("Invalid createdAtMs in manifest.")
    if type(size_bytes) is not int or not (1 <= size_bytes <= MAX_ADAPTER_BYTES):
        raise ValueError("Invalid sizeBytes in manifest.")
    if not isinstance(base_model, str) or not re.fullmatch(r"\A[a-zA-Z0-9._/-]{1,64}\Z", base_model):
        raise ValueError("Invalid baseModel in manifest.")
    a_sha = adapter_sha256.lower() if isinstance(adapter_sha256, str) else ""
    e_sha = enc_sha256.lower() if isinstance(enc_sha256, str) else ""
    d_dig = dataset_digest.lower() if isinstance(dataset_digest, str) else ""
    if not re.fullmatch(r"\A[a-f0-9]{64}\Z", a_sha):
        raise ValueError("Invalid adapterSha256 in manifest.")
    if not re.fullmatch(r"\A[a-f0-9]{64}\Z", e_sha):
        raise ValueError("Invalid encSha256 in manifest.")
    if not re.fullmatch(r"\A[a-f0-9]{64}\Z", d_dig):
        raise ValueError("Invalid datasetDigest in manifest.")
    if not is_valid_enc_filename(enc_file_name, tag, version):
        raise ValueError("Invalid encFileName in manifest.")
    return "|".join([
        "v2",
        tag,
        version,
        str(created_at_ms),
        a_sha,
        e_sha,
        str(size_bytes),
        base_model,
        d_dig,
        enc_file_name,
    ])


def sign_manifest_ecdsa(private_key_b64: str, manifest: dict[str, Any]) -> dict[str, Any]:
    priv = _load_ec_private_key(private_key_b64)
    canonical = canonical_manifest_string(
        manifest["personaTag"],
        manifest["version"],
        manifest["createdAtMs"],
        manifest["adapterSha256"],
        manifest["encSha256"],
        manifest["sizeBytes"],
        manifest["baseModel"],
        manifest["datasetDigest"],
        manifest["encFileName"],
    )
    sig_der = priv.sign(canonical.encode("utf-8"), ec.ECDSA(hashes.SHA256()))
    signed = dict(manifest)
    signed["signatureB64"] = base64.b64encode(sig_der).decode("ascii")
    return signed


def verify_manifest_ecdsa(public_key_b64: str, manifest: dict[str, Any]) -> bool:
    if not isinstance(manifest, dict) or type(manifest.get("schemaVersion")) is not int or manifest.get("schemaVersion") != 2:
        return False
    sig_b64 = manifest.get("signatureB64")
    if not isinstance(sig_b64, str) or not (80 <= len(sig_b64.strip()) <= 128):
        return False
    try:
        pub = _load_ec_public_key(public_key_b64)
        sig_der = base64.b64decode(sig_b64.strip(), validate=True)
        if not (64 <= len(sig_der) <= 80):
            return False
        canonical = canonical_manifest_string(
            manifest["personaTag"],
            manifest["version"],
            manifest["createdAtMs"],
            manifest["adapterSha256"],
            manifest["encSha256"],
            manifest["sizeBytes"],
            manifest["baseModel"],
            manifest["datasetDigest"],
            manifest["encFileName"],
        )
        pub.verify(sig_der, canonical.encode("utf-8"), ec.ECDSA(hashes.SHA256()))
        return True
    except Exception:
        return False


def encrypt_stream_mca1(
    in_stream: BinaryIO,
    plain_size: int,
    out_stream: BinaryIO,
    passphrase: str,
    iterations: int = DEFAULT_ITERATIONS,
    chunk_size: int = DEFAULT_CHUNK_SIZE,
) -> str:
    """Streams plaintext binary into MCA1 chunks and returns SHA-256 hex of ciphertext."""
    if not (1 <= plain_size <= MAX_ADAPTER_BYTES):
        raise ValueError("Adapter size out of bounds.")
    if not (4096 <= chunk_size <= MAX_CHUNK_SIZE):
        raise ValueError("Invalid chunk size.")
    if not (MIN_ITERATIONS <= iterations <= MAX_ITERATIONS):
        raise ValueError("Invalid KDF iterations.")

    pw_buf = bytearray(_validate_passphrase(passphrase))
    key_buf: bytearray | None = None
    try:
        salt = os.urandom(SALT_SIZE)
        key_buf = _derive_key(pw_buf, salt, iterations)
        total_chunks = (plain_size + chunk_size - 1) // chunk_size
        header = struct.pack(
            MCA_HEADER_FMT, MCA_MAGIC, MCA_VERSION, iterations, salt, chunk_size, total_chunks, plain_size
        )
        aes = AESGCM(bytes(key_buf))
        enc_hasher = hashlib.sha256()
        out_stream.write(header)
        enc_hasher.update(header)

        remaining = plain_size
        for idx in range(total_chunks):
            want = min(chunk_size, remaining)
            chunk = in_stream.read(want)
            if len(chunk) != want:
                raise ValueError("Unexpected EOF while encrypting adapter.")
            remaining -= want

            iv = os.urandom(IV_SIZE)
            aad = header + struct.pack(">I", idx)
            ct = aes.encrypt(iv, chunk, aad)
            len_bytes = struct.pack(">I", len(ct))
            out_stream.write(iv)
            out_stream.write(len_bytes)
            out_stream.write(ct)
            enc_hasher.update(iv)
            enc_hasher.update(len_bytes)
            enc_hasher.update(ct)

        out_stream.flush()
        return enc_hasher.hexdigest()
    finally:
        _zeroize(pw_buf)
        _zeroize(key_buf)


def decrypt_stream_mca1(
    in_stream: BinaryIO,
    out_stream: BinaryIO,
    passphrase: str,
) -> str:
    """Streams MCA1 ciphertext to plaintext, verifying every chunk tag, returning plaintext SHA-256."""
    header = in_stream.read(MCA_HEADER_SIZE)
    if len(header) != MCA_HEADER_SIZE:
        raise ValueError("Truncated MCA1 header.")
    magic, version, iterations, salt, chunk_size, total_chunks, plain_size = struct.unpack(
        MCA_HEADER_FMT, header
    )
    if magic != MCA_MAGIC or version != MCA_VERSION:
        raise ValueError("Invalid MCA1 magic or version.")
    if not (MIN_ITERATIONS <= iterations <= MAX_ITERATIONS):
        raise ValueError("Unsupported MCA1 KDF iterations.")
    if not (4096 <= chunk_size <= MAX_CHUNK_SIZE):
        raise ValueError("Invalid MCA1 chunk size.")
    if not (1 <= plain_size <= MAX_ADAPTER_BYTES):
        raise ValueError("Invalid MCA1 plain size.")
    expected_chunks = (plain_size + chunk_size - 1) // chunk_size
    if total_chunks != expected_chunks:
        raise ValueError("MCA1 chunk count mismatch.")

    pw_buf = bytearray(_validate_passphrase(passphrase))
    key_buf: bytearray | None = None
    try:
        key_buf = _derive_key(pw_buf, salt, iterations)
        aes = AESGCM(bytes(key_buf))
        plain_hasher = hashlib.sha256()
        total_written = 0

        for idx in range(total_chunks):
            expected_plain_len = chunk_size if idx < total_chunks - 1 else (plain_size - idx * chunk_size)
            iv = in_stream.read(IV_SIZE)
            if len(iv) != IV_SIZE:
                raise ValueError("Truncated MCA1 chunk IV.")
            len_raw = in_stream.read(4)
            if len(len_raw) != 4:
                raise ValueError("Truncated MCA1 chunk length.")
            (ct_len,) = struct.unpack(">I", len_raw)
            if ct_len != expected_plain_len + TAG_SIZE:
                raise ValueError("Invalid MCA1 chunk frame length.")
            ct = in_stream.read(ct_len)
            if len(ct) != ct_len:
                raise ValueError("Truncated MCA1 chunk payload.")

            aad = header + struct.pack(">I", idx)
            plain = aes.decrypt(iv, ct, aad)
            out_stream.write(plain)
            plain_hasher.update(plain)
            total_written += len(plain)
            if total_written > plain_size:
                raise ValueError("MCA1 output exceeded declared size.")

        if total_written != plain_size:
            raise ValueError("MCA1 decrypted size mismatch.")
        if in_stream.read(1):
            raise ValueError("Unexpected trailing bytes in MCA1 stream.")
        out_stream.flush()
        return plain_hasher.hexdigest()
    finally:
        _zeroize(pw_buf)
        _zeroize(key_buf)


if __name__ == "__main__":
    _cli()
