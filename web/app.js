/* Zero-dependency Michael Web PWA Companion — Nocturne Mirror edition.
 * - Non-extractable AES-256-GCM session CryptoKey in RAM (passphrase discarded on unlock).
 * - Zero innerHTML and zero inline style attributes (strict CSP compliant).
 * - Bespoke SVG artwork, animated SVG progress ring, 7-axis radar chart, bottom navigation.
 * - Strictly loopback-only chat endpoint (no wildcard *.ts.net Funnel exposure).
 */
(function () {
  "use strict";

  const DB_NAME = "michael_encrypted_vault_v2";
  const STORE_NAME = "blobs";
  const VAULT_KEY = "workspace_enc";
  const PERSONA_ID_RE = /^[a-z0-9][a-z0-9_-]{0,31}$/;
  const AUTO_LOCK_MS = 5 * 60 * 1000;
  const HIDDEN_LOCK_MS = 60 * 1000;
  const MAX_RECORDS = 10000;
  const SVG_NS = "http://www.w3.org/2000/svg";

  let sessionKey = null;
  let sessionSalt = null;
  let sessionIterations = 600000;
  let state = null;
  let lockEpoch = 0;
  let lastActivityMs = 0;
  let hiddenAtMs = 0;

  let screen = "home";
  let deck = null;
  let statusMsg = null;
  let errorMsg = null;
  let chatMessages = [];
  let endpointUrl = "http://127.0.0.1:8080/v1/chat/completions";
  let localApiKey = "";
  let lockTimer = null;
  let dbPromise = null;
  let isBusy = false;
  let csrfToken = null;
  let launchToken = null;
  let syncPollTimer = null;
  let statusSeq = 0;

  // Consume out-of-band launch token from URL fragment once and strip immediately from address bar.
  (function consumeLaunchToken() {
    const h = window.location.hash || "";
    const m = /^#token=([A-Za-z0-9_-]{20,128})$/.exec(h);
    if (m) {
      launchToken = m[1];
      try {
        window.history.replaceState(null, "", window.location.pathname + window.location.search);
      } catch (_) {}
    }
  })();

  const root = document.getElementById("app");

  function el(tag, attrs, children) {
    const node = document.createElement(tag);
    if (attrs) {
      for (const [k, v] of Object.entries(attrs)) {
        if (k === "class") node.className = v;
        else if (k === "text") node.textContent = v;
        else if (k.startsWith("on") && typeof v === "function") {
          node.addEventListener(k.slice(2).toLowerCase(), v);
        } else if (v !== undefined && v !== null && v !== false) {
          node.setAttribute(k, String(v));
        }
      }
    }
    (children || []).forEach((c) => {
      if (c === null || c === undefined || c === false) return;
      node.appendChild(typeof c === "string" ? document.createTextNode(c) : c);
    });
    return node;
  }

  function svgEl(tag, attrs, children) {
    const node = document.createElementNS(SVG_NS, tag);
    if (attrs) {
      for (const [k, v] of Object.entries(attrs)) {
        node.setAttribute(k, String(v));
      }
    }
    (children || []).forEach((c) => {
      if (c) node.appendChild(c);
    });
    return node;
  }

  function buildProgressRing(current, target) {
    const pct = Math.min(1, Math.max(0, current / Math.max(1, target)));
    const r = 30;
    const circ = 2 * Math.PI * r;
    const dashOffset = circ * (1 - pct);
    const svg = svgEl("svg", { viewBox: "0 0 76 76", class: "ring-svg", role: "img", "aria-label": `${Math.round(pct * 100)}% complete` }, [
      svgEl("circle", { cx: 38, cy: 38, r, fill: "none", stroke: "#252A4A", "stroke-width": 6 }),
      svgEl("circle", {
        cx: 38, cy: 38, r,
        fill: "none",
        stroke: "#F2B463",
        "stroke-width": 6,
        "stroke-linecap": "round",
        "stroke-dasharray": circ.toFixed(2),
        "stroke-dashoffset": dashOffset.toFixed(2),
        transform: "rotate(-90 38 38)",
      }),
      svgEl("text", {
        x: 38, y: 34, "text-anchor": "middle", "dominant-baseline": "central",
        fill: "#F2F0EC", "font-size": 14, "font-weight": 600,
      }),
      svgEl("text", {
        x: 38, y: 52, "text-anchor": "middle",
        fill: "#B2B8C9", "font-size": 9,
      }),
    ]);
    svg.children[2].textContent = `${Math.round(pct * 100)}%`;
    svg.children[3].textContent = `${current}/${target}`;
    return svg;
  }

  function buildRadarChart(counts) {
    const axes = window.MichaelPrompts.AXES;
    const cx = 134;
    const cy = 108;
    const maxR = 72;
    const n = axes.length;
    const maxPerAxis = 10;

    const ringNodes = [0.33, 0.66, 1].map((frac) => {
      const pts = axes.map((_, i) => {
        const a = (2 * Math.PI * i) / n - Math.PI / 2;
        return `${(cx + maxR * frac * Math.cos(a)).toFixed(1)},${(cy + maxR * frac * Math.sin(a)).toFixed(1)}`;
      }).join(" ");
      return svgEl("polygon", { points: pts, fill: "none", stroke: "#30364C", "stroke-width": frac === 1 ? 1.2 : 0.8 });
    });

    const spokes = axes.map((_, i) => {
      const a = (2 * Math.PI * i) / n - Math.PI / 2;
      return svgEl("line", {
        x1: cx, y1: cy,
        x2: (cx + maxR * Math.cos(a)).toFixed(1),
        y2: (cy + maxR * Math.sin(a)).toFixed(1),
        stroke: "#30364C", "stroke-width": 0.8,
      });
    });

    const dots = [];
    const dataPts = axes.map((ax, i) => {
      const val = Math.min(1, Math.max(0.08, (counts[ax.id] || 0) / maxPerAxis));
      const a = (2 * Math.PI * i) / n - Math.PI / 2;
      const x = cx + maxR * val * Math.cos(a);
      const y = cy + maxR * val * Math.sin(a);
      dots.push(
        svgEl("circle", { cx: x.toFixed(1), cy: y.toFixed(1), r: 4, fill: (counts[ax.id] || 0) > 0 ? "#F2B463" : "#8E9BF5" })
      );
      return `${x.toFixed(1)},${y.toFixed(1)}`;
    }).join(" ");

    const labels = axes.map((ax, i) => {
      const a = (2 * Math.PI * i) / n - Math.PI / 2;
      const lx = cx + (maxR + 18) * Math.cos(a);
      const ly = cy + (maxR + 14) * Math.sin(a);
      const t = svgEl("text", {
        x: lx.toFixed(1), y: ly.toFixed(1),
        "text-anchor": "middle", "dominant-baseline": "central",
        fill: "#B2B8C9", "font-size": 9.5,
      });
      t.textContent = ax.label.split(" ")[0];
      return t;
    });

    return el("div", { class: "radar-wrap" }, [
      svgEl("svg", { viewBox: "0 0 268 216", width: 268, height: 216, role: "img", "aria-label": "Personality axis coverage chart" }, [
        ...ringNodes,
        ...spokes,
        svgEl("polygon", {
          points: dataPts,
          fill: "#F2B463",
          "fill-opacity": "0.22",
          stroke: "#F2B463",
          "stroke-width": 2,
          "stroke-linejoin": "round",
        }),
        ...dots,
        ...labels,
      ]),
    ]);
  }

  function renderBottomNav() {
    if (!sessionKey || screen === "deck") return null;
    const tabs = [
      ["home", "Home"],
      ["dpo", "Calibrate"],
      ["chat", "Chat"],
      ["sync", "Sync"],
      ["personas", "Copies"],
    ];
    return el(
      "nav",
      { class: "bottom-nav", "aria-label": "Primary navigation" },
      tabs.map(([id, label]) =>
        el("button", {
          type: "button",
          class: "nav-item" + (screen === id ? " active" : ""),
          "aria-current": screen === id ? "page" : false,
          text: label,
          onclick: () => go(id),
        })
      )
    );
  }

  function mount(viewNode) {
    const nav = renderBottomNav();
    const wrapper = el("div", { class: "view-enter stack" }, [viewNode]);
    if (nav) root.replaceChildren(wrapper, nav);
    else root.replaceChildren(wrapper);
  }

  function randomHex(byteCount) {
    const arr = crypto.getRandomValues(new Uint8Array(byteCount));
    return Array.from(arr, (b) => b.toString(16).padStart(2, "0")).join("");
  }

  function randomId(prefix) {
    return prefix + "_" + randomHex(10);
  }

  function normalizePersonaId(raw) {
    const s = String(raw || "")
      .trim()
      .toLowerCase()
      .replace(/[^a-z0-9_-]+/g, "-")
      .replace(/^[-_]+|[-_]+$/g, "")
      .slice(0, 32);
    return PERSONA_ID_RE.test(s) ? s : "default";
  }

  function openDb() {
    if (!dbPromise) {
      dbPromise = new Promise((resolve, reject) => {
        const req = indexedDB.open(DB_NAME, 1);
        req.onupgradeneeded = () => {
          if (!req.result.objectStoreNames.contains(STORE_NAME)) {
            req.result.createObjectStore(STORE_NAME);
          }
        };
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => {
          dbPromise = null;
          reject(req.error);
        };
      });
    }
    return dbPromise;
  }

  async function idbGet(key) {
    const db = await openDb();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(STORE_NAME, "readonly");
      const req = tx.objectStore(STORE_NAME).get(key);
      req.onsuccess = () => resolve(req.result || null);
      req.onerror = () => reject(tx.error);
    });
  }

  async function idbPut(key, val) {
    const db = await openDb();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(STORE_NAME, "readwrite");
      tx.objectStore(STORE_NAME).put(val, key);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    });
  }

  function makeVaultsMap(rawVaults) {
    const map = Object.create(null);
    if (rawVaults && typeof rawVaults === "object") {
      for (const key of Object.keys(rawVaults)) {
        if (PERSONA_ID_RE.test(key) && rawVaults[key] && typeof rawVaults[key] === "object") {
          const src = rawVaults[key];
          map[key] = {
            responses: Array.isArray(src.responses) ? src.responses : [],
            dpoPairs: Array.isArray(src.dpoPairs) ? src.dpoPairs : [],
            skippedIds: Array.isArray(src.skippedIds) ? src.skippedIds : [],
          };
        }
      }
    }
    if (!map.default) map.default = { responses: [], dpoPairs: [], skippedIds: [] };
    return map;
  }

  function emptyState() {
    return {
      activePersonaId: "default",
      personas: [{ personaId: "default", displayName: "Me" }],
      vaults: makeVaultsMap(null),
    };
  }

  function sanitizeLoadedState(raw) {
    const personas = Array.isArray(raw && raw.personas)
      ? raw.personas
          .filter((p) => p && PERSONA_ID_RE.test(p.personaId) && typeof p.displayName === "string")
          .slice(0, 20)
          .map((p) => ({ personaId: p.personaId, displayName: p.displayName.slice(0, 40) }))
      : [];
    if (!personas.length) personas.push({ personaId: "default", displayName: "Me" });
    const vaults = makeVaultsMap(raw && raw.vaults);
    const active = personas.some((p) => p.personaId === (raw && raw.activePersonaId))
      ? raw.activePersonaId
      : personas[0].personaId;
    if (!vaults[active]) vaults[active] = { responses: [], dpoPairs: [], skippedIds: [] };
    return { activePersonaId: active, personas, vaults };
  }

  function currentVault() {
    const id = state.activePersonaId;
    if (!Object.hasOwn(state.vaults, id)) {
      state.vaults[id] = { responses: [], dpoPairs: [], skippedIds: [] };
    }
    return state.vaults[id];
  }

  async function persist() {
    if (!sessionKey || !state) return;
    const myEpoch = lockEpoch;
    const run = async () => {
      if (!sessionKey || !state || myEpoch !== lockEpoch) return;
      const { iv, ct } = await window.MichaelCrypto.encryptJsonWithSessionKey(state, sessionKey);
      if (!sessionKey || myEpoch !== lockEpoch) return;
      await idbPut(VAULT_KEY, { salt: sessionSalt, iterations: sessionIterations, iv, ct });
    };
    if (navigator.locks && navigator.locks.request) {
      await navigator.locks.request("michael_vault_write", run);
    } else {
      await run();
    }
  }

  function checkAutoLockExpired() {
    if (!sessionKey) return false;
    const now = Date.now();
    if (hiddenAtMs > 0 && now - hiddenAtMs >= HIDDEN_LOCK_MS) {
      lockVault();
      return true;
    }
    if (lastActivityMs > 0 && now - lastActivityMs >= AUTO_LOCK_MS) {
      lockVault();
      return true;
    }
    return false;
  }

  function touchActivity() {
    if (!sessionKey) return;
    if (checkAutoLockExpired()) return;
    lastActivityMs = Date.now();
    if (lockTimer) clearTimeout(lockTimer);
    lockTimer = setTimeout(lockVault, AUTO_LOCK_MS);
  }

  function lockVault() {
    lockEpoch++;
    isBusy = false;
    sessionKey = null;
    sessionSalt = null;
    state = null;
    deck = null;
    chatMessages = [];
    localApiKey = "";
    csrfToken = null;
    endpointUrl = "http://127.0.0.1:8080/v1/chat/completions";
    statusMsg = null;
    errorMsg = null;
    hiddenAtMs = 0;
    lastActivityMs = 0;
    if (lockTimer) clearTimeout(lockTimer);
    lockTimer = null;
    if (syncPollTimer) clearTimeout(syncPollTimer);
    syncPollTimer = null;
    render();
  }

  function switchActivePersona(personaId) {
    if (!PERSONA_ID_RE.test(personaId)) return;
    if (!state.personas.some((p) => p.personaId === personaId)) return;
    if (state.activePersonaId === personaId) return;
    state.activePersonaId = personaId;
    chatMessages = [];
    deck = null;
  }

  function validateLocalEndpoint(rawUrl) {
    const parsed = new URL(rawUrl.trim());
    if (parsed.protocol !== "http:") {
      throw new Error("Blocked: loopback endpoint must use http:// (CSP allows http loopback only).");
    }
    if (parsed.username || parsed.password || parsed.search || parsed.hash) {
      throw new Error("Blocked: credentials, query strings, and fragments are not allowed.");
    }
    const host = parsed.hostname.toLowerCase();
    const isLoopback = host === "127.0.0.1" || host === "localhost" || host === "[::1]";
    if (!isLoopback) {
      throw new Error(
        "Blocked: only 127.0.0.1, localhost, or [::1] allowed by default. Pin your exact private Tailscale Serve origin manually if needed."
      );
    }
    if (parsed.pathname !== "/v1/chat/completions") {
      throw new Error("Blocked: endpoint path must be /v1/chat/completions.");
    }
    return parsed.toString();
  }

  function renderBanners() {
    const nodes = [];
    if (statusMsg) nodes.push(el("div", { class: "banner banner-ok", role: "status", text: statusMsg }));
    if (errorMsg) nodes.push(el("div", { class: "banner banner-err", role: "alert", text: errorMsg }));
    return nodes;
  }

  function privateTextAreaAttrs(placeholder, maxLength = 4000) {
    return {
      placeholder,
      autocomplete: "off",
      spellcheck: "false",
      autocorrect: "off",
      autocapitalize: "off",
      maxlength: String(maxLength),
    };
  }

  async function renderLockScreen() {
    const myEpoch = lockEpoch;
    let existingBlob = null;
    try {
      existingBlob = await idbGet(VAULT_KEY);
    } catch (_) {
      errorMsg = "IndexedDB unavailable in this browser context.";
    }
    if (myEpoch !== lockEpoch) return;

    const pwInput = el("input", {
      type: "password",
      autocomplete: existingBlob ? "current-password" : "new-password",
      spellcheck: "false",
      maxlength: "256",
      placeholder: existingBlob ? "Vault passphrase" : "Create vault passphrase (min 10 chars)",
    });

    const submit = async () => {
      if (isBusy) return;
      isBusy = true;
      errorMsg = null;
      const pw = pwInput.value;
      pwInput.value = "";
      const unlockEpoch = lockEpoch;
      try {
        window.MichaelCrypto.validatePassphrase(pw);
        if (existingBlob && existingBlob.salt && existingBlob.iv && existingBlob.ct) {
          const derived = await window.MichaelCrypto.deriveSessionKey(
            pw,
            existingBlob.salt,
            existingBlob.iterations || 600000
          );
          const decoded = await window.MichaelCrypto.decryptJsonWithSessionKey(
            existingBlob.iv,
            existingBlob.ct,
            derived.key
          );
          if (unlockEpoch !== lockEpoch) return;
          sessionKey = derived.key;
          sessionSalt = derived.salt;
          sessionIterations = derived.iterations;
          state = sanitizeLoadedState(decoded);
        } else {
          const derived = await window.MichaelCrypto.deriveSessionKey(pw, null);
          if (unlockEpoch !== lockEpoch) return;
          const fresh = emptyState();
          sessionKey = derived.key;
          sessionSalt = derived.salt;
          sessionIterations = derived.iterations;
          state = fresh;
          try {
            await persist();
          } catch (persistErr) {
            sessionKey = null;
            sessionSalt = null;
            state = null;
            throw persistErr;
          }
        }
        screen = "home";
        lastActivityMs = Date.now();
        hiddenAtMs = 0;
        touchActivity();
        render();
      } catch (err) {
        errorMsg = err && err.message ? err.message : "Could not unlock vault.";
        render();
      } finally {
        isBusy = false;
      }
    };

    pwInput.addEventListener("keydown", (e) => {
      if (e.key === "Enter") submit();
    });

    mount(
      el("div", { class: "lock-wrap" }, [
        el("img", { src: "assets/icon.svg", alt: "Michael logo", class: "brand-mark" }),
        el("h1", { text: "Michael" }),
        el("p", { class: "subtle", text: "A quiet, private mirror of how you think." }),
        el("span", { class: "pill-indigo", text: "AES-256-GCM  •  Zero Cloud" }),
        el("div", { class: "card stack lock-card" }, [
          ...renderBanners(),
          pwInput,
          el("button", {
            class: "btn-primary",
            text: existingBlob ? "Unlock Vault" : "Create Encrypted Vault",
            onclick: submit,
          }),
        ]),
      ])
    );
  }

  function renderHome() {
    const v = currentVault();
    const counts = window.MichaelPrompts.axisCounts(v.responses);
    const active = state.personas.find((p) => p.personaId === state.activePersonaId);
    const holdouts = v.responses.filter((r) => r.isHoldout).length;
    const totalPrompts = window.MichaelPrompts.PROMPTS.length;

    const personaChips = el(
      "div",
      { class: "chip-wrap" },
      state.personas.map((p) =>
        el("button", {
          type: "button",
          class: "chip" + (p.personaId === state.activePersonaId ? " selected" : ""),
          "aria-pressed": p.personaId === state.activePersonaId ? "true" : "false",
          text: p.displayName,
          onclick: async () => {
            const ep = lockEpoch;
            switchActivePersona(p.personaId);
            await persist();
            if (ep === lockEpoch) render();
          },
        })
      )
    );

    const bars = window.MichaelPrompts.AXES.map((a) => {
      const c = counts[a.id] || 0;
      return el("div", { class: "bar-group" }, [
        el("div", { class: "row-between" }, [
          el("span", { class: "subtle", text: a.label }),
          el("span", { class: "muted", text: `${c} / 10` }),
        ]),
        el("progress", { class: "bar-progress", value: String(Math.min(10, c)), max: "10", "aria-label": `${a.label} coverage` }),
      ]);
    });

    mount(
      el("div", { class: "stack" }, [
        el("div", { class: "row-between" }, [
          el("div", { class: "row" }, [
            el("img", { src: "assets/icon.svg", alt: "", class: "brand-mark-sm" }),
            el("div", {}, [
              el("h2", { text: active ? active.displayName : "Michael" }),
              el("div", { class: "muted", text: `AES-256-GCM  •  ${state.activePersonaId}` }),
            ]),
          ]),
          el("button", { class: "btn-ghost", text: "Lock", onclick: lockVault }),
        ]),
        state.personas.length > 1 ? personaChips : null,
        ...renderBanners(),
        el("div", { class: "hero-card" }, [
          el("img", { src: "assets/art_mirror_hero.svg", alt: "", class: "hero-art" }),
          el("div", { class: "row-between hero-fg" }, [
            el("div", { class: "stack" }, [
              el("span", { class: "tag", text: "Daily Reflection" }),
              el("h1", { text: v.responses.length === 0 ? "Start shaping your twin." : "Keep sharpening your voice." }),
            ]),
            buildProgressRing(Math.min(v.responses.length, totalPrompts), totalPrompts),
          ]),
          el("div", { class: "row hero-fg" }, [
            el("button", { class: "flex-1", text: "Answer 1", onclick: () => startDeck(1) }),
            el("button", { class: "btn-primary flex-1", text: "Quick 10", onclick: () => startDeck(10) }),
          ]),
        ]),
        el("div", { class: "grid-3" }, [
          el("div", { class: "stat" }, [
            el("div", { class: "stat-val", text: String(v.responses.length) }),
            el("div", { class: "muted", text: "Answers" }),
          ]),
          el("div", { class: "stat" }, [
            el("div", { class: "stat-val stat-val-indigo", text: String(v.dpoPairs.length) }),
            el("div", { class: "muted", text: "DPO Pairs" }),
          ]),
          el("div", { class: "stat" }, [
            el("div", { class: "stat-val stat-val-ok", text: String(holdouts) }),
            el("div", { class: "muted", text: "Holdout" }),
          ]),
        ]),
        el("div", { class: "card stack" }, [
          el("div", { class: "row-between" }, [
            el("h2", { text: "Trait Constellation" }),
            el("span", { class: "pill-indigo", text: "7 Axes" }),
          ]),
          buildRadarChart(counts),
          ...bars,
        ]),
      ])
    );
  }

  function startDeck(count) {
    const v = currentVault();
    deck = {
      prompts: window.MichaelPrompts.pickBalancedDeck(v.responses, new Set(v.skippedIds), count),
      index: 0,
      answered: 0,
      selected: [],
      text: "",
      confidence: 4,
      followUp: null,
      lastId: null,
    };
    go("deck");
  }

  function renderDeck() {
    if (!deck || deck.index >= deck.prompts.length) {
      mount(
        el("div", { class: "card stack card-enter" }, [
          el("div", { class: "row" }, [
            el("img", { src: "assets/icon.svg", alt: "", class: "brand-mark-sm" }),
            el("h2", { text: "Captured quietly." }),
          ]),
          el("div", { class: "subtle", text: `${deck ? deck.answered : 0} answer(s) encrypted in your browser vault.` }),
          el("div", { class: "row" }, [
            el("button", { class: "flex-1", text: "Home", onclick: () => go("home") }),
            el("button", { class: "btn-primary flex-1", text: "Run 10 more", onclick: () => startDeck(10) }),
          ]),
        ])
      );
      return;
    }

    const dots = el(
      "div",
      { class: "progress-dots" },
      deck.prompts.map((_, i) =>
        el("div", { class: "dot" + (i < deck.index ? " done" : i === deck.index ? " active" : "") })
      )
    );

    if (deck.followUp) {
      const fuArea = el("textarea", privateTextAreaAttrs("One honest sentence..."));
      fuArea.addEventListener("input", () => touchActivity());
      mount(
        el("div", { class: "stack" }, [
          dots,
          el("div", { class: "card stack card-enter" }, [
            el("span", { class: "tag", text: "Quick Follow-Up (Optional)" }),
            el("h2", { text: deck.followUp }),
            fuArea,
            el("div", { class: "row" }, [
              el("button", {
                class: "flex-1",
                text: "Skip",
                onclick: () => {
                  deck.followUp = null;
                  deck.index++;
                  render();
                },
              }),
              el("button", {
                class: "btn-primary flex-1",
                text: "Save & Next",
                onclick: async () => {
                  const ep = lockEpoch;
                  const val = fuArea.value.trim().slice(0, 4000);
                  if (val) {
                    const rec = currentVault().responses.find((r) => r.id === deck.lastId);
                    if (rec) {
                      rec.followUpQuestion = deck.followUp;
                      rec.followUpAnswer = val;
                      await persist();
                    }
                  }
                  if (ep !== lockEpoch) return;
                  deck.followUp = null;
                  deck.index++;
                  render();
                },
              }),
            ]),
          ]),
        ])
      );
      return;
    }

    const p = deck.prompts[deck.index];
    const maxSel = p.format === "ranking" ? 2 : 1;
    const textArea = el(
      "textarea",
      privateTextAreaAttrs(p.options ? "Optional nuance..." : "Write how you'd actually respond...")
    );
    textArea.value = deck.text;
    textArea.addEventListener("input", () => {
      deck.text = textArea.value.slice(0, 4000);
      touchActivity();
    });

    const optionButtons = [];
    (p.options || []).forEach((opt) => {
      const btn = el("button", {
        class: "option-btn" + (deck.selected.includes(opt) ? " selected" : ""),
        text: opt,
      });
      btn.addEventListener("click", () => {
        touchActivity();
        if (maxSel === 1) deck.selected = deck.selected.includes(opt) ? [] : [opt];
        else if (deck.selected.includes(opt)) deck.selected = deck.selected.filter((x) => x !== opt);
        else if (deck.selected.length < maxSel) deck.selected = [...deck.selected, opt];
        else deck.selected = [...deck.selected.slice(1), opt];
        optionButtons.forEach(({ opt: o, btn: b }) => {
          b.className = "option-btn" + (deck.selected.includes(o) ? " selected" : "");
        });
      });
      optionButtons.push({ opt, btn });
    });

    const confLabel = el("span", { class: "muted", text: `Confidence: ${deck.confidence}/5` });
    const confButtons = [1, 2, 3, 4, 5].map((n) => {
      const b = el("button", {
        class: "chip" + (deck.confidence === n ? " selected" : ""),
        text: String(n),
      });
      b.addEventListener("click", () => {
        touchActivity();
        deck.confidence = n;
        confLabel.textContent = `Confidence: ${n}/5`;
        confButtons.forEach((btn, idx) => {
          btn.className = "chip" + (idx + 1 === n ? " selected" : "");
        });
      });
      return b;
    });

    const submit = async () => {
      const txt = deck.text.trim();
      if (!txt && !deck.selected.length) {
        errorMsg = "Write a short reply or pick an option first.";
        render();
        return;
      }
      const ep = lockEpoch;
      errorMsg = null;
      const v = currentVault();
      const rec = {
        type: "answer",
        id: randomId("ans"),
        personaId: state.activePersonaId,
        promptId: p.id,
        axis: p.axis,
        contextTag: p.contextTag,
        format: p.format,
        question: p.question,
        answerText: txt,
        selectedOptions: deck.selected.slice(),
        confidence: deck.confidence,
        isHoldout: window.MichaelPrompts.isHoldoutPrompt(state.activePersonaId, p.id),
        createdAtMs: Date.now(),
      };
      v.responses.push(rec);
      v.skippedIds = v.skippedIds.filter((id) => id !== p.id);
      await persist();
      if (ep !== lockEpoch) return;
      deck.answered++;
      deck.lastId = rec.id;
      deck.text = "";
      deck.selected = [];
      deck.confidence = 4;
      if (p.followUpIfShort && txt.length > 0 && txt.length < 48 && !rec.selectedOptions.length) {
        deck.followUp = p.followUpIfShort;
      } else {
        deck.index++;
      }
      render();
    };

    mount(
      el("div", { class: "stack" }, [
        el("div", { class: "row-between" }, [
          el("button", { class: "btn-ghost", text: "← Home", onclick: () => go("home") }),
          el("span", { class: "tag", text: `${deck.index + 1} of ${deck.prompts.length}` }),
          el("button", {
            class: "btn-ghost",
            text: "Skip",
            onclick: async () => {
              const ep = lockEpoch;
              const v = currentVault();
              if (!v.skippedIds.includes(p.id)) v.skippedIds.push(p.id);
              await persist();
              if (ep !== lockEpoch) return;
              errorMsg = null;
              deck.index++;
              deck.text = "";
              deck.selected = [];
              deck.confidence = 4;
              render();
            },
          }),
        ]),
        dots,
        ...renderBanners(),
        el("div", { class: "card stack card-enter" }, [
          el("div", { class: "row-between" }, [
            el("span", { class: "pill-indigo", text: p.axis.toUpperCase() }),
            el("span", { class: "muted", text: `#${p.contextTag}` }),
          ]),
          el("h2", { text: p.question }),
          ...optionButtons.map((x) => x.btn),
          textArea,
          el("div", { class: "chip-wrap" }, [confLabel, ...confButtons]),
          el("button", {
            class: "btn-primary",
            text: deck.index + 1 === deck.prompts.length ? "Save & Finish" : "Save & Next",
            onclick: submit,
          }),
        ]),
      ])
    );
  }

  function renderDpo() {
    const promptIn = el("textarea", privateTextAreaAttrs("Non-holdout scenario...", 600));
    const aIn = el("textarea", privateTextAreaAttrs("Candidate A..."));
    const bIn = el("textarea", privateTextAreaAttrs("Candidate B..."));
    const rewriteIn = el("textarea", privateTextAreaAttrs("Or write what you'd really say..."));
    const bannerBox = el("div", { class: "stack" }, renderBanners());

    const showLocalErr = (msg) => {
      errorMsg = msg;
      statusMsg = null;
      bannerBox.replaceChildren(...renderBanners());
    };

    const save = async (chosen, rejected) => {
      const p = promptIn.value.trim();
      const c = chosen.trim();
      const r = rejected.trim();
      if (!p || !c || !r || c === r) {
        showLocalErr("Enter a prompt and two distinct replies (draft preserved).");
        return;
      }
      const ep = lockEpoch;
      currentVault().dpoPairs.push({
        type: "dpo",
        id: randomId("dpo"),
        personaId: state.activePersonaId,
        prompt: p.slice(0, 600),
        candidateA: aIn.value.trim().slice(0, 4000),
        candidateB: bIn.value.trim().slice(0, 4000),
        chosen: c.slice(0, 4000),
        rejected: r.slice(0, 4000),
        source: "web_manual",
        createdAtMs: Date.now(),
      });
      await persist();
      if (ep !== lockEpoch) return;
      errorMsg = null;
      statusMsg = "Saved encrypted DPO pair.";
      render();
    };

    mount(
      el("div", { class: "stack" }, [
        el("div", { class: "art-banner" }, [
          el("img", { src: "assets/art_clone_orbs.svg", alt: "", class: "art-banner-img" }),
          el("div", { class: "hero-fg" }, [
            el("span", { class: "tag", text: "DPO Calibration" }),
            el("h2", { text: "Spot the Impostor" }),
          ]),
          el("span", { class: "pill-indigo hero-fg", text: `${currentVault().dpoPairs.length} saved` }),
        ]),
        bannerBox,
        el("div", { class: "card stack" }, [
          promptIn,
          aIn,
          bIn,
          el("div", { class: "row" }, [
            el("button", { class: "flex-1", text: "Prefer A", onclick: () => save(aIn.value, bIn.value) }),
            el("button", { class: "btn-primary flex-1", text: "Prefer B", onclick: () => save(bIn.value, aIn.value) }),
          ]),
          rewriteIn,
          el("button", { text: "Save My Rewrite", onclick: () => save(rewriteIn.value, aIn.value || bIn.value) }),
        ]),
      ])
    );
  }

  function renderChat() {
    const urlIn = el("input", { type: "url", value: endpointUrl, autocomplete: "off", spellcheck: "false" });
    urlIn.addEventListener("input", () => (endpointUrl = urlIn.value));
    const keyIn = el("input", {
      type: "password",
      value: localApiKey,
      autocomplete: "off",
      spellcheck: "false",
      placeholder: "Optional local --api-key Bearer token",
    });
    keyIn.addEventListener("input", () => (localApiKey = keyIn.value));
    const msgIn = el("textarea", privateTextAreaAttrs("Ask your local twin something..."));
    const bannerBox = el("div", { class: "stack" }, renderBanners());
    const log = el("div", { class: "chat-log" });

    const refreshLog = () => {
      if (!chatMessages.length) {
        log.replaceChildren(
          el("div", { class: "muted", text: "Start a local conversation — zero public cloud traffic." })
        );
        return;
      }
      log.replaceChildren(
        ...chatMessages.map((m) =>
          el("div", { class: "msg " + (m.role === "user" ? "msg-user" : "msg-bot"), text: m.content })
        )
      );
      log.scrollTop = log.scrollHeight;
    };
    refreshLog();

    const send = async () => {
      const text = msgIn.value.trim();
      if (!text) return;
      touchActivity();
      if (!sessionKey) return;
      errorMsg = null;
      bannerBox.replaceChildren();
      let safeUrl;
      try {
        safeUrl = validateLocalEndpoint(endpointUrl);
      } catch (err) {
        errorMsg = err.message;
        bannerBox.replaceChildren(...renderBanners());
        return;
      }
      const ep = lockEpoch;
      msgIn.value = "";
      chatMessages.push({ role: "user", content: text });
      refreshLog();

      const headers = { "Content-Type": "application/json" };
      if (localApiKey.trim()) headers["Authorization"] = `Bearer ${localApiKey.trim()}`;

      try {
        const res = await fetch(safeUrl, {
          method: "POST",
          headers,
          redirect: "error",
          credentials: "omit",
          referrerPolicy: "no-referrer",
          body: JSON.stringify({
            model: "local",
            messages: [
              {
                role: "system",
                content:
                  "You are a conversational twin answering in the user's natural voice, reflecting their real habits, phrasing, and trade-offs. Be concise and authentic.",
              },
              ...chatMessages.slice(-8),
            ],
            temperature: 0.7,
            max_tokens: 256,
            chat_template_kwargs: { enable_thinking: false },
          }),
        });
        if (ep !== lockEpoch) return;
        if (!res.ok) throw new Error(`Local server returned HTTP ${res.status}`);
        const data = await res.json();
        if (ep !== lockEpoch) return;
        const reply =
          data && data.choices && data.choices[0] && data.choices[0].message
            ? String(data.choices[0].message.content || "")
            : "(empty response)";
        chatMessages.push({ role: "assistant", content: reply });
        refreshLog();
      } catch (err) {
        if (ep !== lockEpoch) return;
        chatMessages.pop();
        msgIn.value = text;
        refreshLog();
        errorMsg = err && err.message ? err.message : "Could not reach local model server.";
        bannerBox.replaceChildren(...renderBanners());
      }
    };

    mount(
      el("div", { class: "stack" }, [
        el("div", { class: "art-banner" }, [
          el("img", { src: "assets/art_clone_orbs.svg", alt: "", class: "art-banner-img" }),
          el("div", { class: "hero-fg" }, [
            el("span", { class: "tag", text: "Loopback Only" }),
            el("h2", { text: "Local Twin Chat" }),
          ]),
          el("button", {
            class: "btn-ghost hero-fg",
            text: "Clear",
            onclick: () => {
              chatMessages = [];
              refreshLog();
            },
          }),
        ]),
        bannerBox,
        el("div", { class: "card stack" }, [
          urlIn,
          keyIn,
          log,
          msgIn,
          el("button", { class: "btn-primary", text: "Send", onclick: send }),
        ]),
      ])
    );
  }

  async function computePersonaTagHex(personaId) {
    const enc = new TextEncoder().encode(`michael-sync-tag-v1:${personaId}`);
    const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", enc));
    return Array.from(digest.slice(0, 8), (b) => b.toString(16).padStart(2, "0")).join("");
  }

  async function ensureCsrfToken() {
    if (!launchToken) {
      throw new Error("Open the tokenized URL printed by python web/serve_secure.py to enable local sync/train.");
    }
    if (csrfToken) return csrfToken;
    const res = await fetch("./api/csrf", {
      method: "GET",
      credentials: "same-origin",
      redirect: "error",
      referrerPolicy: "no-referrer",
      cache: "no-store",
      headers: { "X-Michael-Launch": launchToken },
    });
    if (!res.ok) {
      throw new Error("Local sync server rejected token — reopen the URL printed by serve_secure.py.");
    }
    const data = await res.json();
    if (!data || typeof data.token !== "string" || !data.token) {
      throw new Error("Invalid CSRF response from local server.");
    }
    csrfToken = data.token;
    return csrfToken;
  }

  function renderSync() {
    const autoPw = el("input", {
      type: "password",
      autocomplete: "current-password",
      spellcheck: "false",
      maxlength: "256",
      placeholder: "Sync passphrase (needed to upload fresh snapshot)",
    });
    const expPw = el("input", {
      type: "password",
      autocomplete: "new-password",
      spellcheck: "false",
      maxlength: "256",
      placeholder: "Export passphrase (min 10 chars)",
    });
    const impPw = el("input", {
      type: "password",
      autocomplete: "current-password",
      spellcheck: "false",
      maxlength: "256",
      placeholder: "Import passphrase (min 10 chars)",
    });
    const fileIn = el("input", { type: "file", accept: ".enc,*/*" });
    const bannerBox = el("div", { class: "stack" }, renderBanners());
    const syncStatePill = el("span", { class: "pill-indigo", text: "Checking..." });
    const syncMetaText = el("div", { class: "subtle", text: "Checking local orchestrator status..." });
    const syncDetails = el("div", { class: "muted", text: "" });
    const syncBtn = el("button", { class: "btn-primary flex-1", text: "Sync Now" });
    const trainBtn = el("button", { class: "flex-1", text: "Train Twin Now" });
    const forceBtn = el("button", { class: "btn-ghost", text: "Force Retrain (< 10 new)" });

    const setBanner = (ok, msg) => {
      statusMsg = ok ? msg : null;
      errorMsg = ok ? null : msg;
      bannerBox.replaceChildren(...renderBanners());
    };

    const loadStatus = async () => {
      if (syncPollTimer) {
        clearTimeout(syncPollTimer);
        syncPollTimer = null;
      }
      if (!launchToken) {
        syncStatePill.textContent = "LOCKED";
        syncMetaText.textContent = "Open the tokenized URL printed by python web/serve_secure.py to enable Auto-Sync & Train.";
        syncDetails.textContent = "Manual offline export/import below always works.";
        syncBtn.disabled = true;
        trainBtn.disabled = true;
        forceBtn.disabled = true;
        return;
      }
      const mySeq = ++statusSeq;
      const ep = lockEpoch;
      try {
        const res = await fetch("./api/status", {
          method: "GET",
          credentials: "same-origin",
          redirect: "error",
          referrerPolicy: "no-referrer",
          cache: "no-store",
          headers: { "X-Michael-Launch": launchToken },
        });
        if (ep !== lockEpoch || mySeq !== statusSeq || screen !== "sync") return;
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const st = await res.json();
        syncStatePill.textContent = st.running ? "RUNNING" : st.configured ? String(st.state || "idle").toUpperCase() : "SETUP";
        syncMetaText.textContent = String(st.message || "Ready");
        const lastSync = st.lastSyncAtMs > 0 ? new Date(st.lastSyncAtMs).toLocaleString() : "Never";
        syncDetails.textContent =
          `Last sync: ${lastSync}  •  Merged: ${st.nonHoldoutAnswers || 0} train / ${st.holdoutAnswers || 0} holdout  •  ` +
          `Active: ${st.activeAdapterVersion || "none"}  •  Backup: ${st.backupAdapterVersion || "none"}`;
        syncBtn.disabled = Boolean(st.running || isBusy);
        trainBtn.disabled = Boolean(st.running || isBusy);
        forceBtn.disabled = Boolean(st.running || isBusy);
        if (st.running) {
          syncPollTimer = setTimeout(loadStatus, 4000);
        } else if (st.state === "error") {
          setBanner(false, String(st.message || "Sync failed."));
        } else if (
          statusMsg &&
          (statusMsg.startsWith("Sync started") || statusMsg.startsWith("Private Kaggle T4 training triggered"))
        ) {
          statusMsg = null;
          errorMsg = null;
          bannerBox.replaceChildren();
        }
      } catch (_) {
        if (ep !== lockEpoch || mySeq !== statusSeq || screen !== "sync") return;
        syncStatePill.textContent = "OFFLINE";
        syncMetaText.textContent = "Open the URL printed by python web/serve_secure.py for auto-sync & training.";
        syncDetails.textContent = "Manual offline export/import below always works.";
      }
    };

    const setActionDisabled = (disabled) => {
      syncBtn.disabled = disabled;
      trainBtn.disabled = disabled;
      forceBtn.disabled = disabled;
    };

    const uploadWebOutboxIfPassword = async (pw, ep) => {
      if (!pw) return true;
      const v = currentVault();
      const blobBytes = await window.MichaelCrypto.exportPersonaEnvelope(
        state.activePersonaId,
        v.responses,
        v.dpoPairs,
        pw
      );
      if (ep !== lockEpoch) return false;
      const tag = await computePersonaTagHex(state.activePersonaId);
      if (ep !== lockEpoch) return false;
      const token = await ensureCsrfToken();
      if (ep !== lockEpoch) return false;
      const up = await fetch("./api/upload-web-outbox", {
        method: "POST",
        credentials: "same-origin",
        redirect: "error",
        referrerPolicy: "no-referrer",
        headers: {
          "Content-Type": "application/octet-stream",
          "X-Michael-Launch": launchToken,
          "X-Michael-Token": token,
          "X-Persona-Tag": tag,
        },
        body: blobBytes,
      });
      if (ep !== lockEpoch) return false;
      if (up.status === 403) csrfToken = null;
      if (!up.ok) {
        const err = await up.json().catch(() => ({}));
        throw new Error(err.error || `Outbox upload failed (HTTP ${up.status}).`);
      }
      return true;
    };

    const triggerSync = async () => {
      if (isBusy) return;
      isBusy = true;
      setActionDisabled(true);
      const pw = autoPw.value;
      autoPw.value = "";
      const ep = lockEpoch;
      try {
        const ok = await uploadWebOutboxIfPassword(pw, ep);
        if (!ok || ep !== lockEpoch) return;
        const token = await ensureCsrfToken();
        if (ep !== lockEpoch) return;
        const res = await fetch("./api/sync", {
          method: "POST",
          credentials: "same-origin",
          redirect: "error",
          referrerPolicy: "no-referrer",
          headers: {
            "Content-Type": "application/json",
            "X-Michael-Launch": launchToken,
            "X-Michael-Token": token,
          },
          body: "{}",
        });
        if (ep !== lockEpoch) return;
        if (res.status === 403) csrfToken = null;
        const body = await res.json().catch(() => ({}));
        if (!res.ok) throw new Error(body.error || `Sync failed (HTTP ${res.status}).`);
        setBanner(true, "Sync started — pulling Drive outboxes & checking verified adapter...");
        loadStatus();
      } catch (err) {
        if (ep !== lockEpoch) return;
        setBanner(false, err && err.message ? err.message : "Sync failed.");
        setActionDisabled(false);
      } finally {
        if (ep === lockEpoch) isBusy = false;
      }
    };

    const triggerTrain = async (force) => {
      if (isBusy) return;
      isBusy = true;
      setActionDisabled(true);
      const pw = autoPw.value;
      autoPw.value = "";
      const ep = lockEpoch;
      try {
        const ok = await uploadWebOutboxIfPassword(pw, ep);
        if (!ok || ep !== lockEpoch) return;
        const token = await ensureCsrfToken();
        if (ep !== lockEpoch) return;
        const res = await fetch("./api/train", {
          method: "POST",
          credentials: "same-origin",
          redirect: "error",
          referrerPolicy: "no-referrer",
          headers: {
            "Content-Type": "application/json",
            "X-Michael-Launch": launchToken,
            "X-Michael-Token": token,
          },
          body: JSON.stringify({ force: Boolean(force) }),
        });
        if (ep !== lockEpoch) return;
        if (res.status === 403) csrfToken = null;
        const body = await res.json().catch(() => ({}));
        if (!res.ok) throw new Error(body.error || `Train trigger failed (HTTP ${res.status}).`);
        setBanner(true, "Private Kaggle T4 training triggered — status will refresh automatically.");
        loadStatus();
      } catch (err) {
        if (ep !== lockEpoch) return;
        setBanner(false, err && err.message ? err.message : "Train trigger failed.");
        setActionDisabled(false);
      } finally {
        if (ep === lockEpoch) isBusy = false;
      }
    };

    syncBtn.addEventListener("click", triggerSync);
    trainBtn.addEventListener("click", () => triggerTrain(false));
    forceBtn.addEventListener("click", () => triggerTrain(true));

    const doExport = async () => {
      if (isBusy) return;
      isBusy = true;
      const pw = expPw.value;
      expPw.value = "";
      const ep = lockEpoch;
      try {
        const v = currentVault();
        const blobBytes = await window.MichaelCrypto.exportPersonaEnvelope(
          state.activePersonaId,
          v.responses,
          v.dpoPairs,
          pw
        );
        if (ep !== lockEpoch) return;
        const blob = new Blob([blobBytes], { type: "application/octet-stream" });
        const url = URL.createObjectURL(blob);
        const a = el("a", { href: url, download: `michael_export_${randomHex(4)}.jsonl.enc` });
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
        errorMsg = null;
        statusMsg = "Exported encrypted .jsonl.enc — safe for Google Drive & Colab.";
      } catch (err) {
        if (ep !== lockEpoch) return;
        errorMsg = err && err.message ? err.message : "Export failed.";
      } finally {
        if (ep === lockEpoch) isBusy = false;
      }
      if (ep === lockEpoch) render();
    };

    const doImport = async () => {
      if (isBusy) return;
      const pw = impPw.value;
      impPw.value = "";
      const file = fileIn.files && fileIn.files[0];
      if (!file) {
        errorMsg = "Choose an encrypted .jsonl.enc file first.";
        render();
        return;
      }
      if (file.size > 20 * 1024 * 1024) {
        errorMsg = "File exceeds 20 MB limit.";
        render();
        return;
      }
      isBusy = true;
      const ep = lockEpoch;
      try {
        const buf = new Uint8Array(await file.arrayBuffer());
        const imported = await window.MichaelCrypto.importPersonaEnvelope(
          buf,
          pw,
          state.activePersonaId,
          window.MichaelPrompts.isHoldoutPrompt
        );
        if (ep !== lockEpoch) return;
        const v = currentVault();
        const seenAns = new Set(v.responses.map((r) => r.id));
        const seenDpo = new Set(v.dpoPairs.map((d) => d.id));
        const newAns = imported.responses.filter((r) => {
          if (seenAns.has(r.id)) return false;
          seenAns.add(r.id);
          return true;
        });
        const newDpo = imported.dpoPairs.filter((d) => {
          if (seenDpo.has(d.id)) return false;
          seenDpo.add(d.id);
          return true;
        });
        if (v.responses.length + newAns.length + v.dpoPairs.length + newDpo.length > MAX_RECORDS) {
          throw new Error("Import would exceed safe vault record limit.");
        }
        v.responses.push(...newAns);
        v.dpoPairs.push(...newDpo);
        await persist();
        if (ep !== lockEpoch) return;
        errorMsg = null;
        statusMsg = `Imported ${newAns.length} answers and ${newDpo.length} DPO pairs.`;
      } catch (err) {
        if (ep !== lockEpoch) return;
        errorMsg = err && err.message ? err.message : "Import failed.";
      } finally {
        if (ep === lockEpoch) isBusy = false;
      }
      if (ep === lockEpoch) render();
    };

    mount(
      el("div", { class: "stack" }, [
        el("div", { class: "row-between" }, [
          el("div", {}, [
            el("span", { class: "tag", text: "Encrypted Sync" }),
            el("h2", { text: "Auto-Sync & Train" }),
          ]),
          el("span", { class: "pill-indigo", text: "MCL1 / MCA1" }),
        ]),
        bannerBox,
        el("div", { class: "card stack" }, [
          el("div", { class: "row-between" }, [
            el("h2", { text: "Drive + Kaggle T4" }),
            syncStatePill,
          ]),
          syncMetaText,
          syncDetails,
          autoPw,
          el("div", { class: "row" }, [syncBtn, trainBtn]),
          el("div", { class: "row-between" }, [
            forceBtn,
            el("button", { class: "btn-ghost", text: "Refresh Status", onclick: loadStatus }),
          ]),
        ]),
        el("div", { class: "card stack" }, [
          el("h2", { text: "Manual Export (Offline)" }),
          el("div", { class: "muted", text: "Opaque filename. AES-256-GCM ciphertext." }),
          expPw,
          el("button", { class: "btn-primary", text: "Download .jsonl.enc", onclick: doExport }),
        ]),
        el("div", { class: "card stack" }, [
          el("h2", { text: "Manual Import" }),
          el("div", { class: "muted", text: `Strictly checks meta.personaId === '${state.activePersonaId}'.` }),
          fileIn,
          impPw,
          el("button", { text: "Decrypt & Merge", onclick: doImport }),
        ]),
      ])
    );

    loadStatus();
  }

  function renderPersonas() {
    const nameIn = el("input", { placeholder: "Display name (e.g. Work Me)", maxlength: "40", autocomplete: "off" });
    const slugIn = el("input", { placeholder: "Optional ID (e.g. work-me)", maxlength: "32", autocomplete: "off" });

    const create = async () => {
      const name = nameIn.value.trim().slice(0, 40);
      if (!name) {
        errorMsg = "Enter a display name first.";
        render();
        return;
      }
      const id = normalizePersonaId(slugIn.value || name);
      if (state.personas.some((p) => p.personaId === id)) {
        errorMsg = `Persona '${id}' already exists.`;
        render();
        return;
      }
      if (state.personas.length >= 20) {
        errorMsg = "Persona limit reached (20).";
        render();
        return;
      }
      const ep = lockEpoch;
      state.personas.push({ personaId: id, displayName: name });
      state.vaults[id] = { responses: [], dpoPairs: [], skippedIds: [] };
      switchActivePersona(id);
      await persist();
      if (ep !== lockEpoch) return;
      errorMsg = null;
      statusMsg = `Created persona '${name}' (${id}).`;
      render();
    };

    mount(
      el("div", { class: "stack" }, [
        el("div", { class: "row-between" }, [
          el("div", {}, [
            el("span", { class: "tag", text: "Multiple Copies" }),
            el("h2", { text: "Personas" }),
          ]),
          el("span", { class: "pill-indigo", text: `${state.personas.length}` }),
        ]),
        ...renderBanners(),
        el("div", { class: "card stack" }, [
          ...state.personas.map((p) =>
            el("div", { class: "row-between" }, [
              el("span", { text: `${p.displayName} (${p.personaId})` }),
              el("button", {
                class: p.personaId === state.activePersonaId ? "btn-primary" : "",
                text: p.personaId === state.activePersonaId ? "Active" : "Switch",
                onclick: async () => {
                  const ep = lockEpoch;
                  switchActivePersona(p.personaId);
                  await persist();
                  if (ep === lockEpoch) render();
                },
              }),
            ])
          ),
        ]),
        el("div", { class: "card stack" }, [
          el("h2", { text: "Create New Copy" }),
          nameIn,
          slugIn,
          el("button", { class: "btn-primary", text: "Create Persona", onclick: create }),
        ]),
      ])
    );
  }

  function go(next) {
    if (checkAutoLockExpired()) return;
    if (syncPollTimer) {
      clearTimeout(syncPollTimer);
      syncPollTimer = null;
    }
    screen = next;
    statusMsg = null;
    errorMsg = null;
    touchActivity();
    render();
  }

  function render() {
    if (!sessionKey || !state) {
      renderLockScreen();
      return;
    }
    if (screen === "home") renderHome();
    else if (screen === "deck") renderDeck();
    else if (screen === "dpo") renderDpo();
    else if (screen === "chat") renderChat();
    else if (screen === "sync") renderSync();
    else if (screen === "personas") renderPersonas();
  }

  document.addEventListener("visibilitychange", () => {
    if (!sessionKey) return;
    if (document.hidden) {
      hiddenAtMs = Date.now();
      if (lockTimer) clearTimeout(lockTimer);
      lockTimer = setTimeout(lockVault, HIDDEN_LOCK_MS);
    } else {
      if (checkAutoLockExpired()) return;
      hiddenAtMs = 0;
      touchActivity();
    }
  });

  window.addEventListener("pagehide", () => {
    if (sessionKey) lockVault();
  });

  window.addEventListener("focus", () => {
    if (sessionKey) checkAutoLockExpired();
  });

  ["pointerdown", "keydown"].forEach((evt) => {
    document.addEventListener(evt, () => {
      if (sessionKey) touchActivity();
    });
  });

  if ("serviceWorker" in navigator) {
    window.addEventListener("load", () => {
      navigator.serviceWorker.register("./sw.js").catch(() => {});
    });
  }

  render();
})();
