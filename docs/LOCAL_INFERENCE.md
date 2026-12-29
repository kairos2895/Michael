# Running the Trained Clone Locally (Phone & Laptop)

Both your **iQOO Neo 10R (Snapdragon 8s Gen 3, 12 GB RAM)** and your **Windows laptop (24 GB RAM + 4 GB VRAM)** run the same **`Qwen3-4B Q4_K_M` (~2.4 GB)** base model plus your tiny **`adapter.gguf` (Q8_0, ~40–100 MB)**.

## Path A — Windows Laptop + Web PWA (Fastest Today, Zero Cloud)

1. Download **`Qwen3-4B-Q4_K_M.gguf`** once from Hugging Face (do not store it in Google Drive).
2. Download **`lora_default_q8.gguf`** from your Colab run and **encrypt it before storing in Google Drive** (small LoRAs can memorize phrasing).
3. Verify the adapter SHA-256 against what you pinned in Android (**Clone & Adapter**):
   ```powershell
   python training\eval_clone.py sha256 path\to\lora_default_q8.gguf
   ```
4. Launch `llama-server` bound **only** to loopback (`127.0.0.1`) with a local API key so other local processes can't hijack or sniff port `8080`:
   ```powershell
   llama-server -m Qwen3-4B-Q4_K_M.gguf --lora lora_default_q8.gguf --host 127.0.0.1 --port 8080 --api-key YOUR_LOCAL_KEY -ngl 99 -c 4096
   ```
   *(If 4 GB VRAM fills up with `-c 4096`, try `-c 2048` or `-ngl 28` so overflow stays in 24 GB RAM.)*
5. Serve the static Web PWA with HTTP security headers (`frame-ancestors 'none'`, `X-Frame-Options: DENY`):
   ```powershell
   python web\serve_secure.py
   ```
   Open `http://127.0.0.1:8000` → **Local Clone Chat** → `http://127.0.0.1:8080/v1/chat/completions` + paste `YOUR_LOCAL_KEY`.

### Optional: Private Phone-to-Laptop Access (Tailscale Serve)
- Wildcard `*.ts.net` is intentionally **blocked** by default because Tailscale Funnel exposes public attacker hosts on `*.ts.net`.
- If you want private phone access, enable **Tailscale Serve** (not Funnel!) on your tailnet and add **only your exact origin** (`https://your-laptop.your-tailnet.ts.net`) to:
  1. `web/index.html` (`connect-src`)
  2. `web/serve_secure.py` (`CSP`)
  3. `validateLocalEndpoint()` in `web/app.js`

## Path B — 100% Offline On-Device Android (Zero `INTERNET` Permission)

The Android app intentionally keeps `CloneInferenceEngine` as a narrow interface ([CloneInferenceEngine.kt](../app/src/main/java/com/kairos/michael/inference/CloneInferenceEngine.kt)) and omits `INTERNET` permission.

To plug in `llama.cpp` on Android:
1. Build `libllama.so` for `arm64-v8a` (Snapdragon 8s Gen 3) with CMake/NDK inside `app/src/main/cpp/`.
2. Implement `LlamaCppInferenceEngine : CloneInferenceEngine` loading:
   - `baseModelPath`: app-internal `noBackupFilesDir/models/Qwen3-4B-Q4_K_M.gguf`
   - `adapterPath`: app-internal `noBackupFilesDir/adapters/<personaId>.gguf` (verify SHA-256 against `PersonaProfile.adapterSha256` **before** loading!)
3. Swap `UnpluggedInferenceEngine()` in `MichaelController.kt` with `LlamaCppInferenceEngine()`.
4. Keep thinking mode disabled (`enable_thinking=False`) for snappy casual replies (~8–20 tok/s depending on CPU vs. Adreno GPU backend).
5. **Memory safety:** Call `unload()` inside `lockNow()` so model buffers and KV cache are freed whenever the vault locks.

## Multiple Copies (Future Personas)

- Add a persona in **Settings & Copies** (`personaId`, e.g. `work-me`).
- Android creates a separate hashed ciphertext file and derives a unique HKDF subkey bound to that `personaId` via GCM AAD.
- Export that persona's `.jsonl.enc` (cross-persona imports are rejected strictly!), train a second ~40–100 MB LoRA adapter on Colab, and swap adapters on the **same** base `Qwen3-4B` model.
