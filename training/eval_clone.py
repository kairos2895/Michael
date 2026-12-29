"""Local blind A/B evaluator helper for Michael quizzes.

NOTE: Keep evaluation holdout prompts separate from DPO training!
Use `ab` on NON-holdout active-learning prompts when generating DPO batches to import into
Michael for Stage B DPO training; use holdout prompts purely to score v1 vs v2.
"""

from __future__ import annotations

import hashlib
import json
import os
import random
import sys
import tempfile
import time
import uuid
from getpass import getpass
from pathlib import Path
from typing import Any

# Resolve sibling modules strictly from this script's directory (avoid CWD shadowing).
_SCRIPT_DIR = str(Path(__file__).resolve().parent)
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

import crypto_envelope as ce  # noqa: E402
import dataset_builder as db  # noqa: E402


def sha256_file(path: Path) -> str:
    if path.is_symlink():
        raise ValueError("Symlinks are rejected.")
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def _atomic_write_bytes(target: Path, data: bytes) -> None:
    if target.is_symlink():
        raise ValueError("Refusing to overwrite symlink.")
    fd, tmp_name = tempfile.mkstemp(dir=str(target.parent), prefix=".mcl_")
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp_name, target)
    except Exception:
        if os.path.exists(tmp_name):
            os.remove(tmp_name)
        raise


def run_blind_ab(
    candidates_json: Path,
    persona_id: str,
    export_dpo_enc: Path | None = None,
) -> None:
    pid = ce.validate_persona_id(persona_id)
    if candidates_json.is_symlink() or candidates_json.stat().st_size > ce.MAX_PAYLOAD_BYTES:
        raise ValueError("Invalid candidates JSON file.")
    raw_text = candidates_json.read_text(encoding="utf-8")
    ce._require_safe_json_depth(raw_text)
    items: list[dict[str, Any]] = json.loads(raw_text)
    if not isinstance(items, list) or not items or len(items) > ce.MAX_RECORDS:
        raise ValueError("Invalid candidates JSON file.")

    rng = random.Random()
    wins = {"v1": 0, "v2": 0, "tie": 0}
    dpo_records: list[dict[str, Any]] = []

    print(
        f"Blind A/B quiz ({len(items)} prompts). "
        "Tip: only export DPO files from NON-holdout prompts so holdout eval stays clean.\n"
    )
    for idx, item in enumerate(items, start=1):
        prompt = db.sanitize_text(item["prompt"])[:600]
        v1 = db.sanitize_text(item["v1"])[:4000]
        v2 = db.sanitize_text(item["v2"])[:4000]
        if not prompt or not v1 or not v2 or v1 == v2:
            continue
        flipped = rng.random() < 0.5
        cand_a, cand_b = (v2, v1) if flipped else (v1, v2)

        print(f"--- [{idx}/{len(items)}] ---")
        print(f"Prompt: {prompt}\n")
        print(f"[A] {cand_a}\n")
        print(f"[B] {cand_b}\n")
        pick = input("More like you? (a / b / s=skip): ").strip().lower()
        if pick not in {"a", "b"}:
            wins["tie"] += 1
            continue

        chosen, rejected = (cand_a, cand_b) if pick == "a" else (cand_b, cand_a)
        winner_model = ("v2" if flipped else "v1") if pick == "a" else ("v1" if flipped else "v2")
        wins[winner_model] += 1

        dpo_records.append(
            {
                "type": "dpo",
                "id": f"dpo_{uuid.uuid4().hex[:20]}",
                "personaId": pid,
                "prompt": prompt,
                "candidateA": cand_a,
                "candidateB": cand_b,
                "chosen": chosen,
                "rejected": rejected,
                "source": "blind_ab_eval",
                "createdAtMs": int(time.time() * 1000),
            }
        )

    print(f"\nResults: v1={wins['v1']} | v2={wins['v2']} | skipped={wins['tie']}")
    if export_dpo_enc and dpo_records:
        pw = getpass("Passphrase to encrypt DPO batch (.jsonl.enc): ")
        blob = ce.dump_jsonl_envelope(pid, [], dpo_records, pw)
        del pw
        _atomic_write_bytes(export_dpo_enc, blob)
        print(f"Saved {len(dpo_records)} encrypted DPO pairs to {export_dpo_enc}")


def show_holdout_preview(enc_path: Path) -> None:
    raw = ce.read_envelope_bounded(str(enc_path))
    pw = getpass("Passphrase: ")
    data = ce.load_jsonl_records_from_envelope(raw, pw)
    del pw
    pid = data["meta"]["personaId"]
    train_rows, holdout = split_safe(data["answers"], pid)
    holdout_prompts = {h["prompt"] for h in holdout}
    dpo_rows = db.build_dpo_rows(data["dpo"], holdout_prompts=holdout_prompts)
    print(f"Train SFT rows (incl. replay): {len(train_rows)}")
    print(f"Holdout eval items (excluded from SFT & DPO): {len(holdout)}")
    print(f"Clean DPO pairs: {len(dpo_rows)}")
    print(f"System prompt length: {len(db.SYSTEM_PROMPT)} chars")


def split_safe(answers: list[dict[str, Any]], pid: str) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    return db.split_and_build_sft(answers, persona_id=pid)


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit(
            "Usage:\n"
            "  python eval_clone.py sha256 <adapter.gguf>\n"
            "  python eval_clone.py preview <file.jsonl.enc>\n"
            "  python eval_clone.py ab <pairs.json> <persona_id> [out_dpo.jsonl.enc]"
        )
    cmd = sys.argv[1]
    if cmd == "sha256" and len(sys.argv) == 3:
        print(sha256_file(Path(sys.argv[2])))
    elif cmd == "preview" and len(sys.argv) == 3:
        show_holdout_preview(Path(sys.argv[2]))
    elif cmd == "ab" and len(sys.argv) in {4, 5}:
        out_path = Path(sys.argv[4]) if len(sys.argv) == 5 else None
        run_blind_ab(Path(sys.argv[2]), sys.argv[3], out_path)
    else:
        raise SystemExit("Invalid arguments.")
