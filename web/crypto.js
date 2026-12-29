/* Cross-platform MCL1 envelope (Web Crypto API).
 * Byte-for-byte compatible with Android CryptoEnvelope.kt and Python crypto_envelope.py.
 */
(function () {
  "use strict";

  const MAGIC = new Uint8Array([0x4d, 0x43, 0x4c, 0x31]); // "MCL1"
  const VERSION = 1;
  const HEADER_SIZE = 57; // 4 + 1 + 4 + 32 + 12 + 4
  const SALT_SIZE = 32;
  const IV_SIZE = 12;
  const TAG_SIZE = 16;

  const DEFAULT_ITERATIONS = 600000;
  const MIN_ITERATIONS = 100000;
  const MAX_ITERATIONS = 2000000;
  const MIN_PASSPHRASE_CODEPOINTS = 10;
  const MAX_PASSPHRASE_CODEPOINTS = 256;
  const MAX_PAYLOAD_BYTES = 16 * 1024 * 1024;
  const MAX_ENVELOPE_BYTES = 20 * 1024 * 1024;
  const MAX_JSON_DEPTH = 16;

  const PERSONA_ID_RE = /^[a-z0-9][a-z0-9_-]{0,31}$/;
  const ID_RE = /^[a-zA-Z0-9_-]{1,64}$/;
  const TAG_RE = /^[a-z0-9_-]{1,32}$/;
  const VALID_AXES = new Set(["voice", "dilemma", "priorities", "social", "heuristics", "taste", "reflection"]);
  const VALID_FORMATS = new Set(["text", "choice", "ranking"]);

  const encoder = new TextEncoder();
  const decoder = new TextDecoder("utf-8", { fatal: true });

  function zeroize(u8) {
    if (u8 && u8.fill) u8.fill(0);
  }

  // Count Unicode code points (not UTF-16 code units) to match Kotlin & Python.
  function validatePassphrase(passphrase) {
    if (typeof passphrase !== "string") {
      throw new Error("Passphrase must be text.");
    }
    const len = Array.from(passphrase).length;
    if (len < MIN_PASSPHRASE_CODEPOINTS) {
      throw new Error(`Passphrase must be at least ${MIN_PASSPHRASE_CODEPOINTS} characters.`);
    }
    if (len > MAX_PASSPHRASE_CODEPOINTS) {
      throw new Error(`Passphrase must be at most ${MAX_PASSPHRASE_CODEPOINTS} characters.`);
    }
  }

  function requireSafeJsonDepth(text, maxDepth = MAX_JSON_DEPTH) {
    let depth = 0;
    let inString = false;
    let escaped = false;
    for (let i = 0; i < text.length; i++) {
      const ch = text[i];
      if (inString) {
        if (escaped) escaped = false;
        else if (ch === "\\") escaped = true;
        else if (ch === '"') inString = false;
      } else if (ch === '"') {
        inString = true;
      } else if (ch === "{" || ch === "[") {
        depth++;
        if (depth > maxDepth) throw new Error("JSON nesting exceeds safe limit.");
      } else if (ch === "}" || ch === "]") {
        depth--;
        if (depth < 0) throw new Error("Malformed JSON structure.");
      }
    }
    if (inString || depth !== 0) throw new Error("Malformed JSON structure.");
  }

  async function deriveAesKey(passphrase, salt, iterations, usages) {
    const pwBytes = encoder.encode(passphrase);
    try {
      const baseKey = await crypto.subtle.importKey("raw", pwBytes, "PBKDF2", false, ["deriveKey"]);
      return await crypto.subtle.deriveKey(
        { name: "PBKDF2", salt, iterations, hash: "SHA-256" },
        baseKey,
        { name: "AES-GCM", length: 256 },
        false,
        usages
      );
    } finally {
      zeroize(pwBytes);
    }
  }

  // Session key stays as a non-extractable CryptoKey in RAM (passphrase string discarded on unlock).
  async function deriveSessionKey(passphrase, salt, iterations = DEFAULT_ITERATIONS) {
    validatePassphrase(passphrase);
    if (!Number.isInteger(iterations) || iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
      throw new Error("Invalid session KDF iteration count.");
    }
    if (salt !== null && salt !== undefined && (!(salt instanceof Uint8Array) || salt.length !== SALT_SIZE)) {
      throw new Error("Invalid session salt.");
    }
    const actualSalt = salt || crypto.getRandomValues(new Uint8Array(SALT_SIZE));
    const key = await deriveAesKey(passphrase, actualSalt, iterations, ["encrypt", "decrypt"]);
    return { key, salt: actualSalt, iterations };
  }

  async function encryptJsonWithSessionKey(obj, sessionKey) {
    const plain = encoder.encode(JSON.stringify(obj));
    if (plain.length > MAX_PAYLOAD_BYTES) {
      zeroize(plain);
      throw new Error("Vault exceeds maximum allowed size.");
    }
    const iv = crypto.getRandomValues(new Uint8Array(IV_SIZE));
    try {
      const ct = new Uint8Array(
        await crypto.subtle.encrypt({ name: "AES-GCM", iv, tagLength: 128 }, sessionKey, plain)
      );
      return { iv, ct };
    } finally {
      zeroize(plain);
    }
  }

  async function decryptJsonWithSessionKey(iv, ct, sessionKey) {
    const plain = new Uint8Array(
      await crypto.subtle.decrypt({ name: "AES-GCM", iv, tagLength: 128 }, sessionKey, ct)
    );
    try {
      const text = decoder.decode(plain);
      requireSafeJsonDepth(text);
      return JSON.parse(text);
    } finally {
      zeroize(plain);
    }
  }

  function buildHeader(iterations, salt, iv, payloadLen) {
    const header = new Uint8Array(HEADER_SIZE);
    const view = new DataView(header.buffer);
    header.set(MAGIC, 0);
    view.setUint8(4, VERSION);
    view.setUint32(5, iterations, false);
    header.set(salt, 9);
    header.set(iv, 41);
    view.setUint32(53, payloadLen, false);
    return header;
  }

  async function encryptBytes(plaintextBytes, passphrase, iterations = DEFAULT_ITERATIONS) {
    validatePassphrase(passphrase);
    if (plaintextBytes.length > MAX_PAYLOAD_BYTES) {
      throw new Error("Payload exceeds maximum allowed size.");
    }
    if (!Number.isInteger(iterations) || iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
      throw new Error("Invalid PBKDF2 iteration count.");
    }
    const salt = crypto.getRandomValues(new Uint8Array(SALT_SIZE));
    const iv = crypto.getRandomValues(new Uint8Array(IV_SIZE));
    const header = buildHeader(iterations, salt, iv, plaintextBytes.length);
    const key = await deriveAesKey(passphrase, salt, iterations, ["encrypt"]);
    const ctBuf = await crypto.subtle.encrypt(
      { name: "AES-GCM", iv, additionalData: header, tagLength: 128 },
      key,
      plaintextBytes
    );
    const ct = new Uint8Array(ctBuf);
    const out = new Uint8Array(HEADER_SIZE + ct.length);
    out.set(header, 0);
    out.set(ct, HEADER_SIZE);
    return out;
  }

  async function decryptBytes(envelopeBytes, passphrase) {
    validatePassphrase(passphrase);
    if (envelopeBytes.length < HEADER_SIZE + TAG_SIZE || envelopeBytes.length > MAX_ENVELOPE_BYTES) {
      throw new Error("Encrypted file size is invalid.");
    }
    const header = envelopeBytes.slice(0, HEADER_SIZE);
    for (let i = 0; i < 4; i++) {
      if (header[i] !== MAGIC[i]) throw new Error("Not a valid MCL1 encrypted file.");
    }
    const view = new DataView(header.buffer, header.byteOffset, header.byteLength);
    if (view.getUint8(4) !== VERSION) throw new Error("Unsupported MCL1 format version.");
    const iterations = view.getUint32(5, false);
    if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
      throw new Error("Unsupported KDF iteration count.");
    }
    const salt = header.slice(9, 41);
    const iv = header.slice(41, 53);
    const payloadLen = view.getUint32(53, false);
    if (payloadLen > MAX_PAYLOAD_BYTES) throw new Error("Declared payload size exceeds limit.");
    if (envelopeBytes.length !== HEADER_SIZE + payloadLen + TAG_SIZE) {
      throw new Error("Encrypted file length does not match authenticated header.");
    }
    const key = await deriveAesKey(passphrase, salt, iterations, ["decrypt"]);
    const plainBuf = await crypto.subtle.decrypt(
      { name: "AES-GCM", iv, additionalData: header, tagLength: 128 },
      key,
      envelopeBytes.slice(HEADER_SIZE)
    );
    const plain = new Uint8Array(plainBuf);
    if (plain.length !== payloadLen) {
      zeroize(plain);
      throw new Error("Decrypted payload length mismatch.");
    }
    return plain;
  }

  function sanitizeAnswer(obj, expectedPersonaId, holdoutFn) {
    if (!obj || typeof obj !== "object" || Array.isArray(obj)) throw new Error("Invalid answer record.");
    if (obj.personaId !== expectedPersonaId) throw new Error("Record personaId mismatch.");
    if (typeof obj.id !== "string" || !ID_RE.test(obj.id)) throw new Error("Invalid answer ID.");
    if (typeof obj.promptId !== "string" || !ID_RE.test(obj.promptId)) throw new Error("Invalid prompt ID.");
    const axis = typeof obj.axis === "string" && VALID_AXES.has(obj.axis) ? obj.axis : "reflection";
    const contextTag = typeof obj.contextTag === "string" && TAG_RE.test(obj.contextTag) ? obj.contextTag : "general";
    const format = typeof obj.format === "string" && VALID_FORMATS.has(obj.format) ? obj.format : "text";
    if (typeof obj.question !== "string" || obj.question.length < 1 || obj.question.length > 600) {
      throw new Error("Invalid question length.");
    }
    const answerText = typeof obj.answerText === "string" ? obj.answerText : "";
    if (answerText.length > 4000) throw new Error("Answer too long.");
    const opts = Array.isArray(obj.selectedOptions) ? obj.selectedOptions : [];
    if (opts.length > 16 || opts.some((o) => typeof o !== "string" || o.length > 200)) {
      throw new Error("Invalid selectedOptions.");
    }
    if (!answerText.trim() && opts.length === 0) throw new Error("Empty answer record.");
    const out = {
      type: "answer",
      id: obj.id,
      personaId: expectedPersonaId,
      promptId: obj.promptId,
      axis,
      contextTag,
      format,
      question: obj.question,
      answerText,
      selectedOptions: opts.slice(),
      confidence: Number.isInteger(obj.confidence) ? Math.min(5, Math.max(1, obj.confidence)) : 3,
      isHoldout: holdoutFn ? holdoutFn(expectedPersonaId, obj.promptId) : false,
      createdAtMs: typeof obj.createdAtMs === "number" ? obj.createdAtMs : 0,
    };
    if (typeof obj.followUpQuestion === "string" && obj.followUpQuestion.length <= 600) {
      out.followUpQuestion = obj.followUpQuestion;
    }
    if (typeof obj.followUpAnswer === "string" && obj.followUpAnswer.length <= 4000) {
      out.followUpAnswer = obj.followUpAnswer;
    }
    return out;
  }

  function sanitizeDpo(obj, expectedPersonaId) {
    if (!obj || typeof obj !== "object" || Array.isArray(obj)) throw new Error("Invalid DPO record.");
    if (obj.personaId !== expectedPersonaId) throw new Error("DPO personaId mismatch.");
    if (typeof obj.id !== "string" || !ID_RE.test(obj.id)) throw new Error("Invalid DPO ID.");
    if (typeof obj.prompt !== "string" || obj.prompt.length < 1 || obj.prompt.length > 600) {
      throw new Error("Invalid DPO prompt.");
    }
    if (typeof obj.chosen !== "string" || obj.chosen.length < 1 || obj.chosen.length > 4000) {
      throw new Error("Invalid DPO chosen.");
    }
    if (typeof obj.rejected !== "string" || obj.rejected.length < 1 || obj.rejected.length > 4000) {
      throw new Error("Invalid DPO rejected.");
    }
    if (obj.chosen === obj.rejected) throw new Error("Chosen and rejected must differ.");
    const candA = typeof obj.candidateA === "string" && obj.candidateA.length <= 4000 ? obj.candidateA : "";
    const candB = typeof obj.candidateB === "string" && obj.candidateB.length <= 4000 ? obj.candidateB : "";
    const source = typeof obj.source === "string" && TAG_RE.test(obj.source) ? obj.source : "manual";
    return {
      type: "dpo",
      id: obj.id,
      personaId: expectedPersonaId,
      prompt: obj.prompt,
      candidateA: candA,
      candidateB: candB,
      chosen: obj.chosen,
      rejected: obj.rejected,
      source,
      createdAtMs: typeof obj.createdAtMs === "number" ? obj.createdAtMs : 0,
    };
  }

  async function exportPersonaEnvelope(personaId, responses, dpoPairs, passphrase) {
    if (!PERSONA_ID_RE.test(personaId)) throw new Error("Invalid personaId.");
    const meta = {
      type: "meta",
      schemaVersion: 1,
      personaId,
      exportedAtMs: Date.now(),
      answerCount: responses.length,
      dpoCount: dpoPairs.length,
    };
    const lines = [JSON.stringify(meta)];
    responses.forEach((r) => lines.push(JSON.stringify({ ...r, type: "answer" })));
    dpoPairs.forEach((d) => lines.push(JSON.stringify({ ...d, type: "dpo" })));
    const bytes = encoder.encode(lines.join("\n") + "\n");
    try {
      return await encryptBytes(bytes, passphrase);
    } finally {
      zeroize(bytes);
    }
  }

  async function importPersonaEnvelope(envelopeBytes, passphrase, targetPersonaId, holdoutFn) {
    if (!PERSONA_ID_RE.test(targetPersonaId)) throw new Error("Invalid target personaId.");
    const plain = await decryptBytes(envelopeBytes, passphrase);
    try {
      const lines = decoder
        .decode(plain)
        .split(/\r?\n/)
        .map((s) => s.trim())
        .filter(Boolean);
      if (!lines.length || lines.length > 10001) {
        throw new Error("Import file contains invalid number of records.");
      }
      let hasMeta = false;
      const responses = [];
      const dpoPairs = [];
      for (let i = 0; i < lines.length; i++) {
        requireSafeJsonDepth(lines[i]);
        const obj = JSON.parse(lines[i]);
        if (!obj || typeof obj !== "object" || Array.isArray(obj)) {
          throw new Error("Invalid JSONL line.");
        }
        if (i === 0) {
          if (obj.type !== "meta" || obj.schemaVersion !== 1) {
            throw new Error("First line must be a v1 meta header.");
          }
          if (obj.personaId !== targetPersonaId) {
            throw new Error(`Export belongs to persona '${String(obj.personaId)}', not '${targetPersonaId}'.`);
          }
          hasMeta = true;
          continue;
        }
        if (obj.type === "answer") {
          responses.push(sanitizeAnswer(obj, targetPersonaId, holdoutFn));
        } else if (obj.type === "dpo") {
          dpoPairs.push(sanitizeDpo(obj, targetPersonaId));
        } else {
          throw new Error("Unknown or duplicate record type in encrypted import.");
        }
      }
      if (!hasMeta) throw new Error("Import file is missing metadata header.");
      return { responses, dpoPairs };
    } finally {
      zeroize(plain);
    }
  }

  window.MichaelCrypto = {
    encryptBytes,
    decryptBytes,
    deriveSessionKey,
    encryptJsonWithSessionKey,
    decryptJsonWithSessionKey,
    exportPersonaEnvelope,
    importPersonaEnvelope,
    validatePassphrase,
    requireSafeJsonDepth,
    zeroize,
  };
})();
