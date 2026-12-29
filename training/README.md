# Michael Training Pipeline (Free Google Colab T4)

This folder turns your encrypted `.jsonl.enc` export from Android or the Web PWA into a compact **`Qwen3-4B` LoRA adapter (`lora_<id>_q8.gguf`, ~40–100 MB)** that runs identically on your **iQOO Neo 10R** and **Windows laptop**.

## 1. Google Drive Layout (< 500 MB typical, well under 5 GB)
```
Google Drive/Michael/
  datasets/
    michael_export_a1b2c3d4.jsonl.enc   (< 5 MB, opaque name, E2EE ciphertext)
  adapters/
    default_v1.gguf.7z                  (~40-100 MB, encrypt with AES-256 before uploading!)
```
*Why encrypt adapters in Drive?* Small LoRA fine-tunes can memorize verbatim phrasing from your answers, so treat `.gguf` adapter files as sensitive too. Download the stock `Qwen3-4B-Q4_K_M.gguf` base model once per device directly from Hugging Face.

## 2. Train on Free Colab T4
1. Open [michael_train_colab.ipynb](michael_train_colab.ipynb) in Google Colab (**Runtime → Change runtime type → T4 GPU**).
2. Run Cells 1–8. Upload `crypto_envelope.py`, `dataset_builder.py`, and your `.jsonl.enc` export when prompted.
3. Enter your passphrase in the hidden `getpass()` prompt. Disk caching (`datasets.disable_caching()`) and checkpoints (`save_strategy='no'`) are disabled.
4. Pin the printed **SHA-256** checksum in Android under **Clone & Adapter**.
5. After the download finishes, run Cell 8 and click **Runtime → Disconnect and delete runtime**.

*Backup trainer:* If Colab hits a free-tier cooldown, use a private **Kaggle Notebook** with the exact same scripts.

## 3. Run Locally on Your Windows Laptop (4 GB VRAM + 24 GB RAM)
Use `--api-key` so rogue local apps on the same machine cannot sniff port `8080`, and bind strictly to `127.0.0.1`:
```powershell
llama-server -m Qwen3-4B-Q4_K_M.gguf --lora default_v1.gguf --host 127.0.0.1 --port 8080 --api-key YOUR_LOCAL_KEY -ngl 99 -c 4096
```
Serve the Web PWA with HTTP security headers (`frame-ancestors 'none'`, `X-Frame-Options: DENY`):
```powershell
python web\serve_secure.py
```
Open `http://127.0.0.1:8000` → **Local Clone Chat** → `http://127.0.0.1:8080/v1/chat/completions` + paste your local API key.

## 4. Evaluate Improvements (Keep Holdout Clean!)
```powershell
python training\eval_clone.py preview path\to\michael_export.jsonl.enc
python training\eval_clone.py sha256 path\to\default_v1.gguf
python training\eval_clone.py ab path\to\non_holdout_pairs.json default path\to\dpo_round1.jsonl.enc
```
*Important:* Only feed **non-holdout** prompts into DPO exports so your holdout quiz remains an honest blind score across versions. `dataset_builder.build_dpo_rows()` also strips any accidental holdout matches automatically.
