"""Convert decrypted Michael JSONL records into SFT & DPO training datasets.

Key design guarantees:
- Recomputes deterministic FNV-1a holdout membership (`is_holdout_prompt`) — never blindly trusts
  imported JSON `isHoldout` flags.
- Holdout prompts are STRICTLY excluded from BOTH Stage A SFT AND Stage B DPO training.
- Sanitizes Qwen3 special chat tokens to prevent prompt-template injection.
- Supports tag slicing (`context_filter`) for specialized future personas (e.g. `work-me`).
"""

from __future__ import annotations

import random
import re
import unicodedata
from typing import Any

# Strip Qwen3 / ChatML / tool control markers iteratively so nested tokens cannot reconstruct.
CONTROL_TOKEN_RE = re.compile(
    r"(<\|[^|>\s]{1,40}\|>|<think>|</think>|<tool_call>|</tool_call>|<tool_response>|</tool_response>)",
    re.IGNORECASE,
)

NEUTRAL_REPLAY_EXAMPLES: list[tuple[str, str]] = [
    (
        "Explain the difference between urgent and important in one short paragraph.",
        "Urgent things demand attention right now, usually because of someone else's clock. "
        "Important things matter over months or years, even when nobody is pinging you about them. "
        "The trap is letting loud urgent tasks crowd out the quiet important ones.",
    ),
    (
        "Give me three practical tips for debugging a stubborn problem.",
        "1. Reproduce the failure in the smallest possible case. "
        "2. Check your most basic assumption first instead of jumping to exotic theories. "
        "3. Step away for ten minutes when you catch yourself re-reading the same line.",
    ),
    (
        "How do you compare two options when neither is obviously better?",
        "Check which one is easier to reverse. If you can undo a choice cheaply, decide fast and learn from reality. "
        "If it's hard to undo, slow down and write out the worst realistic outcome for each.",
    ),
    (
        "Summarize why taking short breaks improves focus.",
        "Sustained focus drifts quietly before you notice it. A brief reset clears working memory, "
        "lowers mental tension, and lets you spot blind spots you stared past five minutes earlier.",
    ),
    (
        "What's a polite way to decline a meeting with no clear agenda?",
        "Ask if there's a short note you can review asynchronously first, and offer to hop on "
        "only if a live decision is actually needed.",
    ),
    (
        "How should I organize notes so I actually find them later?",
        "Keep fewer folders, title notes by the question they answer rather than vague topics, "
        "and link related ideas directly instead of building a fragile hierarchy.",
    ),
]

SYSTEM_PROMPT = (
    "You are a conversational twin answering in the user's natural voice, "
    "reflecting their real habits, phrasing, and trade-offs. Be concise and authentic."
)


def sanitize_text(raw: Any) -> str:
    text = str(raw or "").strip()
    while True:
        cleaned = CONTROL_TOKEN_RE.sub("", text)
        if cleaned == text:
            return cleaned.strip()
        text = cleaned


def _normalize_prompt_key(raw: str) -> str:
    norm = unicodedata.normalize("NFKC", sanitize_text(raw)).lower()
    return re.sub(r"\s+", " ", norm).strip(" .?!,;:\"'")


def is_holdout_prompt(persona_id: str, prompt_id: str) -> bool:
    """Deterministic ~15% FNV-1a holdout matching Android and Web PWA exactly (BMP chars)."""
    key = f"{persona_id}|{prompt_id}"
    h = 2166136261
    for ch in key:
        h = ((h ^ ord(ch)) * 16777619) & 0xFFFFFFFF
    return (h % 20) < 3


def _format_answer_text(rec: dict[str, Any]) -> str:
    parts: list[str] = []
    opts = rec.get("selectedOptions")
    if isinstance(opts, list):
        cleaned_opts = [sanitize_text(o) for o in opts if sanitize_text(o)]
        if cleaned_opts:
            parts.append(", ".join(cleaned_opts))
    body = sanitize_text(rec.get("answerText"))
    if body:
        parts.append(body)
    fu_q = sanitize_text(rec.get("followUpQuestion"))
    fu_a = sanitize_text(rec.get("followUpAnswer"))
    if fu_q and fu_a:
        parts.append(f"({fu_q}) {fu_a}")
    return "\n\n".join(parts).strip()


