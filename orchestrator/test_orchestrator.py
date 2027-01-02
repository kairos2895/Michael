"""Unit tests for orchestrator merge/isolation, 1-backup rotation, ECDSA manifest anti-rollback
& clock-skew bounds, Kaggle self-contained bundling, and launch-token/CSRF Web PWA API.
"""

from __future__ import annotations

import ast
from datetime import datetime, timedelta, timezone
import http.client
import http.server
import json
import sys
import tempfile
import threading
import unittest
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT_DIR))
sys.path.insert(0, str(ROOT_DIR / "training"))
sys.path.insert(0, str(ROOT_DIR / "web"))

import crypto_envelope as ce  # noqa: E402
from orchestrator import bundle_kaggle, drive_client, sync_and_train as orch  # noqa: E402
import serve_secure  # noqa: E402


class TestOrchestratorAndWebApi(unittest.TestCase):
    def test_merge_dedup_followup_and_holdout_fail_closed(self) -> None:
        android = {
            "meta": {"type": "meta", "schemaVersion": 1, "personaId": "default"},
            "answers": [
                {
                    "type": "answer",
                    "id": "ans_1",
                    "personaId": "default",
                    "promptId": "custom_1",
                    "axis": "voice",
                    "contextTag": "general",
                    "format": "text",
                    "question": "How do you greet friends?",
                    "answerText": "hey!",
                    "selectedOptions": [],
                    "isHoldout": False,
                },
                {
                    "type": "answer",
                    "id": "ans_h",
                    "personaId": "default",
                    "promptId": "custom_h",
                    "axis": "voice",
                    "contextTag": "general",
                    "format": "text",
                    "question": "Secret holdout?",
                    "answerText": "hold me",
                    "selectedOptions": [],
                    "isHoldout": True,
                },
            ],
            "dpo": [
                {
                    "type": "dpo",
                    "id": "dpo_1",
                    "personaId": "default",
                    "prompt": "Pick one",
                    "chosen": "real",
                    "rejected": "fake",
                    "source": "mobile_manual",
                }
            ],
        }
        web = {
            "meta": {"type": "meta", "schemaVersion": 1, "personaId": "default"},
            "answers": [
                {
                    "type": "answer",
                    "id": "ans_1",
                    "personaId": "default",
                    "promptId": "custom_1",
                    "axis": "voice",
                    "contextTag": "general",
                    "format": "text",
                    "question": "How do you greet friends?",
                    "answerText": "hey!",
                    "selectedOptions": [],
                    "followUpQuestion": "Why so short?",
                    "followUpAnswer": "Feels natural.",
                    "isHoldout": False,
                },
                {
                    "type": "answer",
                    "id": "ans_h",
                    "personaId": "default",
                    "promptId": "custom_h",
                    "axis": "voice",
                    "contextTag": "general",
                    "format": "text",
                    "question": "Secret holdout?",
                    "answerText": "hold me",
                    "selectedOptions": [],
                    "isHoldout": False,
                },
            ],
            "dpo": [],
        }
        answers, dpo, sha1, non_h, holdouts = orch.merge_vault_records("default", [android, web])
        self.assertEqual(len(answers), 2)
        self.assertEqual(len(dpo), 1)
        by_id = {a["id"]: a for a in answers}
        self.assertEqual(by_id["ans_1"]["followUpAnswer"], "Feels natural.")
        self.assertTrue(by_id["ans_h"]["isHoldout"])
        self.assertEqual(non_h, 1)
        self.assertEqual(holdouts, 1)

        _, _, sha2, _, _ = orch.merge_vault_records("default", [web, android])
        self.assertEqual(sha1, sha2)

    def test_merge_rejects_cross_persona_mix(self) -> None:
        other = {"meta": {"type": "meta", "schemaVersion": 1, "personaId": "work-me"}, "answers": [], "dpo": []}
        with self.assertRaises(ValueError):
            orch.merge_vault_records("default", [other])

    def test_rotate_local_adapter_keeps_single_backup(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            d = Path(td)
            active = d / "active.gguf"
            backup = d / "backup.gguf"
            t1, t2, t3 = d / "t1.tmp", d / "t2.tmp", d / "t3.tmp"
            t1.write_bytes(b"v1")
            t2.write_bytes(b"v2")
            t3.write_bytes(b"v3")

            orch.rotate_local_adapter(t1, active, backup)
            self.assertEqual(active.read_bytes(), b"v1")
            self.assertFalse(backup.exists())

            orch.rotate_local_adapter(t2, active, backup)
            self.assertEqual(active.read_bytes(), b"v2")
            self.assertEqual(backup.read_bytes(), b"v1")

            orch.rotate_local_adapter(t3, active, backup)
            self.assertEqual(active.read_bytes(), b"v3")
            self.assertEqual(backup.read_bytes(), b"v2")
            self.assertEqual(sorted(p.name for p in d.iterdir()), ["active.gguf", "backup.gguf"])

    def test_manifest_ecdsa_anti_rollback_and_clock_skew_cap(self) -> None:
        tag = ce.persona_tag("default")
        priv_b64, pub_b64 = ce.generate_manifest_keypair()
        ver = "v20261228_180000"
        enc_file = f"adapter_{tag}_{ver}.gguf.enc"
        now_ms = 1_800_000_000_000
        m = ce.sign_manifest_ecdsa(priv_b64, {
            "schemaVersion": 2,
            "personaTag": tag,
            "version": ver,
            "createdAtMs": now_ms,
            "adapterSha256": "a" * 64,
            "encSha256": "b" * 64,
            "sizeBytes": 1234,
            "baseModel": "Qwen3-4B",
            "datasetDigest": "c" * 64,
            "encFileName": enc_file,
        })
        self.assertIsNotNone(orch.validate_manifest_for_update(pub_b64, tag, m, now_ms - 1000, now_ms=now_ms))
        self.assertIsNone(orch.validate_manifest_for_update(pub_b64, tag, m, now_ms, now_ms=now_ms))  # replay
        self.assertIsNone(orch.validate_manifest_for_update(pub_b64, tag, m, now_ms + 1, now_ms=now_ms))  # rollback
        # Far-future clock-skew attack blocked!
        far_future = ce.sign_manifest_ecdsa(priv_b64, dict(m, createdAtMs=now_ms + 48 * 3600 * 1000))
        self.assertIsNone(orch.validate_manifest_for_update(pub_b64, tag, far_future, 0, now_ms=now_ms))
        # Wrong persona & baseModel blocked
        self.assertIsNone(orch.validate_manifest_for_update(pub_b64, ce.persona_tag("other"), m, 0, now_ms=now_ms))
        self.assertIsNone(orch.validate_manifest_for_update(pub_b64, tag, dict(m, baseModel="evil"), 0, now_ms=now_ms))

    def test_drive_url_allowlist_blocks_ssrf(self) -> None:
        self.assertEqual(drive_client.validate_url("https://www.googleapis.com/drive/v3/files"), "www.googleapis.com")
        self.assertEqual(
            drive_client.validate_url("https://doc-01.googleusercontent.com/download", allow_dl=True),
            "doc-01.googleusercontent.com",
        )
        with self.assertRaises(drive_client.DriveError):
            drive_client.validate_url("https://doc-01.googleusercontent.com/download", allow_dl=False)
        with self.assertRaises(drive_client.DriveError):
            drive_client.validate_url("http://www.googleapis.com/drive/v3/files")
        with self.assertRaises(drive_client.DriveError):
            drive_client.validate_url("https://evil.com/steal")
        with self.assertRaises(drive_client.DriveError):
            drive_client.validate_url("https://user:pass@www.googleapis.com/drive/v3/files")

    def test_kernel_slug_regex_blocks_option_injection(self) -> None:
        self.assertTrue(orch.KERNEL_SLUG_RE.fullmatch("alice/michael-private-trainer"))
        self.assertIsNone(orch.KERNEL_SLUG_RE.fullmatch("-p/evil"))
        self.assertIsNone(orch.KERNEL_SLUG_RE.fullmatch("alice/--flag"))

    def test_bundle_kaggle_writes_clean_temp_script(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            out_path = bundle_kaggle.build_bundle(Path(td) / "train_kaggle_bundled.py")
            src = out_path.read_text(encoding="utf-8")
            tree = ast.parse(src)
            self.assertGreater(len(tree.body), 10)
            self.assertIn("def load_jsonl_records_from_envelope", src)
            self.assertIn("def split_and_build_sft", src)
            self.assertIn("def sign_manifest_ecdsa", src)
            self.assertIn("AESGCM = None", src)
            self.assertNotIn("exec(", src)

    def test_web_api_enforces_launch_token_csrf_head_and_mcl1_only(self) -> None:
        api_ctx = serve_secure.ApiContext(launch_token="test_launch_token_1234567890")
        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), serve_secure.make_handler(0, api_ctx))
        port = srv.server_address[1]
        srv.RequestHandlerClass = serve_secure.make_handler(port, api_ctx)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            def req(method: str, path: str, body: bytes | None = None, headers: dict[str, str] | None = None):
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                conn.request(method, path, body=body, headers=headers or {})
                resp = conn.getresponse()
                data = resp.read()
                code = resp.status
                cc = resp.getheader("Cache-Control")
                conn.close()
                return code, data, cc

            # Host spoofing rejected
            code, _, _ = req("GET", "/", headers={"Host": "evil.com"})
            self.assertEqual(code, 403)

            # HEAD bypass blocked (returns 405)
            code, _, _ = req("HEAD", "/serve_secure.py", headers={"Host": f"127.0.0.1:{port}"})
            self.assertEqual(code, 405)

            # /api/csrf blocked WITHOUT out-of-band launch token even with spoofed browser headers
            code, _, _ = req("GET", "/api/csrf", headers={"Host": f"127.0.0.1:{port}", "Sec-Fetch-Site": "same-origin"})
            self.assertEqual(code, 403)

            # Valid launch token + same-origin returns CSRF token with no-store
            code, data, cc = req(
                "GET", "/api/csrf",
                headers={
                    "Host": f"127.0.0.1:{port}",
                    "Sec-Fetch-Site": "same-origin",
                    "X-Michael-Launch": api_ctx.launch_token,
                },
            )
            self.assertEqual(code, 200)
            self.assertEqual(cc, "no-store")
            csrf = json.loads(data.decode("utf-8"))["token"]

            # Missing CSRF token on POST blocked
            code, _, _ = req(
                "POST", "/api/sync", body=b"{}",
                headers={
                    "Host": f"127.0.0.1:{port}",
                    "Origin": f"http://127.0.0.1:{port}",
                    "Sec-Fetch-Site": "same-origin",
                    "X-Michael-Launch": api_ctx.launch_token,
                },
            )
            self.assertEqual(code, 403)

            # Plaintext rejected by /api/upload-web-outbox (MCL1 header required)
            code, _, _ = req(
                "POST", "/api/upload-web-outbox", body=b'{"plain":"secret"}' * 10,
                headers={
                    "Host": f"127.0.0.1:{port}",
                    "Origin": f"http://127.0.0.1:{port}",
                    "Sec-Fetch-Site": "same-origin",
                    "X-Michael-Launch": api_ctx.launch_token,
                    "X-Michael-Token": csrf,
                    "X-Persona-Tag": ce.persona_tag("default"),
                    "Content-Type": "application/octet-stream",
                },
            )
            self.assertEqual(code, 400)

            # Unicode superscript Content-Length rejected cleanly (no 500 crash)
            code, _, _ = req(
                "POST", "/api/sync", body=b"",
                headers={
                    "Host": f"127.0.0.1:{port}",
                    "Origin": f"http://127.0.0.1:{port}",
                    "Sec-Fetch-Site": "same-origin",
                    "X-Michael-Launch": api_ctx.launch_token,
                    "X-Michael-Token": csrf,
                    "Content-Length": "\u00b2",
                },
            )
            self.assertEqual(code, 411)

            # Disallowed HTTP method rejected
            code, _, _ = req("DELETE", "/api/status", headers={"Host": f"127.0.0.1:{port}"})
            self.assertEqual(code, 405)
        finally:
            srv.shutdown()
            srv.server_close()


    def test_android_sync_config_envelope_excludes_private_key_and_passphrase(self) -> None:
        priv_b64, pub_b64 = ce.generate_manifest_keypair()
        creds = {
            "persona_id": "default",
            "client_id": "123.apps.googleusercontent.com",
            "client_secret": "GOCSPX-test-secret",
            "refresh_token": "1//0g-test-refresh-token",
            "passphrase": "my-super-secret-passphrase",
            "manifest_public_key_b64": pub_b64,
            "manifest_private_key_b64": priv_b64,
        }
        blob = orch.build_android_sync_config_envelope(creds, iterations=100_000)
        decoded = json.loads(ce.decrypt_bytes(blob, creds["passphrase"]).decode("utf-8"))
        self.assertEqual(decoded["type"], "sync_config")
        self.assertEqual(decoded["schemaVersion"], 1)
        self.assertEqual(decoded["personaTag"], ce.persona_tag("default"))
        self.assertEqual(decoded["manifestPublicKeyB64"], pub_b64)
        self.assertNotIn("manifestPrivateKeyB64", decoded)
        self.assertNotIn("manifest_private_key_b64", decoded)
        self.assertNotIn("passphrase", decoded)
        self.assertNotIn(priv_b64, json.dumps(decoded))
        self.assertNotIn(creds["passphrase"], json.dumps(decoded))

    def test_evaluate_schedule_window_catchup_and_1h_cutoff(self) -> None:
        tz = timezone(timedelta(hours=5, minutes=30))
        jan2_2130 = datetime(2027, 1, 2, 21, 30, tzinfo=tz)
        jan2_2130_ms = int(jan2_2130.timestamp() * 1000)

        # Exact target time: due for Jan 2 slot
        due, slot_ms, _ = orch.evaluate_schedule_window(jan2_2130, "21:30", 0, 60)
        self.assertTrue(due)
        self.assertEqual(slot_ms, jan2_2130_ms)

        # Already completed for Jan 2 slot: skip next morning
        jan3_0900 = datetime(2027, 1, 3, 9, 0, tzinfo=tz)
        due, _, _ = orch.evaluate_schedule_window(jan3_0900, "21:30", jan2_2130_ms, 60)
        self.assertFalse(due)

        # Missed Jan 2 night, laptop comes online at 20:29 on Jan 3 (61m left): catch up
        jan3_2029 = datetime(2027, 1, 3, 20, 29, tzinfo=tz)
        due, slot_ms, _ = orch.evaluate_schedule_window(jan3_2029, "21:30", 0, 60)
        self.assertTrue(due)
        self.assertEqual(slot_ms, jan2_2130_ms)

        # Missed Jan 2 night, laptop comes online at 20:30 or 20:45 on Jan 3 (<= 60m left): skip
        for m in (30, 45):
            now_near = datetime(2027, 1, 3, 20, m, tzinfo=tz)
            due, _, msg = orch.evaluate_schedule_window(now_near, "21:30", 0, 60)
            self.assertFalse(due)
            self.assertIn("60m", msg)

        # Next day 21:30 starts fresh slot (even though Jan 2 was completed)
        jan3_2130 = datetime(2027, 1, 3, 21, 30, tzinfo=tz)
        due, new_slot_ms, _ = orch.evaluate_schedule_window(jan3_2130, "21:30", jan2_2130_ms, 60)
        self.assertTrue(due)
        self.assertGreater(new_slot_ms, jan2_2130_ms)

        # Error retry backoff prevents hammering until cooldown elapses
        err_ms = int(datetime(2027, 1, 3, 9, 0, tzinfo=tz).timestamp() * 1000)
        due, _, _ = orch.evaluate_schedule_window(
            datetime(2027, 1, 3, 9, 10, tzinfo=tz), "21:30", 0, 60, last_error_at_ms=err_ms, error_retry_count=1
        )
        self.assertFalse(due)
        due, _, _ = orch.evaluate_schedule_window(
            datetime(2027, 1, 3, 9, 16, tzinfo=tz), "21:30", 0, 60, last_error_at_ms=err_ms, error_retry_count=1
        )
        self.assertTrue(due)

        # Reject invalid schedule parameters
        with self.assertRaises(ValueError):
            orch.evaluate_schedule_window(jan2_2130, "25:00", 0, 60)
        with self.assertRaises(ValueError):
            orch.evaluate_schedule_window(jan2_2130, "21:30", 0, 0)


if __name__ == "__main__":
    unittest.main()
