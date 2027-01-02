# Michael Automated Sync & Training Orchestrator

Zero-plaintext, 100% free automation linking **Android**, **Web PWA**, **Google Drive** (`drive.file` scope), and **Kaggle Free GPU (`T4 x2`, ~30 hrs/week)**.

## Drive Storage Footprint (`< 5 GB` budget)
| File in `Google Drive/Michael/` | Purpose | Size |
|---|---|---|
| `outbox_<tag>_android.jsonl.enc` | Latest Android encrypted snapshot (`MCL1`) | `< 5 MB` |
| `outbox_<tag>_web.jsonl.enc` | Latest Web PWA encrypted snapshot (`MCL1`) | `< 5 MB` |
| `merged_<tag>.jsonl.enc` | Active merged dataset (`MCL1`) | `< 5 MB` |
| `merged_<tag>_prev.jsonl.enc` | Single dataset backup copy (`MCL1`) | `< 5 MB` |
| `adapter_<tag>_<version>.gguf.enc` | Active + 1 previous encrypted `q8_0` LoRA (`MCA1`) | `~100–200 MB total` |
| `manifest_<tag>.json` | **ECDSA P-256** signed metadata (zero passphrase material!) | `< 1 KB` |

Total steady-state Drive usage: **~120–220 MB** (under 5% of your 5 GB cap).

## One-Time Setup (~10 minutes)

### 1. Google Cloud OAuth (`drive.file` scope, no 7-day expiry)
1. Open Google Cloud Console → create a project → enable **Google Drive API**.
2. Go to **OAuth consent screen**:
   - Choose **External**, fill app name + your email, add scope `https://www.googleapis.com/auth/drive.file`.
   - Click **Publish App** ("In Production", unverified) so personal refresh tokens do **not** expire after 7 days. (During sign-in, click *Advanced → Go to <app>* once.)
3. Go to **Credentials → Create Credentials → OAuth client ID → Desktop app**. Copy both the **Client ID** and **Client Secret** (Google's token endpoint still requires `client_secret` for Desktop apps even with PKCE).

### 2. Seal Credentials + Generate ECDSA P-256 Keypair (Windows DPAPI)
From `d:\Michael` with `.venv` active:
```powershell
python orchestrator\sync_and_train.py oauth-setup
```
- Uses loopback PKCE OAuth (`http://127.0.0.1:<port>/cb`).
- Generates an **ECDSA P-256** signing keypair (zero passphrase-derived key material on Drive or Android!).
- Seals credentials + keypair to your Windows account at `orchestrator\.state\creds.dpapi`.
- Prints:
  - Non-secret **ECDSA Public Verify Key** (`manifestPublicKeyB64`) → paste into Android.
  - Non-secret 16-hex **`personaTag`** → add to Kaggle Secrets.
  - Private **ECDSA Signing Key** (`MICHAEL_MANIFEST_SIGNING_KEY_B64`) → copy **only** to your private Kaggle notebook.

### 3. Configure Android Daily Auto-Sync
1. Open **Michael** → **Sync** tab → **Daily Drive Auto-Sync**.
2. Enter your **OAuth Client ID**, **OAuth Client Secret** (masked), **OAuth Refresh Token** (masked), **Manifest Public Key** (from step 2), and your dedicated **Export Passphrase**.
   - Need to view your sealed `refresh_token` / public key / Kaggle signing key once locally? Run `python orchestrator\sync_and_train.py show-setup-values` (interactive TTY only, asks for `YES`, never prints your passphrase).
   - Android does **not** save the passphrase or any passphrase-derived key on disk — only the OAuth token + P-256 **public** verify key in Android Keystore (`com.kairos.michael.sync_kek.v1`, `setUnlockedDeviceRequired(true)`).
   - If the phone is locked at the scheduled daily hour, Android keeps the daily schedule and retries automatically on first unlock with network.

### 4. Configure Private Kaggle T4 Trainer
1. Install Kaggle CLI in `.venv`: `pip install kaggle`.
2. Save your Kaggle API token to `C:\Users\<YourWindowsUser>\.kaggle\access_token` (no file extension; or legacy `kaggle.json` if downloaded — never commit either).
3. Edit `training/kaggle/kernel-metadata.json` and replace `REPLACE_WITH_KAGGLE_USERNAME` with your Kaggle username (keep `"is_private": true`).
4. Build the self-contained single-file script once (also rebuilt automatically by `train`):
   ```powershell
   python orchestrator\bundle_kaggle.py
   ```
5. Push once to create the private notebook, then add these **7 REQUIRED Kaggle Secrets** (Add-ons → Secrets, attach to the notebook):
   - `MICHAEL_SYNC_PASSPHRASE`
   - `MICHAEL_GDRIVE_CLIENT_ID`
   - `MICHAEL_GDRIVE_CLIENT_SECRET`
   - `MICHAEL_GDRIVE_REFRESH_TOKEN`
   - `MICHAEL_PERSONA_TAG`
   - `MICHAEL_MANIFEST_SIGNING_KEY_B64` (private ECDSA P-256 key from step 2)
   - `MICHAEL_LLAMA_CPP_COMMIT` (**mandatory** 40-char git commit SHA of `ggml-org/llama.cpp`)
   - *(Optional supply-chain pinning)* `MICHAEL_BASE_MODEL_REVISION` — 40-char HF commit SHA of `unsloth/Qwen3-4B`
   - *(Note on PyPI pinning)* For maximum supply-chain security, attach a verified `requirements.txt` with `--require-hashes` from a trusted environment.

### 5. Optional Daily Windows Task Scheduler Job (with catch-up & 1h cutoff)
Runs daily at your chosen local time (default `21:30`). If your laptop is off or offline, it catches up on wake/logon and checks every 30 minutes once internet is actually reachable — **skipping catch-up if less than 1 hour remains before the next day's run**:
```powershell
.\orchestrator\install_schedule.ps1 -Time "21:30" -MinLeadMinutes 60
# Remove later if needed:
.\orchestrator\install_schedule.ps1 -Uninstall
```

## Manual Triggers
- **CLI:**
  - `python orchestrator\sync_and_train.py status`
  - `python orchestrator\sync_and_train.py sync`
  - `python orchestrator\sync_and_train.py train` (or `--force` for `< 10` new answers)
- **Web PWA:** Run `python web\serve_secure.py` and open the **exact tokenized URL** printed in the terminal (`http://127.0.0.1:8000/#token=...`) — the token is stripped from the address bar immediately and required on every `/api/*` call.

## Security Model Recap
- Drive sees **only** `MCL1`/`MCA1` ciphertext, opaque 16-hex `personaTag`, versioned encrypted adapter blobs, and ECDSA P-256 signed manifests (zero passphrase brute-force oracle!).
- `train_kaggle.py` runs inside a fresh `tempfile.mkdtemp()` outside `/kaggle/working`, disables Arrow disk cache & trainer checkpoints, requires pinned `llama.cpp` commit SHA, encrypts adapters to `MCA1` before upload, and recursively zero-overwrites scratch files on exit.
- Downloaded adapters must pass: ECDSA P-256 signature → 24h clock-skew cap → anti-rollback timestamp → `encSha256` → every `MCA1` chunk GCM tag + exact frame size → `adapterSha256` before replacing `adapters\active.gguf` (keeping strictly one `adapters\backup.gguf`).