def split_and_build_sft(
    answers: list[dict[str, Any]],
    persona_id: str | None = None,
    context_filter: set[str] | None = None,
    replay_ratio: float = 0.25,
    seed: int = 42,
    extra_holdout_prompts: set[str] | None = None,
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """Returns (train_messages_rows, all_holdout_records)."""
    holdout: list[dict[str, Any]] = []
    blocked_holdout_keys: set[str] = {
        _normalize_prompt_key(p) for p in (extra_holdout_prompts or set()) if p
    }
    candidates: list[tuple[dict[str, Any], str, str]] = []

    for rec in answers:
        question = sanitize_text(rec.get("question"))
        reply = _format_answer_text(rec)
        if not question or not reply:
            continue

        pid = persona_id or str(rec.get("personaId") or "default")
        prompt_id = str(rec.get("promptId") or "")
        # Collect ALL holdouts BEFORE context_filter so filtered/custom-ID runs never leak holdouts.
        flag_true = rec.get("isHoldout") is True
        hash_holdout = bool(prompt_id) and is_holdout_prompt(pid, prompt_id)
        if flag_true or hash_holdout:
            holdout.append({"prompt": question, "reference": reply, "axis": str(rec.get("axis") or "")})
            blocked_holdout_keys.add(_normalize_prompt_key(question))
            continue
        candidates.append((rec, question, reply))

    train_rows: list[dict[str, Any]] = []
    for rec, question, reply in candidates:
        if _normalize_prompt_key(question) in blocked_holdout_keys:
            continue
        ctx = str(rec.get("contextTag") or "general")
        if context_filter and ctx not in context_filter:
            continue

        row = {
            "messages": [
                {"role": "system", "content": SYSTEM_PROMPT},
                {"role": "user", "content": question},
                {"role": "assistant", "content": reply},
            ]
        }
        train_rows.append(row)

        if type(rec.get("confidence")) is int and rec["confidence"] >= 5:
            train_rows.append(row)

    if train_rows and replay_ratio > 0:
        rng = random.Random(seed)
        replay_target = max(1, min(len(NEUTRAL_REPLAY_EXAMPLES), int(len(train_rows) * replay_ratio)))
        for q, a in rng.sample(NEUTRAL_REPLAY_EXAMPLES, k=replay_target):
            train_rows.append(
                {
                    "messages": [
                        {"role": "system", "content": SYSTEM_PROMPT},
                        {"role": "user", "content": q},
                        {"role": "assistant", "content": a},
                    ]
                }
            )
        rng.shuffle(train_rows)

    return train_rows, holdout


def build_dpo_rows(
    dpo_pairs: list[dict[str, Any]],
    holdout_prompts: set[str] | None = None,
    persona_id: str | None = None,
) -> list[dict[str, Any]]:
    """Converts non-holdout Spot-the-Impostor pairs into chat-templated TRL DPO messages."""
    blocked = {_normalize_prompt_key(p) for p in (holdout_prompts or set()) if p}
    rows: list[dict[str, Any]] = []
    for pair in dpo_pairs:
        prompt = sanitize_text(pair.get("prompt"))
        chosen = sanitize_text(pair.get("chosen"))
        rejected = sanitize_text(pair.get("rejected"))
        if not prompt or not chosen or not rejected or chosen == rejected:
            continue
        prompt_id = str(pair.get("promptId") or "")
        pid = persona_id or str(pair.get("personaId") or "default")
        if prompt_id and is_holdout_prompt(pid, prompt_id):
            continue
        if _normalize_prompt_key(prompt) in blocked:
            continue
        rows.append(
            {
                "prompt_messages": [
                    {"role": "system", "content": SYSTEM_PROMPT},
                    {"role": "user", "content": prompt},
                ],
                "chosen": chosen,
                "rejected": rejected,
            }
        )
    return rows
