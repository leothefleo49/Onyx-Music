/* Onyx Web service worker: app-shell cache, never caches Hub API or audio blobs. */
const CACHE = 'onyx-web-v3';
const SHELL = [
  '/app/',
  '/app/index.html',
  '/app/app.css',
  '/app/app.js',
  '/app/manifest.webmanifest',
  '/app/icon-192.png',
  '/app/icon-512.png'
];

self.addEventListener('install', (event) => {
  event.waitUntil(
    caches.open(CACHE).then((cache) => cache.addAll(SHELL)).then(() => self.skipWaiting())
  );
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(keys.filter((k) => k.startsWith('onyx-web-') && k !== CACHE).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener('fetch', (event) => {
  const req = event.request;
  if (req.method !== 'GET') return;
  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;
  // Hub API, auth, SSE, diagnostics and audio blobs always go straight to the network.
  if (!url.pathname.startsWith('/app/')) return;
  if (url.pathname.endsWith('/sw.js')) return;

  // Network-first for the app shell: a Hub update is visible on the next load
  // instead of being masked by a stale cache-first app.js/index.html forever.
  // Offline still falls back to the cached shell.
  event.respondWith(
    fetch(req).then((resp) => {
      if (resp && resp.ok) {
        const copy = resp.clone();
        caches.open(CACHE).then((cache) => cache.put(req, copy)).catch(() => {});
      }
      return resp;
    }).catch(() =>
      caches.match(req, { ignoreSearch: true }).then((cached) => cached || caches.match('/app/'))
    )
  );
});
