// Offline static-shell service worker (allowlisted paths only, network-first with offline fallback).
// Never caches API calls, vault blobs, query-string URLs, or non-basic responses.
const CACHE_NAME = "michael-pwa-shell-v6";
const SHELL_ASSETS = [
  "./",
  "./index.html",
  "./styles.css",
  "./crypto.js",
  "./prompts.js",
  "./app.js",
  "./manifest.webmanifest",
  "./assets/icon.svg",
  "./assets/icon_maskable.svg",
  "./assets/art_mirror_hero.svg",
  "./assets/art_clone_orbs.svg",
];

const ALLOWED_PATHS = new Set(
  SHELL_ASSETS.map((p) => new URL(p, self.location.href).pathname)
);

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches.open(CACHE_NAME).then((cache) => cache.addAll(SHELL_ASSETS))
  );
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys().then((keys) =>
      Promise.all(keys.filter((k) => k !== CACHE_NAME).map((k) => caches.delete(k)))
    )
  );
  self.clients.claim();
});

self.addEventListener("fetch", (event) => {
  const req = event.request;
  if (req.method !== "GET" || req.headers.has("Authorization")) return;
  const url = new URL(req.url);
  if (url.origin !== self.location.origin || url.search !== "") return;
  if (url.pathname.startsWith("/api/")) return;
  if (!ALLOWED_PATHS.has(url.pathname)) return;
  event.respondWith(
    caches.open(CACHE_NAME).then(async (cache) => {
      try {
        const res = await fetch(req);
        const cc = res.headers.get("Cache-Control") || "";
        if (res && res.ok && res.type === "basic" && !/no-store/i.test(cc)) {
          cache.put(req, res.clone());
        }
        return res;
      } catch (_) {
        const cached = await cache.match(req);
        if (cached) return cached;
        throw _;
      }
    })
  );
});
