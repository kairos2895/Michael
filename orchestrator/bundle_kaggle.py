"""Bundles training/crypto_envelope.py + training/dataset_builder.py + train_kaggle.py
into a single readable, auditable script (train_kaggle_bundled.py) for `kaggle kernels push`.

Uses plain Python source inclusion (zero exec/eval/base64), validates syntax with ast.parse,
and writes atomically.
"""

from __future__ import annotations

import ast
import os
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TRAINING_DIR = ROOT / "training"
KAGGLE_DIR = TRAINING_DIR / "kaggle"
CRYPTO_SRC = TRAINING_DIR / "crypto_envelope.py"
DATASET_SRC = TRAINING_DIR / "dataset_builder.py"
TEMPLATE_SRC = KAGGLE_DIR / "train_kaggle.py"
OUTPUT_SRC = KAGGLE_DIR / "train_kaggle_bundled.py"

START_MARKER = "# === MICHAEL_BUNDLED_MODULES_START ==="
END_MARKER = "# === MICHAEL_BUNDLED_MODULES_END ==="


def _strip_module_boilerplate(source: str, module_label: str) -> str:
    """Strips future imports, trailing `__main__` block, and defers cryptography imports until _install_deps()."""
    lines = source.splitlines()
    out: list[str] = [f"# --- Begin bundled {module_label} ---"]
    for idx, line in enumerate(lines):
        if line.startswith("from __future__ import "):
            continue
        if line.startswith('if __name__ == "__main__":') or line.startswith("if __name__ == '__main__':"):
            # Only trailing guard is expected in helper modules.
            break
        out.append(line)
    out.append(f"# --- End bundled {module_label} ---")
    text = "\n".join(out)
    old_guard = (
        'except ImportError as exc:  # pragma: no cover - surfaced clearly at CLI runtime\n'
        '    raise SystemExit(\n'
        '        "Missing dependency \'cryptography\'. Install with: pip install cryptography"\n'
        '    ) from exc'
    )
    new_guard = (
        'except ImportError:  # pragma: no cover - deferred until _install_deps() runs on Kaggle\n'
        '    hashes = serialization = ec = AESGCM = None  # type: ignore[assignment,misc]'
    )
    if module_label.endswith("crypto_envelope.py"):
        if old_guard not in text:
            raise RuntimeError("Expected cryptography ImportError guard not found in crypto_envelope.py.")
        text = text.replace(old_guard, new_guard, 1)
    return text


def build_bundle(output_path: Path | None = None) -> Path:
    dest = output_path or OUTPUT_SRC
    crypto_text = _strip_module_boilerplate(CRYPTO_SRC.read_text(encoding="utf-8"), "training/crypto_envelope.py")
    dataset_text = _strip_module_boilerplate(DATASET_SRC.read_text(encoding="utf-8"), "training/dataset_builder.py")
    template_text = TEMPLATE_SRC.read_text(encoding="utf-8")

    s_idx = template_text.find(START_MARKER)
    e_idx = template_text.find(END_MARKER)
    if s_idx == -1 or e_idx == -1 or e_idx <= s_idx:
        raise RuntimeError("Bundle markers not found in training/kaggle/train_kaggle.py.")

    prefix = template_text[:s_idx]
    suffix = template_text[e_idx + len(END_MARKER):]
    bundled = (
        f"{prefix}{START_MARKER}\n"
        f"{crypto_text}\n\n"
        f"{dataset_text}\n"
        f"{END_MARKER}{suffix}"
    )

    ast.parse(bundled, filename=str(dest))
    dest.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix="bundle_", suffix=".tmp", dir=str(dest.parent))
    tmp = Path(tmp_name)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(bundled)
            f.flush()
            os.fsync(f.fileno())
        os.replace(str(tmp), str(dest))
    except Exception:
        tmp.unlink(missing_ok=True)
        raise
    return dest


if __name__ == "__main__":
    out = build_bundle()
    print(f"Built self-contained Kaggle trainer: {out.name} ({out.stat().st_size} bytes)")
