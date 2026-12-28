/* Onyx Web — library sync, browser playback and Jam for any device. */
(function () {
  'use strict';

  // ---------------------------------------------------------------------------
  // Constants & tiny helpers
  // ---------------------------------------------------------------------------
  var JAM_WS = 'wss://jam.clashgram.org/ws';
  var SESSION_KEY = 'onyx_web_session_v1';
  var VOLUME_KEY = 'onyx_web_volume';
  var JAM_NAME_KEY = 'onyx_jam_name';
  var TRACK_PAGE = 200;
  var DOWNLOAD_PAGE = 300;

  function $(id) { return document.getElementById(id); }
  function on(el, ev, fn, opts) { if (el) el.addEventListener(ev, fn, opts); }
  function el(tag, cls, text) {
    var n = document.createElement(tag);
    if (cls) n.className = cls;
    if (text !== undefined && text !== null) n.textContent = String(text);
    return n;
  }
  function clear(node) { while (node && node.firstChild) node.removeChild(node.firstChild); }
  function fmtTime(ms) {
    if (!isFinite(ms) || ms < 0) ms = 0;
    var total = Math.floor(ms / 1000), m = Math.floor(total / 60), h = Math.floor(m / 60), s = total % 60;
    if (h > 0) return h + ':' + String(m % 60).padStart(2, '0') + ':' + String(s).padStart(2, '0');
    return m + ':' + String(s).padStart(2, '0');
  }
  function fmtBytes(n) {
    n = Number(n) || 0;
    if (n >= 1 << 30) return (n / (1 << 30)).toFixed(1) + ' GB';
    if (n >= 1 << 20) return (n / (1 << 20)).toFixed(1) + ' MB';
    if (n >= 1 << 10) return Math.round(n / (1 << 10)) + ' KB';
    return n + ' B';
  }
  function timeAgo(ms) {
    if (!ms) return 'never';
    var diff = Date.now() - ms;
    if (diff < 45000) return 'just now';
    var m = Math.round(diff / 60000);
    if (m < 60) return m + 'm ago';
    var h = Math.round(m / 60);
    if (h < 24) return h + 'h ago';
    var d = Math.round(h / 24);
    return d + 'd ago';
  }
  function normText(s) {
    return String(s || '').toLowerCase().normalize('NFKD').replace(/[\u0300-\u036f]/g, '')
      .replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
  }
  function hashHue(s) {
    var h = 0, str = String(s || 'onyx');
    for (var i = 0; i < str.length; i++) h = (h * 31 + str.charCodeAt(i)) % 360;
    return h;
  }
  function isYouTubeId(id) { return /^[A-Za-z0-9_-]{11}$/.test(String(id || '')); }
  function extractVideoId(value) {
    if (!value) return '';
    var s = String(value).trim();
    if (isYouTubeId(s)) return s;
    var m = s.match(/[?&]v=([A-Za-z0-9_-]{11})/) || s.match(/youtu\.be\/([A-Za-z0-9_-]{11})/) ||
      s.match(/\/(?:embed|shorts|live)\/([A-Za-z0-9_-]{11})/);
    return m ? m[1] : '';
  }
  var toastTimer = null;
  function toast(msg) {
    var t = $('toast');
    if (!t) return;
    t.textContent = msg;
    t.classList.add('show');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { t.classList.remove('show'); }, 3000);
  }

  // ---------------------------------------------------------------------------
  // IndexedDB snapshot cache
  // ---------------------------------------------------------------------------
  var idb = {
    db: null,
    open: function () {
      return new Promise(function (resolve) {
        try {
          var req = indexedDB.open('onyx-web', 1);
          req.onupgradeneeded = function () { req.result.createObjectStore('kv'); };
          req.onsuccess = function () { idb.db = req.result; resolve(); };
          req.onerror = function () { resolve(); };
        } catch (e) { resolve(); }
      });
    },
    get: function (key) {
      return new Promise(function (resolve) {
        if (!idb.db) { resolve(null); return; }
        try {
          var r = idb.db.transaction('kv', 'readonly').objectStore('kv').get(key);
          r.onsuccess = function () { resolve(r.result === undefined ? null : r.result); };
          r.onerror = function () { resolve(null); };
        } catch (e) { resolve(null); }
      });
    },
    set: function (key, val) {
      return new Promise(function (resolve) {
        if (!idb.db) { resolve(); return; }
        try {
          var tx = idb.db.transaction('kv', 'readwrite');
          tx.objectStore('kv').put(val, key);
          tx.oncomplete = function () { resolve(); };
          tx.onerror = function () { resolve(); };
        } catch (e) { resolve(); }
      });
    },
    del: function (key) {
      return new Promise(function (resolve) {
        if (!idb.db) { resolve(); return; }
        try {
          var tx = idb.db.transaction('kv', 'readwrite');
          tx.objectStore('kv').delete(key);
          tx.oncomplete = function () { resolve(); };
          tx.onerror = function () { resolve(); };
        } catch (e) { resolve(); }
      });
    }
  };

  // ---------------------------------------------------------------------------
  // Application state
  // ---------------------------------------------------------------------------
  var state = {
    session: null,
    cursor: 0,
    hydrated: false,
    docs: { playlist: {}, download: {}, stat: {}, setting: {} },
    playlists: [],
    downloads: [],
    dlIndex: {},
    selectedPlaylistId: null,
    selectedPlaylist: null,
    trackFilter: '',
    trackLimit: TRACK_PAGE,
    downloadLimit: DOWNLOAD_PAGE,
    playlistFilter: '',
    syncStatus: 'ok',
    lastSyncAt: 0,
    syncing: false,
    pendingSync: false,
    devices: null,
    account: null,
    device: null,
    volume: 0.8,
    muted: false,
    currentView: 'library',
    deferredInstall: null
  };

  var audio = null;

  // ---------------------------------------------------------------------------
  // Device & auth helpers
  // ---------------------------------------------------------------------------
  function detectPlatform() {
    var ua = navigator.userAgent || '';
    if (/iPad|iPhone|iPod/.test(ua) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)) return 'ios';
    if (/Android/i.test(ua)) return 'android';
    if (/Windows/i.test(ua)) return 'windows';
    if (/Mac/i.test(ua)) return 'macos';
    if (/CrOS/i.test(ua)) return 'chromeos';
    return 'linux';
  }
  function defaultDeviceName() {
    var ua = navigator.userAgent || '';
    var browser = 'Browser';
    if (/Edg\//.test(ua)) browser = 'Edge';
    else if (/OPR\//.test(ua)) browser = 'Opera';
    else if (/Firefox\//.test(ua)) browser = 'Firefox';
    else if (/Chrome\//.test(ua)) browser = 'Chrome';
    else if (/Safari\//.test(ua)) browser = 'Safari';
    var p = detectPlatform();
    var dev = p === 'ios' ? (/iPad/.test(ua) ? 'iPad' : 'iPhone') : p === 'android' ? 'Android' : p === 'windows' ? 'Windows' : p === 'macos' ? 'Mac' : p === 'chromeos' ? 'Chromebook' : 'Linux';
    return dev + ' \u00b7 ' + browser;
  }
  function authHeaders(extra) {
    var h = {};
    if (extra) Object.keys(extra).forEach(function (k) { h[k] = extra[k]; });
    if (state.session && state.session.token) h.Authorization = 'Bearer ' + state.session.token;
    return h;
  }
  function api(path, opts) {
    opts = opts || {};
    var headers = opts.noAuth ? Object.assign({}, opts.headers || {}) : authHeaders(opts.headers);
    var body = opts.body;
    if (body && typeof body !== 'string') {
      headers['Content-Type'] = 'application/json';
      body = JSON.stringify(body);
    }
    var init = { method: opts.method || (body ? 'POST' : 'GET'), headers: headers, body: body, cache: 'no-store' };
    return fetch(path, init).catch(function () {
      var e = new Error('Network error');
      e.network = true;
      throw e;
    }).then(function (res) {
      return res.text().then(function (text) {
        var data = null;
        if (text) { try { data = JSON.parse(text); } catch (e) { data = null; } }
        if (!res.ok) {
          var err = new Error((data && data.error) || ('Request failed (' + res.status + ')'));
          err.status = res.status;
          throw err;
        }
        return data || {};
      });
    });
  }
  function readStoredSession() {
    try {
      var raw = localStorage.getItem(SESSION_KEY);
      if (!raw) return null;
      var s = JSON.parse(raw);
      if (!s || !s.token || !s.account) return null;
      return s;
    } catch (e) { return null; }
  }
  function storeSession() {
    try {
      if (state.session) localStorage.setItem(SESSION_KEY, JSON.stringify({
        token: state.session.token, account: state.session.account,
        device: state.session.device, server: state.session.server || null,
        platform: state.session.platform || detectPlatform()
      }));
      else localStorage.removeItem(SESSION_KEY);
    } catch (e) {}
  }

  // ---------------------------------------------------------------------------
  // Library data
  // ---------------------------------------------------------------------------
  function newDocs() { return { playlist: {}, download: {}, stat: {}, setting: {} }; }

  function trackFromRaw(raw) {
    if (!raw || typeof raw !== 'object') return null;
    var title = String(raw.name || raw.title || 'Unknown track').trim() || 'Unknown track';
    var artist = String(raw.artist || raw.albumArtist || 'Unknown artist').trim() || 'Unknown artist';
    var url = typeof raw.url === 'string' ? raw.url : '';
    var vid = extractVideoId(raw.videoId || raw.video_id || raw.ytVideoId || raw.youtubeId || url);
    return {
      title: title, artist: artist, album: String(raw.album || ''),
      durationMs: Number(raw.durationMs || raw.duration_ms || 0) || 0,
      artwork: String(raw.image || raw.artworkUrl || raw.artwork_url || raw.thumbnail || ''),
      videoId: vid, rawUrl: url, blobSha: '', key: normText(title) + '|' + normText(artist)
    };
  }
  function normalizePlaylist(id, entry) {
    var p = (entry && entry.payload && typeof entry.payload === 'object') ? entry.payload : {};
    var rawTracks = p.tracksJson;
    if (typeof rawTracks === 'string') { try { rawTracks = JSON.parse(rawTracks); } catch (e) { rawTracks = []; } }
    if (!Array.isArray(rawTracks)) rawTracks = [];
    var tracks = [];
    for (var i = 0; i < rawTracks.length; i++) {
      var t = trackFromRaw(rawTracks[i]);
      if (t) tracks.push(t);
    }
    return {
      id: String(p.id || id), title: String(p.title || 'Untitled playlist'),
      subtitle: String(p.subtitle || ''), mode: String(p.mode || 'custom'),
      isPinned: !!p.isPinned,
      customCoverUri: typeof p.customCoverUri === 'string' && /^https?:\/\//i.test(p.customCoverUri) ? p.customCoverUri : '',
      createdAtMillis: Number(p.createdAtMillis || 0) || 0, updatedAt: (entry && entry.updatedAt) || 0, tracks: tracks
    };
  }
  function normalizeDownload(id, entry) {
    var p = (entry && entry.payload && typeof entry.payload === 'object') ? entry.payload : {};
    return {
      id: String(id), key: String(p.trackKey || id), title: String(p.title || 'Unknown track'),
      artist: String(p.artist || 'Unknown artist'), album: String(p.album || ''),
      artwork: String(p.artworkUrl || ''), blobSha: String(p.blobSha || ''),
      filename: String(p.filename || ''), formatBadge: String(p.formatBadge || ''),
      durationMs: Number(p.durationMs || 0) || 0, bitrateKbps: Number(p.bitrateKbps || 0) || 0,
      isLossless: !!p.isLossless, downloadedAt: Number(p.downloadedAtMillis || 0) || 0,
      syncedLyrics: String(p.syncedLyrics || ''), plainLyrics: String(p.plainLyrics || '')
    };
  }
  function rebuildLibrary() {
    // Playlists
    var all = [];
    Object.keys(state.docs.playlist).forEach(function (id) { all.push(normalizePlaylist(id, state.docs.playlist[id])); });
    var liked = null, others = [];
    for (var i = 0; i < all.length; i++) {
      var p = all[i];
      if (p.mode === 'liked') {
        // Multiple devices may push empty liked snapshots; keep the richest one.
        if (!liked || p.tracks.length > liked.tracks.length) liked = p;
      } else others.push(p);
    }
    others.sort(function (a, b) {
      if (a.isPinned !== b.isPinned) return a.isPinned ? -1 : 1;
      if (b.updatedAt !== a.updatedAt) return b.updatedAt - a.updatedAt;
      return a.title.localeCompare(b.title);
    });
    state.playlists = liked ? [liked].concat(others) : others;

    // Downloads
    var dls = [], idx = {};
    Object.keys(state.docs.download).forEach(function (id) {
      var d = normalizeDownload(id, state.docs.download[id]);
      if (!/^[a-f0-9]{64}$/i.test(d.blobSha)) return;
      dls.push(d);
      var nt = normText(d.title), na = normText(d.artist);
      if (nt && na) idx[nt + '|' + na] = d;
    });
    dls.sort(function (a, b) { return b.downloadedAt - a.downloadedAt; });
    state.downloads = dls;
    state.dlIndex = idx;

    // Selected playlist still exists?
    if (state.selectedPlaylistId) {
      var found = null;
      for (var k = 0; k < state.playlists.length; k++) if (state.playlists[k].id === state.selectedPlaylistId) { found = state.playlists[k]; break; }
      state.selectedPlaylist = found;
      if (!found) state.selectedPlaylistId = null;
    }
  }
  function findDownload(title, artist, durationMs) {
    var nt = normText(title), na = normText(artist);
    if (!nt || !na) return null;
    var d = state.dlIndex[nt + '|' + na];
    // A matching title alone can select a radio edit or remix of the same song.
    if (!d) return null;
    if (durationMs > 5000 && d.durationMs > 5000 &&
        Math.abs(durationMs - d.durationMs) > Math.max(2500, durationMs * 0.025)) return null;
    return d;
  }
  function enrichTrack(t) {
    if (!t || t.blobSha) return t;
    var d = findDownload(t.title, t.artist, t.durationMs);
    if (!d) return t;
    return {
      title: t.title, artist: t.artist, album: t.album || d.album || '', durationMs: t.durationMs || d.durationMs || 0,
      artwork: t.artwork || d.artwork || '', videoId: t.videoId || '', rawUrl: t.rawUrl || '', blobSha: d.blobSha, key: t.key,
      syncedLyrics: d.syncedLyrics, plainLyrics: d.plainLyrics
    };
  }
  function isPlayable(t) { return !!(t && (t.blobSha || t.videoId)); }
  function trackArtwork(t) {
    if (!t) return '';
    if (t.artwork) return t.artwork;
    if (t.videoId) return 'https://i.ytimg.com/vi/' + t.videoId + '/mqdefault.jpg';
    return '';
  }
  function downloadToTrack(d) {
    return {
      title: d.title, artist: d.artist, album: d.album || '', durationMs: d.durationMs || 0,
      artwork: d.artwork || '', videoId: '', rawUrl: '', blobSha: d.blobSha,
      syncedLyrics: d.syncedLyrics, plainLyrics: d.plainLyrics,
      key: normText(d.title) + '|' + normText(d.artist)
    };
  }

  function applyDocs(changes) {
    if (!Array.isArray(changes)) return false;
    var touched = false;
    for (var i = 0; i < changes.length; i++) {
      var d = changes[i];
      if (!d || !d.collection || !d.id) continue;
      if (!state.docs[d.collection]) continue;
      var payload = d.payload;
      if (typeof payload === 'string') { try { payload = JSON.parse(payload); } catch (e) { payload = null; } }
      if (d.deleted) {
        if (state.docs[d.collection][d.id] !== undefined) { delete state.docs[d.collection][d.id]; touched = true; }
      } else {
        state.docs[d.collection][d.id] = { updatedAt: d.updatedAt || 0, payload: payload };
        touched = true;
      }
    }
    return touched;
  }

  var snapshotTimer = null;
  function saveSnapshotSoon() {
    clearTimeout(snapshotTimer);
    snapshotTimer = setTimeout(saveSnapshot, 400);
  }
  function saveSnapshot() {
    if (!state.session || !state.hydrated) return Promise.resolve();
    return idb.set('snapshot', {
      accountId: state.session.account.id, cursor: state.cursor,
      lastSyncAt: state.lastSyncAt, docs: state.docs
    });
  }
  function loadSnapshot() {
    if (!state.session) return Promise.resolve();
    return idb.get('snapshot').then(function (snap) {
      if (!snap || snap.accountId !== state.session.account.id) return;
      var docs = newDocs();
      if (snap.docs) {
        Object.keys(docs).forEach(function (c) { if (snap.docs[c] && typeof snap.docs[c] === 'object') docs[c] = snap.docs[c]; });
      }
      state.docs = docs;
      state.cursor = Number(snap.cursor) || 0;
      state.lastSyncAt = Number(snap.lastSyncAt) || 0;
      state.hydrated = true;
    });
  }

  // ---------------------------------------------------------------------------
  // Sync engine
  // ---------------------------------------------------------------------------
  var syncTimer = null;
  var sse = null;
  function scheduleSync(delay) {
    clearTimeout(syncTimer);
    syncTimer = setTimeout(function () { syncLibrary(false); }, delay || 500);
  }
  function setSyncStatus(status, detail) {
    state.syncStatus = status;
    var pill = $('sync-pill');
    if (!pill) return;
    pill.classList.remove('syncing', 'error', 'offline');
    if (status === 'syncing') pill.classList.add('syncing');
    if (status === 'error' || status === 'offline') pill.classList.add(status === 'offline' ? 'offline' : 'error');
    var text = $('sync-text');
    if (text) text.textContent = detail || (status === 'syncing' ? 'Syncing\u2026' : status === 'ok' ? 'Synced' : status === 'offline' ? 'Offline' : 'Sync error');
    pill.title = state.lastSyncAt ? 'Last synced ' + timeAgo(state.lastSyncAt) : 'Not synced yet';
  }
  function syncLibrary(full) {
    if (!state.session) return Promise.resolve();
    if (state.syncing) { state.pendingSync = true; return Promise.resolve(); }
    state.syncing = true;
    setSyncStatus('syncing');
    if (full) { state.docs = newDocs(); state.cursor = 0; state.hydrated = false; }
    var since = state.cursor || 0;
    var guard = 0;
    function step() {
      return api('/api/v1/sync/changes?since=' + encodeURIComponent(since) + '&limit=1000').then(function (res) {
        applyDocs(res.changes || []);
        since = Number(res.cursor) || since;
        guard++;
        if (res.hasMore && guard < 100) return step();
        return null;
      });
    }
    return step().then(function () {
      state.cursor = since;
      state.lastSyncAt = Date.now();
      state.hydrated = true;
      state.syncing = false;
      setSyncStatus('ok');
      rebuildLibrary();
      saveSnapshotSoon();
      renderAfterSync();
      if (state.pendingSync) { state.pendingSync = false; scheduleSync(600); }
    }).catch(function (err) {
      state.syncing = false;
      if (err && err.status === 401) { signOut('Your session expired. Sign in again.'); return; }
      setSyncStatus(err && err.network ? 'offline' : 'error');
      var pending = state.pendingSync; state.pendingSync = false;
      if (pending) scheduleSync(3000);
    });
  }
  function startEvents() {
    stopEvents();
    if (!state.session || typeof EventSource === 'undefined') return;
    try {
      sse = new EventSource('/api/v1/events?token=' + encodeURIComponent(state.session.token));
      sse.addEventListener('change', function () { scheduleSync(500); });
      sse.addEventListener('hello', function () { scheduleSync(400); });
      sse.onerror = function () { /* EventSource retries automatically; polling is the safety net. */ };
    } catch (e) { sse = null; }
  }
  function stopEvents() {
    if (sse) { try { sse.close(); } catch (e) {} sse = null; }
  }
  function validateSession() {
    if (!state.session) return Promise.resolve();
    return api('/api/v1/me').then(function (me) {
      state.account = me.account || state.session.account;
      state.device = me.device || state.session.device;
      state.devices = me.devices || [];
      if (state.session) {
        state.session.account = state.account;
        state.session.device = state.device;
        storeSession();
      }
      if (state.account && state.account.displayName) {
        var jn = $('jam-name');
        if (jn && !jn.value) jn.value = state.account.displayName;
      }
      return syncLibrary(!state.hydrated);
    }).catch(function (err) {
      if (err && err.status === 401) { signOut('Your session expired. Sign in again.'); return; }
      setSyncStatus(err && err.network ? 'offline' : 'error');
      if (state.hydrated) { rebuildLibrary(); renderAfterSync(); }
    });
  }

  // ---------------------------------------------------------------------------
  // Rendering helpers
  // ---------------------------------------------------------------------------
  function hueGradient(seed) {
    var h = hashHue(seed);
    return 'linear-gradient(135deg, hsl(' + h + ' 42% 32%), hsl(' + ((h + 55) % 360) + ' 48% 16%))';
  }
  function setCover(container, imageUrl, title) {
    if (!container) return;
    clear(container);
    container.style.background = hueGradient(title || 'onyx');
    if (imageUrl) {
      var img = document.createElement('img');
      img.alt = ''; img.loading = 'lazy'; img.src = imageUrl;
      img.onerror = function () { img.remove(); container.textContent = (String(title || '\u266a').trim().charAt(0) || '\u266a').toUpperCase(); };
      container.appendChild(img);
    } else {
      container.textContent = (String(title || '\u266a').trim().charAt(0) || '\u266a').toUpperCase();
    }
  }
  function makeArt(url, title, cls) {
    var wrap = el('div', cls || 't-art ph');
    if (url) {
      var img = document.createElement('img');
      img.className = cls || 't-art'; img.alt = ''; img.loading = 'lazy'; img.src = url;
      img.onerror = function () { var ph = el('div', 't-art ph', '\u266a'); if (img.parentNode) img.parentNode.replaceChild(ph, img); };
      return img;
    }
    wrap.textContent = '\u266a';
    return wrap;
  }
  function playlistCoverUrl(pl) {
    if (!pl) return '';
    if (pl.customCoverUri) return pl.customCoverUri;
    for (var i = 0; i < Math.min(pl.tracks.length, 6); i++) {
      var a = trackArtwork(pl.tracks[i]);
      if (a && /^https?:\/\//i.test(a)) return a;
    }
    return '';
  }
  function playlistKindLabel(pl) {
    if (!pl) return 'PLAYLIST';
    if (pl.mode === 'liked') return 'LIKED SONGS';
    if (pl.mode === 'local') return 'ON THIS DEVICE';
    if (pl.mode === 'detected') return 'DETECTED SONGS';
    return 'PLAYLIST';
  }
  function playlistCountText(pl) {
    if (!pl) return '';
    if (pl.mode === 'liked') return pl.tracks.length + ' songs';
    if (pl.mode === 'local') return pl.tracks.length + ' files \u00b7 device only';
    return pl.tracks.length + ' songs';
  }

  function renderAuth() {
    var register = state.authMode === 'register';
    $('auth-tab-login').classList.toggle('active', !register);
    $('auth-tab-register').classList.toggle('active', register);
    $('auth-display-field').classList.toggle('hidden', !register);
    $('auth-password').setAttribute('autocomplete', register ? 'new-password' : 'current-password');
    $('auth-submit').textContent = register ? 'Create account' : 'Sign in';
  }
  function showAuthError(msg) {
    var e = $('auth-error');
    if (!msg) { e.classList.add('hidden'); e.textContent = ''; return; }
    e.textContent = msg; e.classList.remove('hidden');
  }

  function renderViews() {
    var authed = !!state.session;
    var view = authed ? state.currentView : 'auth';
    ['auth', 'library', 'downloads', 'jam', 'account'].forEach(function (name) {
      var node = $(name + '-view');
      if (node) node.classList.toggle('hidden', name !== view);
    });
    var tabs = $('tabs');
    if (tabs) tabs.classList.toggle('hidden', !authed);
    var pill = $('sync-pill');
    if (pill) pill.classList.toggle('hidden', !authed);
    Array.prototype.forEach.call(document.querySelectorAll('.tab'), function (t) {
      t.classList.toggle('active', t.getAttribute('data-tab') === view);
    });
    if (view !== 'library') document.body.classList.remove('library-tracks');
    updatePlayerBar();
  }

  function showView(name) {
    if (!state.session) { state.currentView = 'library'; renderViews(); return; }
    if (['library', 'downloads', 'jam', 'account'].indexOf(name) < 0) name = 'library';
    state.currentView = name;
    renderViews();
    if (name === 'library') { renderLibrary(); }
    else if (name === 'downloads') { renderDownloads(); }
    else if (name === 'jam') { renderJamView(); }
    else if (name === 'account') { renderAccount(); refreshMe(); refreshOtherNow(); }
    window.scrollTo(0, 0);
  }
  function renderAfterSync() {
    var view = state.session ? state.currentView : 'auth';
    if (view === 'library') renderLibrary();
    else if (view === 'downloads') renderDownloads();
    else if (view === 'account') renderAccount();
    if (state.session && state.currentView === 'jam') renderJamMeta();
  }

  // ---------- Library view ----------
  function renderLibrary() {
    if (!state.session) return;
    renderPlaylistList();
    renderPlaylistDetail();
    document.body.classList.toggle('library-tracks', !!state.selectedPlaylistId && state.mobileShowTracks !== false);
  }
  function renderPlaylistList() {
    var box = $('playlist-list');
    if (!box) return;
    clear(box);
    var q = (state.playlistFilter || '').trim().toLowerCase();
    var list = state.playlists.filter(function (p) { return !q || p.title.toLowerCase().indexOf(q) >= 0; });
    if (!state.playlists.length) {
      box.appendChild(el('div', 'msg sys', state.hydrated ? 'No playlists have synced yet.' : 'Syncing your library\u2026'));
      return;
    }
    if (!list.length) { box.appendChild(el('div', 'msg sys', 'No playlists match that filter.')); return; }
    list.forEach(function (pl) {
      var btn = el('button', 'pl-item' + (pl.id === state.selectedPlaylistId ? ' active' : ''));
      btn.type = 'button';
      btn.setAttribute('data-id', pl.id);
      var cover = el('div', 'cover');
      setCover(cover, playlistCoverUrl(pl), pl.title);
      btn.appendChild(cover);
      var meta = el('div', 'pl-meta');
      meta.appendChild(el('div', 'pl-title', pl.title));
      meta.appendChild(el('div', 'pl-sub', playlistCountText(pl)));
      btn.appendChild(meta);
      if (pl.mode === 'liked') btn.appendChild(el('span', 'pl-badge', '\u2665'));
      else if (pl.isPinned) btn.appendChild(el('span', 'pl-badge', '\u25c6'));
      box.appendChild(btn);
    });
  }
  function currentPlayingMatches(t) {
    var c = player.current;
    if (!c || jam.active) return false;
    if (t.blobSha && c.blobSha) return t.blobSha === c.blobSha;
    if (t.videoId && c.videoId) return t.videoId === c.videoId;
    return c.title === t.title && c.artist === t.artist;
  }
  function selectPlaylist(id, opts) {
    var found = null;
    for (var i = 0; i < state.playlists.length; i++) if (state.playlists[i].id === id) { found = state.playlists[i]; break; }
    state.selectedPlaylistId = found ? id : null;
    state.selectedPlaylist = found;
    state.mobileShowTracks = true;
    state.trackFilter = '';
    state.trackLimit = TRACK_PAGE;
    var tf = $('track-filter'); if (tf) tf.value = '';
    renderLibrary();
    if (opts && opts.scrollTop) {
      var tp = $('tracks-pane'); if (tp) tp.scrollTop = 0;
    }
    var pane = $('tracks-pane'); if (pane) pane.scrollTop = 0;
  }
  function renderPlaylistDetail() {
    var pl = state.selectedPlaylist;
    var empty = $('playlist-empty'), head = $('playlist-head'), tools = $('track-tools'), list = $('track-list'), more = $('show-more-tracks');
    if (!pl) {
      if (empty) { empty.classList.remove('hidden'); }
      if (head) head.classList.add('hidden');
      if (tools) tools.classList.add('hidden');
      if (list) clear(list);
      if (more) more.classList.add('hidden');
      return;
    }
    if (empty) empty.classList.add('hidden');
    if (head) head.classList.remove('hidden');
    if (tools) tools.classList.remove('hidden');
    setCover($('playlist-cover'), playlistCoverUrl(pl), pl.title);
    $('playlist-kind').textContent = playlistKindLabel(pl);
    $('playlist-title').textContent = pl.title;
    // Count playable in browser
    var playable = 0;
    for (var i = 0; i < pl.tracks.length; i++) if (isPlayable(enrichTrack(pl.tracks[i]))) playable++;
    var sub = pl.tracks.length + ' songs \u00b7 ' + playable + ' playable in browser';
    if (pl.subtitle) sub += ' \u00b7 ' + pl.subtitle;
    $('playlist-sub').textContent = sub;
    $('play-all').disabled = playable === 0;
    $('shuffle-all').disabled = playable === 0;

    var q = (state.trackFilter || '').trim().toLowerCase();
    var indices = [];
    for (var j = 0; j < pl.tracks.length; j++) {
      var t = pl.tracks[j];
      if (!q || (t.title + ' ' + t.artist + ' ' + t.album).toLowerCase().indexOf(q) >= 0) indices.push(j);
    }
    $('track-count').textContent = q ? (indices.length + ' of ' + pl.tracks.length) : (pl.tracks.length + ' songs');

    clear(list);
    var shown = indices.slice(0, state.trackLimit);
    shown.forEach(function (idx, pos) {
      var track = pl.tracks[idx];
      var enr = enrichTrack(track);
      var row = el('div', 'track-row' + (isPlayable(enr) ? '' : ' unplayable') + (currentPlayingMatches(enr) ? ' current' : ''));
      row.setAttribute('role', 'button');
      row.setAttribute('tabindex', '0');
      row.setAttribute('data-idx', String(idx));
      var playing = currentPlayingMatches(enr) && player.playing;
      row.appendChild(el('div', 't-index', playing ? '\u266b' : String(pos + 1)));
      row.appendChild(makeArt(trackArtwork(enr), track.title, 't-art'));
      var main = el('div', 't-main');
      main.appendChild(el('div', 't-title', track.title));
      main.appendChild(el('div', 't-sub', track.artist + (track.album ? ' \u00b7 ' + track.album : '')));
      row.appendChild(main);
      var extra = el('div', 't-extra');
      if (enr.blobSha) extra.appendChild(el('span', 't-badge lossless', 'Hub'));
      else if (!enr.videoId) extra.appendChild(el('span', 't-badge', 'App only'));
      if (track.durationMs > 0) extra.appendChild(el('span', 't-dur', fmtTime(track.durationMs)));
      row.appendChild(extra);
      var add = el('button', 't-add', '+');
      add.type = 'button'; add.title = 'Add to queue'; add.setAttribute('aria-label', 'Add to queue');
      add.setAttribute('data-add', String(idx));
      row.appendChild(add);
      list.appendChild(row);
    });
    if (!shown.length) list.appendChild(el('div', 'msg sys', 'No songs match that filter.'));
    if (more) {
      more.classList.toggle('hidden', indices.length <= state.trackLimit);
      more.textContent = 'Show more (' + Math.max(0, indices.length - state.trackLimit) + ' left)';
    }
  }

  // ---------- Downloads view ----------
  function renderDownloads() {
    if (!state.session) return;
    var box = $('downloads-list');
    if (!box) return;
    clear(box);
    var dls = state.downloads;
    $('downloads-sub').textContent = dls.length
      ? dls.length + ' downloaded tracks on your Hub \u00b7 streamed directly to this browser'
      : 'Tracks downloaded on your other devices show up here.';
    $('play-downloads').disabled = dls.length === 0;
    if (!dls.length) {
      box.appendChild(el('div', 'msg sys', state.hydrated ? 'No downloads have synced from your devices yet.' : 'Syncing your library\u2026'));
      $('show-more-downloads').classList.add('hidden');
      return;
    }
    var shown = dls.slice(0, state.downloadLimit);
    shown.forEach(function (d, i) {
      var track = downloadToTrack(d);
      var row = el('div', 'track-row' + (currentPlayingMatches(track) ? ' current' : ''));
      row.setAttribute('role', 'button'); row.setAttribute('tabindex', '0'); row.setAttribute('data-dl', String(i));
      var playing = currentPlayingMatches(track) && player.playing;
      row.appendChild(el('div', 't-index', playing ? '\u266b' : String(i + 1)));
      row.appendChild(makeArt(d.artwork || trackArtwork(track), d.title, 't-art'));
      var main = el('div', 't-main');
      main.appendChild(el('div', 't-title', d.title));
      main.appendChild(el('div', 't-sub', d.artist + (d.album ? ' \u00b7 ' + d.album : '')));
      row.appendChild(main);
      var extra = el('div', 't-extra');
      if (d.isLossless) extra.appendChild(el('span', 't-badge lossless', 'Lossless'));
      else if (d.formatBadge) extra.appendChild(el('span', 't-badge', d.formatBadge));
      if (d.durationMs > 0) extra.appendChild(el('span', 't-dur', fmtTime(d.durationMs)));
      row.appendChild(extra);
      var add = el('button', 't-add', '+');
      add.type = 'button'; add.title = 'Add to queue'; add.setAttribute('aria-label', 'Add to queue');
      add.setAttribute('data-dl-add', String(i));
      row.appendChild(add);
      box.appendChild(row);
    });
    var more = $('show-more-downloads');
    more.classList.toggle('hidden', dls.length <= state.downloadLimit);
    more.textContent = 'Show more (' + Math.max(0, dls.length - state.downloadLimit) + ' left)';
  }

  // ---------- Account view ----------
  var otherNowCounter = 0;
  function refreshMe() {
    if (!state.session) return Promise.resolve();
    return api('/api/v1/me').then(function (me) {
      state.account = me.account || state.account;
      state.device = me.device || state.device;
      state.devices = me.devices || [];
      if (state.session) { state.session.account = state.account; state.session.device = state.device; storeSession(); }
      if (state.currentView === 'account') renderAccount();
    }).catch(function (err) {
      if (err && err.status === 401) signOut('Your session expired. Sign in again.');
    });
  }
  function deviceIcon(platform) {
    var p = String(platform || '').toLowerCase();
    if (p.indexOf('android') >= 0) return '\ud83d\udcf1';
    if (p.indexOf('ios') >= 0 || p.indexOf('mac') >= 0) return '\ud83d\udcf1';
    if (p.indexOf('windows') >= 0) return '\ud83d\udcbb';
    if (p.indexOf('linux') >= 0) return '\ud83d\udcbb';
    return '\ud83c\udf10';
  }
  function renderAccount() {
    if (!state.session) return;
    var acct = state.account || state.session.account || {};
    var dev = state.device || state.session.device || {};
    var srv = state.session.server || {};
    $('account-sub').textContent = 'Signed in as ' + (acct.displayName || acct.username || 'Onyx user') + ' \u00b7 ' + (state.downloads.length) + ' downloads, ' + (state.playlists.length) + ' playlists in your synced library';
    $('acct-name').textContent = (acct.displayName || acct.username || '\u2014') + (acct.username ? ' (@' + acct.username + ')' : '');
    $('acct-device').textContent = dev.name || defaultDeviceName();
    $('acct-server').textContent = (srv.name || 'Onyx Hub') + (srv.version ? ' ' + srv.version : '');
    $('acct-last-sync').textContent = state.lastSyncAt ? timeAgo(state.lastSyncAt) : 'not yet';
    var liked = state.playlists.filter(function (p) { return p.mode === 'liked'; })[0];
    $('acct-library').textContent = state.playlists.length + ' playlists \u00b7 ' + (liked ? liked.tracks.length : 0) + ' liked \u00b7 ' + state.downloads.length + ' downloads';

    var devices = state.devices || (state.session && state.session.devices) || [];
    if (state.devices === null && state.session && Array.isArray(state.session.devices)) devices = state.session.devices;
    var list = $('device-list');
    clear(list);
    if (!devices.length) {
      list.appendChild(el('div', 'msg sys', 'No devices listed yet.'));
    } else {
      devices.forEach(function (d) {
        var row = el('div', 'device-row');
        row.appendChild(el('div', 'device-icon', deviceIcon(d.platform)));
        var meta = el('div', 'device-meta');
        meta.appendChild(el('div', 'device-name', (d.name || 'Onyx device') + (d.id === dev.id ? '  (this device)' : '')));
        meta.appendChild(el('div', 'device-sub', (d.platform || 'unknown') + ' \u00b7 last seen ' + timeAgo(d.lastSeenAt || d.createdAt)));
        row.appendChild(meta);
        if (d.id && d.id !== dev.id) {
          var rm = el('button', 'btn small danger', 'Remove');
          rm.type = 'button';
          rm.setAttribute('data-remove-device', d.id);
          row.appendChild(rm);
        }
        list.appendChild(row);
      });
    }
    var inst = $('account-install');
    if (inst) inst.classList.toggle('hidden', !state.deferredInstall);
  }
  function refreshOtherNow() {
    if (!state.session || state.currentView !== 'account') return Promise.resolve();
    return api('/api/v1/playback/now').then(function (np) {
      var box = $('other-devices-now');
      if (!box) return;
      clear(box);
      if (!np || !np.hasTrack) {
        box.appendChild(el('p', 'muted', 'Nothing playing on your other Onyx devices right now.'));
        return;
      }
      var wrap = el('div', 'now-mini');
      var art = el('div', 'now-mini-art');
      var aurl = np.artworkUrl || (np.videoId ? 'https://i.ytimg.com/vi/' + np.videoId + '/mqdefault.jpg' : '');
      if (aurl) { var img = document.createElement('img'); img.className = 'now-mini-art'; img.alt = ''; img.src = aurl; img.onerror = function () { img.replaceWith(art); }; wrap.appendChild(img); } else { art.textContent = '\u266a'; wrap.appendChild(art); }
      var meta = el('div', 'device-meta');
      meta.appendChild(el('div', 'now-mini-title', np.title || 'Unknown track'));
      var pos = Number(np.positionMs) || 0;
      if (np.isPlaying && !np.stale) pos += Math.max(0, Date.now() - (Number(np.updatedAt) || Date.now()));
      var dur = Number(np.durationMs) || 0;
      if (dur > 0) pos = Math.min(pos, dur);
      meta.appendChild(el('div', 'now-mini-sub', (np.artist || 'Unknown artist') + ' \u00b7 ' + (np.isPlaying && !np.stale ? 'Playing' : 'Paused') + ' on ' + (np.deviceName || 'Onyx device') + (dur > 0 ? ' \u00b7 ' + fmtTime(pos) + ' / ' + fmtTime(dur) : '')));
      wrap.appendChild(meta);
      box.appendChild(wrap);
    }).catch(function () {});
  }

  // ---------------------------------------------------------------------------
  // Player (local library & downloads)
  // ---------------------------------------------------------------------------
  var player = {
    queue: [], index: -1, current: null, playing: false, kind: null,
    shuffle: false, repeat: 'off', errorFor: null, errorStreak: 0, pendingStart: 0
  };
  var yt = null, ytReady = false, ytLoading = false;
  var ytApplying = false, ytApplyingTimer = null, ytStuckTimer = null, ytSuppressUntil = 0;

  function blobUrl(sha) { return '/api/v1/blobs/' + encodeURIComponent(sha) + '?token=' + encodeURIComponent(state.session ? state.session.token : ''); }
  function enginePositionMs() {
    if (player.kind === 'audio') {
      var t = isFinite(audio.currentTime) ? audio.currentTime * 1000 : 0;
      return Math.max(0, t || 0);
    }
    if (player.kind === 'yt' && ytReady && yt && typeof yt.getCurrentTime === 'function') {
      try { var v = yt.getCurrentTime() * 1000; return isFinite(v) && v > 0 ? v : 0; } catch (e) { return 0; }
    }
    return 0;
  }
  function engineDurationMs() {
    if (player.kind === 'audio' && isFinite(audio.duration) && audio.duration > 0) return audio.duration * 1000;
    if (player.kind === 'yt' && ytReady && yt && typeof yt.getDuration === 'function') {
      try { var d = yt.getDuration() * 1000; if (isFinite(d) && d > 0) return d; } catch (e) {}
    }
    return 0;
  }
  function localDurationMs() {
    var t = player.current;
    if (!t) return 0;
    return engineDurationMs() || (t.durationMs > 0 ? t.durationMs : 0);
  }
  function updatePlayButton() {
    var b = $('btn-play');
    if (!b) return;
    b.textContent = player.playing ? '\u275a\u275a' : '\u25b6';
    b.title = player.playing ? 'Pause' : 'Play';
    b.setAttribute('aria-label', player.playing ? 'Pause' : 'Play');
  }
  function updateModeButtons() {
    var sh = $('btn-shuffle'), rp = $('btn-repeat');
    if (sh) sh.classList.toggle('active', player.shuffle);
    if (rp) {
      rp.textContent = player.repeat === 'one' ? '\u21bb1' : '\u21bb';
      rp.classList.toggle('active', player.repeat !== 'off');
      rp.title = player.repeat === 'off' ? 'Repeat off' : player.repeat === 'all' ? 'Repeat queue' : 'Repeat one track';
    }
  }
  function updateYtSlot() {
    var holder = $('yt-holder');
    if (!holder) return;
    var target = ytSlotTarget();
    if (!target) { holder.classList.add('parked'); return; }
    var r = target.getBoundingClientRect();
    if (r.width < 2 || r.height < 2 || r.bottom < 0 || r.top > window.innerHeight || r.right < 0 || r.left > window.innerWidth) {
      holder.classList.add('parked'); return;
    }
    holder.classList.remove('parked');
    holder.style.left = Math.round(r.left) + 'px';
    holder.style.top = Math.round(r.top) + 'px';
    holder.style.width = Math.round(r.width) + 'px';
    holder.style.height = Math.round(r.height) + 'px';
    holder.style.borderRadius = (target.id === 'yt-box' ? 10 : 11) + 'px';
  }
  function ytSlotTarget() {
    if (jam.active) {
      if (jam.ytVideoId && state.currentView === 'jam') return $('jam-yt-holder');
      return null;
    }
    if (player.current && player.kind === 'yt') {
      var box = $('yt-box');
      if (box && !box.classList.contains('hidden')) return box;
    }
    return null;
  }
  function updatePlayerBar() {
    var has = !!player.current;
    var bar = $('player');
    if (bar) bar.classList.toggle('hidden', !has);
    document.body.classList.toggle('has-player', has);
    if (!has) return;
    var t = player.current;
    var art = $('np-art'), ph = $('np-art-ph'), ytBox = $('yt-box');
    var ytActive = player.kind === 'yt' && !jam.active;
    var url = trackArtwork(t);
    if (ytBox) ytBox.classList.toggle('hidden', !ytActive);
    if (art) {
      if (!ytActive && url) {
        if (art.getAttribute('src') !== url) art.src = url;
        art.classList.remove('hidden');
        art.onerror = function () { art.classList.add('hidden'); if (ph) ph.classList.remove('hidden'); };
      } else art.classList.add('hidden');
    }
    if (ph) ph.classList.toggle('hidden', ytActive || (!!url && art && !art.classList.contains('hidden')));
    $('np-title').textContent = t.title;
    $('np-artist').textContent = t.artist + (t.album ? ' \u00b7 ' + t.album : '');
    $('btn-prev').disabled = !player.queue.length;
    $('btn-next').disabled = !player.queue.length;
    updatePlayButton();
    updateModeButtons();
    updateYtSlot();
  }
  function markPlaying(v) {
    player.playing = !!v;
    updatePlayButton();
    updateMediaSessionState();
    sendBeacon();
  }
  function setNowPlayingMeta(track) {
    if (!('mediaSession' in navigator) || !window.MediaMetadata) return;
    try {
      var url = trackArtwork(track);
      navigator.mediaSession.metadata = new MediaMetadata({
        title: track.title || 'Unknown track', artist: track.artist || 'Unknown artist', album: track.album || '',
        artwork: url ? [{ src: url, sizes: '512x512', type: 'image/jpeg' }] : []
      });
    } catch (e) {}
  }
  function updateMediaSessionState() {
    if (!('mediaSession' in navigator)) return;
    try { navigator.mediaSession.playbackState = player.playing ? 'playing' : 'paused'; } catch (e) {}
  }

  function ensureYT() {
    if (yt) return;
    if (ytLoading) return;
    ytLoading = true;
    window.onYouTubeIframeAPIReady = function () { createYT(); };
    if (window.YT && window.YT.Player) { createYT(); return; }
    var tag = document.createElement('script');
    tag.src = 'https://www.youtube.com/iframe_api'; tag.async = true;
    tag.onerror = function () { ytLoading = false; toast('YouTube player failed to load'); if (player.kind === 'yt') onPlaybackError('YouTube player failed to load'); };
    document.head.appendChild(tag);
  }
  function createYT() {
    if (yt || !window.YT || !window.YT.Player) return;
    try {
      yt = new YT.Player('yt-player', {
        width: '100%', height: '100%', videoId: '',
        playerVars: { autoplay: 0, controls: 0, disablekb: 1, fs: 0, playsinline: 1, rel: 0, modestbranding: 1, iv_load_policy: 3, origin: location.origin },
        events: {
          onReady: function () {
            ytReady = true; ytLoading = false;
            applyVolume();
            if (jam.active) { jam.ytVideoId = ''; applyJamPlayback(jam.playback, 'sync'); }
            else if (player.current && player.kind === 'yt' && player.playing) { startYTTrack(player.current, player.pendingStart); }
          },
          onStateChange: function (ev) {
            if (jam.active) { jamOnYTState(ev); return; }
            if (Date.now() < ytSuppressUntil) return;
            var YTS = window.YT.PlayerState;
            if (ev.data === YTS.PLAYING) {
              ytApplying = false; clearTimeout(ytApplyingTimer);
              player.errorFor = null; player.errorStreak = 0;
              if (!player.playing) markPlaying(true);
            } else if (ev.data === YTS.PAUSED) {
              if (!ytApplying && player.playing && player.kind === 'yt') markPlaying(false);
            } else if (ev.data === YTS.ENDED) {
              if (player.current && player.kind === 'yt') handleTrackEnded();
            }
          },
          onError: function (ev) {
            if (jam.active) { jamOnYTError(ev); return; }
            if (!player.current || player.kind !== 'yt') return;
            onPlaybackError(ytErrorMessage(ev && ev.data));
          }
        }
      });
    } catch (e) { ytLoading = false; yt = null; toast('YouTube player failed to start'); }
  }
  function ytErrorMessage(code) {
    switch (Number(code)) {
      case 2: return 'Invalid YouTube video';
      case 5: return 'YouTube HTML5 player error';
      case 100: return 'Video not found on YouTube';
      case 101: case 150: return 'This video blocks embedded playback';
      default: return 'YouTube playback error';
    }
  }
  function startYTTrack(track, startSeconds) {
    if (!ytReady || !yt) { ensureYT(); return; }
    ytApplying = true;
    clearTimeout(ytApplyingTimer);
    ytApplyingTimer = setTimeout(function () { ytApplying = false; }, 1800);
    try {
      yt.loadVideoById({ videoId: track.videoId, startSeconds: Math.max(0, startSeconds || 0) });
      yt.playVideo();
    } catch (e) { ytApplying = false; onPlaybackError('Could not start YouTube playback'); return; }
    clearTimeout(ytStuckTimer);
    ytStuckTimer = setTimeout(function () {
      if (player.current !== track || player.kind !== 'yt' || jam.active || !player.playing) return;
      try {
        var st = yt.getPlayerState();
        if (st !== 1 && st !== 3) { markPlaying(false); toast('Tap play to start YouTube playback'); }
      } catch (e) {}
    }, 2800);
  }

  function startCurrent(startSeconds) {
    var track = player.current;
    if (!track) return;
    setNowPlayingMeta(track);
    renderWebLyrics();
    updatePlayerBar();
    if (track.blobSha) {
      player.kind = 'audio';
      if (ytReady && yt && typeof yt.stopVideo === 'function') {
        ytApplying = true;
        try { yt.stopVideo(); } catch (e) {}
        setTimeout(function () { ytApplying = false; }, 500);
      }
      updateYtSlot();
      var source = blobUrl(track.blobSha);
      var seekStart = Math.max(0, Number(startSeconds) || 0);
      // Seeking before metadata is available is ignored by some mobile browsers.
      var seekOnLoad = function () {
        audio.removeEventListener('loadedmetadata', seekOnLoad);
        if (player.current !== track || player.kind !== 'audio') return;
        try { audio.currentTime = Math.min(seekStart, Math.max(0, audio.duration - 0.25)); } catch (e) {}
      };
      if (seekStart > 0) audio.addEventListener('loadedmetadata', seekOnLoad, { once: true });
      audio.src = source;
      markPlaying(true);
      var p = audio.play();
      if (p && typeof p.catch === 'function') {
        p.catch(function (err) {
          if (player.current !== track || player.kind !== 'audio') return;
          markPlaying(false);
          if (err && err.name === 'NotAllowedError') toast('Tap play to start audio');
          else onPlaybackError('Audio playback failed');
        });
      }
    } else if (track.videoId) {
      player.kind = 'yt';
      player.pendingStart = Math.max(0, Number(startSeconds) || 0);
      try { audio.pause(); } catch (e) {}
      updatePlayerBar();
      updateYtSlot();
      markPlaying(true);
      if (ytReady && yt) startYTTrack(track, startSeconds || 0); else { ensureYT(); if (!ytLoading) createYT(); }
    } else {
      onPlaybackError('No playable source for this track');
    }
  }
  function playAt(index, opts) {
    var q = player.queue;
    if (!q.length) return;
    index = Math.max(0, Math.min(q.length - 1, index));
    player.index = index;
    player.current = q[index];
    if (!opts || !opts.fromError) { player.errorFor = null; player.errorStreak = 0; }
    startCurrent(opts && opts.startSeconds);
    if (state.currentView === 'library') renderPlaylistDetail();
    else if (state.currentView === 'downloads') renderDownloads();
    updateQueueDrawer();
  }
  function playTracks(tracks, startIndex, label) {
    if (jam.active) jamLeave(true);
    var playable = [];
    var start = 0;
    for (var i = 0; i < tracks.length; i++) {
      var e = enrichTrack(tracks[i]);
      if (!isPlayable(e)) continue;
      if (i === startIndex) start = playable.length;
      playable.push(e);
    }
    if (!playable.length) { toast('Nothing in here can be played in the browser yet'); return; }
    if (startIndex >= 0 && startIndex < tracks.length && !isPlayable(enrichTrack(tracks[startIndex]))) {
      toast('This track has no playable source in the browser');
      return;
    }
    player.queue = playable;
    player.sourceLabel = label || '';
    playAt(start);
    sendMediaPositionState();
  }
  function playPlaylist(pl, shuffle, startIndex) {
    if (!pl) return;
    var tracks = pl.tracks.slice();
    if (shuffle) {
      // shuffle playable tracks; start at a random one
      var playableIdx = [];
      for (var i = 0; i < tracks.length; i++) if (isPlayable(enrichTrack(tracks[i]))) playableIdx.push(i);
      if (!playableIdx.length) { toast('Nothing in here can be played in the browser yet'); return; }
      startIndex = playableIdx[Math.floor(Math.random() * playableIdx.length)];
      player.shuffle = true; updateModeButtons();
    }
    playTracks(tracks, startIndex, pl.title);
  }
  function pauseLocal() {
    if (!player.current) return;
    if (player.kind === 'audio') { try { audio.pause(); } catch (e) {} }
    else if (player.kind === 'yt' && ytReady && yt && typeof yt.pauseVideo === 'function') {
      ytApplying = true;
      try { yt.pauseVideo(); } catch (e) {}
      clearTimeout(ytApplyingTimer);
      ytApplyingTimer = setTimeout(function () { ytApplying = false; }, 500);
    }
    markPlaying(false);
  }
  function resumeLocal() {
    if (!player.current) return;
    if (player.kind === 'audio') {
      var p = audio.play();
      var resuming = player.current;
      if (p && typeof p.catch === 'function') p.catch(function (err) {
        if (player.current !== resuming || player.kind !== 'audio' || (err && err.name === 'AbortError')) return;
        if (err && err.name === 'NotAllowedError') { markPlaying(false); toast('Tap play to start audio'); }
        else onPlaybackError('Audio playback failed');
      });
      markPlaying(true);
    } else if (player.kind === 'yt') {
      if (!ytReady || !yt) { markPlaying(true); ensureYT(); return; }
      try { yt.playVideo(); } catch (e) { onPlaybackError('YouTube playback failed'); return; }
      markPlaying(true);
      clearTimeout(ytStuckTimer);
      ytStuckTimer = setTimeout(function () {
        if (!player.current || player.kind !== 'yt' || jam.active || !player.playing) return;
        try { var st = yt.getPlayerState(); if (st !== 1 && st !== 3) { markPlaying(false); toast('Tap play to start YouTube playback'); } } catch (e) {}
      }, 2500);
    } else {
      startCurrent();
    }
  }
  function togglePlay() {
    if (jam.active) return;
    if (!player.current) {
      if (state.currentView === 'downloads') { playDownloads(0); return; }
      if (state.currentView === 'library') {
        if (state.selectedPlaylist) { playPlaylist(state.selectedPlaylist, false, firstPlayableIndex(state.selectedPlaylist)); return; }
        if (state.playlists.length) {
          var liked = state.playlists[0];
          selectPlaylist(liked.id); playPlaylist(liked, false, firstPlayableIndex(liked)); return;
        }
      }
      if (player.queue.length) { playAt(0); return; }
      toast('Pick a song from your library to start playing');
      return;
    }
    if (player.playing) pauseLocal(); else resumeLocal();
  }
  function firstPlayableIndex(pl) {
    for (var i = 0; i < pl.tracks.length; i++) if (isPlayable(enrichTrack(pl.tracks[i]))) return i;
    return 0;
  }
  function playDownloads(startIndex) {
    if (!state.downloads.length) { toast('No downloaded tracks yet'); return; }
    var tracks = state.downloads.map(downloadToTrack);
    var start = Math.max(0, Math.min(tracks.length - 1, startIndex || 0));
    playTracks(tracks, start, 'Downloads');
  }
  function handleTrackEnded() {
    if (jam.active) return;
    if (player.repeat === 'one') {
      seekTo(0);
      if (player.kind === 'audio') { resumeLocal(); }
      else if (ytReady && yt) { try { yt.seekTo(0, true); yt.playVideo(); } catch (e) {} markPlaying(true); }
      return;
    }
    nextTrack(true);
  }
  function nextTrack(automatic, fromError) {
    var q = player.queue;
    if (!q.length) return;
    var opts = fromError ? { fromError: true } : undefined;
    if (player.shuffle && q.length > 1) {
      var n;
      do { n = Math.floor(Math.random() * q.length); } while (n === player.index);
      playAt(n, opts); return;
    }
    var next = player.index + 1;
    if (next >= q.length) {
      if (player.repeat === 'all') next = 0;
      else {
        if (!fromError) { stopAtQueueEnd(); return; }
        // Every remaining track failed; stop instead of wrapping silently.
        next = 0;
        if (player.errorStreak >= Math.min(q.length, 6)) { pauseLocal(); player.errorStreak = 0; return; }
      }
    }
    playAt(next, opts);
  }
  function stopAtQueueEnd() {
    if (player.kind === 'audio') { try { audio.pause(); audio.currentTime = 0; } catch (e) {} }
    else if (player.kind === 'yt' && ytReady && yt) {
      ytApplying = true;
      try { yt.seekTo(0, true); yt.pauseVideo(); } catch (e) {}
      clearTimeout(ytApplyingTimer);
      ytApplyingTimer = setTimeout(function () { ytApplying = false; }, 600);
    }
    markPlaying(false);
  }
  function prevTrack() {
    if (!player.current) return;
    if (enginePositionMs() > 3000) { seekTo(0); return; }
    if (player.index > 0) playAt(player.index - 1);
    else seekTo(0);
  }
  function seekTo(ms) {
    var dur = localDurationMs();
    ms = Math.max(0, dur > 0 ? Math.min(ms, dur - 250) : ms);
    if (player.kind === 'audio') { try { audio.currentTime = ms / 1000; } catch (e) {} }
    else if (player.kind === 'yt' && ytReady && yt && typeof yt.seekTo === 'function') {
      ytApplying = true;
      try { yt.seekTo(ms / 1000, true); } catch (e) {}
      clearTimeout(ytApplyingTimer);
      ytApplyingTimer = setTimeout(function () { ytApplying = false; }, 500);
    }
    updateLocalTick();
    sendBeacon();
  }
  function onPlaybackError(msg) {
    if (jam.active) return;
    var failed = player.current;
    if (!failed) return;
    if (player.errorFor === failed) return;
    player.errorFor = failed;
    player.errorStreak++;
    ytApplying = false;
    var qlen = player.queue.length;
    var limit = Math.max(1, Math.min(qlen, 6));
    if (player.errorStreak >= limit) {
      pauseLocal();
      toast('These tracks can\'t be played in the browser');
      player.errorStreak = 0;
      return;
    }
    toast('Skipping "' + failed.title + '" \u2014 ' + msg);
    var idx = player.index;
    setTimeout(function () {
      if (player.current === failed && player.index === idx && !jam.active) nextTrack(false, true);
    }, 900);
  }
  function addToQueue(track) {
    var e = enrichTrack(track);
    if (!isPlayable(e)) { toast('That track has no YouTube link or Hub download yet'); return; }
    if (jam.active) jamLeave(true);
    player.queue.push(e);
    if (!player.current) {
      player.index = player.queue.length - 1;
      player.current = e;
      updatePlayerBar();
      updateQueueDrawer();
      toast('Added to queue: ' + e.title);
      return;
    }
    updateQueueDrawer();
    toast('Added to queue: ' + e.title);
  }
  function updateQueueDrawer() {
    var drawer = $('queue-drawer');
    if (!drawer || drawer.classList.contains('hidden')) return;
    var list = $('queue-list');
    clear(list);
    if (!player.queue.length) { list.appendChild(el('div', 'msg sys', 'The queue is empty.')); return; }
    player.queue.forEach(function (t, i) {
      var item = el('button', 'q-item' + (i === player.index ? ' current' : ''));
      item.type = 'button'; item.setAttribute('data-q', String(i));
      item.appendChild(el('span', 'q-num', i === player.index ? '\u266b' : String(i + 1)));
      var meta = el('div', 'q-meta');
      meta.appendChild(el('div', 'q-title', t.title));
      meta.appendChild(el('div', 'q-artist', t.artist));
      item.appendChild(meta);
      list.appendChild(item);
    });
  }

  // ---------- Media Session actions ----------
  function sendMediaPositionState() {
    if (!('mediaSession' in navigator) || !navigator.mediaSession.setPositionState) return;
    try {
      var dur = localDurationMs() / 1000;
      if (!dur || !isFinite(dur) || dur <= 0) return;
      var pos = Math.max(0, Math.min(enginePositionMs() / 1000, dur));
      navigator.mediaSession.setPositionState({ duration: dur, position: pos, playbackRate: 1 });
    } catch (e) {}
  }
  function registerMediaSession() {
    if (!('mediaSession' in navigator)) return;
    var ms = navigator.mediaSession;
    function safe(action, fn) { try { ms.setActionHandler(action, fn); } catch (e) {} }
    safe('play', function () { if (!jam.active) resumeLocal(); });
    safe('pause', function () { if (!jam.active) pauseLocal(); });
    safe('previoustrack', function () { if (!jam.active) prevTrack(); });
    safe('nexttrack', function () { if (!jam.active) nextTrack(false); });
    safe('seekto', function (d) { if (!jam.active && d && typeof d.seekTime === 'number') seekTo(d.seekTime * 1000); });
    safe('seekbackward', function (d) { if (!jam.active) seekTo(enginePositionMs() - ((d && d.seekOffset) || 10) * 1000); });
    safe('seekforward', function (d) { if (!jam.active) seekTo(enginePositionMs() + ((d && d.seekOffset) || 10) * 1000); });
  }

  // ---------- Volume ----------
  function applyVolume() {
    if (audio) { audio.volume = state.volume; audio.muted = state.muted; }
    if (ytReady && yt) {
      try { yt.setVolume(Math.round(state.volume * 100)); if (state.muted) yt.mute(); else yt.unMute(); } catch (e) {}
    }
    var mb = $('btn-mute');
    if (mb) mb.textContent = state.muted || state.volume === 0 ? '\ud83d\udd07' : '\ud83d\udd0a';
  }
  function initVolume() {
    var v = parseFloat(localStorage.getItem(VOLUME_KEY));
    state.volume = isFinite(v) && v >= 0 && v <= 1 ? v : 0.8;
    var slider = $('volume');
    if (slider) slider.value = String(Math.round(state.volume * 100));
    applyVolume();
  }

  // ---------- Now-playing beacon ----------
  function sendBeacon() {
    if (!state.session || !state.session.token || jam.active) return;
    var t = player.current;
    var body;
    if (t && player.playing !== undefined) {
      body = {
        deviceName: (state.session.device && state.session.device.name) || defaultDeviceName(),
        hasTrack: true, title: t.title, artist: t.artist, album: t.album || '',
        videoId: t.videoId || '', artworkUrl: trackArtwork(t) || '',
        durationMs: Math.round(localDurationMs() || 0), positionMs: Math.round(enginePositionMs()),
        isPlaying: !!player.playing, updatedAt: Date.now()
      };
    } else {
      body = { hasTrack: false, isPlaying: false, updatedAt: Date.now() };
    }
    try {
      fetch('/api/v1/playback/now', {
        method: 'POST', headers: authHeaders({ 'Content-Type': 'application/json' }),
        body: JSON.stringify(body), keepalive: true
      }).catch(function () {});
    } catch (e) {}
  }

  // ---------- Local ticker ----------
  var lyricRows = [], lyricActive = -1;
  function renderWebLyrics() {
    var box = $('web-lyrics'), t = player.current;
    if (!box) return;
    clear(box); lyricRows = []; lyricActive = -1;
    if (!t) return;
    var lrc = t.syncedLyrics || '';
    var offsetMatch = lrc.match(/\[offset:([+-]?\d+)\]/i);
    var offset = offsetMatch ? Number(offsetMatch[1]) : 0;
    lrc.split(/\r?\n/).forEach(function (line) {
      var stamps = [], re = /\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]/g, m;
      while ((m = re.exec(line))) {
        var fraction = m[3] ? Number('0.' + m[3]) * 1000 : 0;
        stamps.push(Math.max(0, (Number(m[1]) * 60 + Number(m[2])) * 1000 + fraction - offset));
      }
      var words = line.replace(re, '').trim();
      if (words) stamps.forEach(function (ms) { lyricRows.push({ ms: ms, text: words }); });
    });
    lyricRows.sort(function (a, b) { return a.ms - b.ms; });
    if (lyricRows.length) {
      lyricRows.forEach(function (line) {
        var row = el('button', 'web-lyric-line', line.text);
        row.type = 'button';
        on(row, 'click', function () { seekTo(line.ms); });
        line.node = row; box.appendChild(row);
      });
    } else {
      box.appendChild(el('div', 'web-lyric-plain', t.plainLyrics || 'No lyrics are synced for this track yet.'));
    }
  }
  function updateWebLyrics(ms) {
    var drawer = $('lyrics-drawer');
    if (!drawer || drawer.classList.contains('hidden') || !lyricRows.length) return;
    var index = -1;
    for (var i = 0; i < lyricRows.length && lyricRows[i].ms <= ms; i++) index = i;
    if (index === lyricActive) return;
    if (lyricActive >= 0) lyricRows[lyricActive].node.classList.remove('active');
    lyricActive = index;
    if (index >= 0) {
      lyricRows[index].node.classList.add('active');
      lyricRows[index].node.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
    }
  }
  function updateLocalTick() {
    var t = player.current;
    var seek = $('seek');
    if (!t || jam.active) return;
    var dur = localDurationMs();
    var pos = enginePositionMs();
    updateWebLyrics(pos);
    if (dur > 0) pos = Math.min(pos, dur);
    $('pos-time').textContent = fmtTime(pos);
    $('dur-time').textContent = dur > 0 ? fmtTime(dur) : '--:--';
    if (seek && !seek._dragging) seek.value = String(dur > 0 ? Math.round(Math.min(1, Math.max(0, pos / dur)) * 1000) : 0);
  }

  // ---------------------------------------------------------------------------
  // Jam (LastWave Jam WebSocket room)
  // ---------------------------------------------------------------------------
  var jam = {
    active: false, joined: false, ws: null, code: '', reconnectTimer: null, reconnects: 0,
    me: { id: '', name: '', isHost: false, isCoHost: false },
    snap: null, roomMode: 'host_only', playback: null, people: [], queue: [], chat: [],
    userWantsPlay: false, applying: false, ytVideoId: '', blobSha: '', applyingTimer: null, ytError: '',
    lastPingAt: 0,
    nearby: [], nearbyScanning: false, nearbyAutoJoined: {}, autoJoinSuppressUntil: 0, lastNearbyScanAt: 0
  };
  function jamTrackId(t) { return t && (t.video_id || t.videoId || t.id) || ''; }
  function jamDownload(t) {
    return t ? findDownload(t.title, t.artist, Number(t.duration_ms) || 0) : null;
  }
  function playJamBlob(d, p) {
    if (!d || !d.blobSha || !audio) return;
    if (jam.ytVideoId) { jamPauseYT(); jam.ytVideoId = ''; }
    var changed = jam.blobSha !== d.blobSha;
    jam.blobSha = d.blobSha;
    function sync() {
      if (!jam.active || jam.blobSha !== d.blobSha || !jam.playback) return;
      var target = jamCurrentPosition() / 1000;
      if (isFinite(audio.duration)) target = Math.min(target, Math.max(0, audio.duration - 0.25));
      if (Math.abs(audio.currentTime - target) > 0.7) {
        try { audio.currentTime = target; } catch (e) {}
      }
      if (jam.playback.is_playing && jam.userWantsPlay) {
        var play = audio.play();
        if (play) play.catch(function (err) {
          if (jam.active && jam.blobSha === d.blobSha && err.name === 'NotAllowedError') {
            jam.userWantsPlay = false; jamRenderPlayback();
          }
        });
      } else audio.pause();
    }
    if (changed) {
      audio.src = blobUrl(d.blobSha);
      audio.addEventListener('loadedmetadata', sync, { once: true });
    } else if (audio.readyState >= 1) sync();
  }
  function jamRoomMode() { return (jam.snap && jam.snap.room_mode) || jam.roomMode || 'host_only'; }
  function jamCanControl() { return jamRoomMode() === 'collaborative' || jam.me.isHost || jam.me.isCoHost; }
  function jamCurrentPosition() {
    var p = jam.playback;
    if (!p || !p.current_track) return 0;
    var pos = Number(p.position_ms) || 0;
    if (p.is_playing) {
      var base = Number(p.server_time_ms) || 0;
      if (base > 0) pos += Math.max(0, Date.now() - base);
    }
    var dur = Number(p.current_track.duration_ms) || 0;
    return dur > 0 ? Math.min(Math.max(0, pos), dur) : Math.max(0, pos);
  }
  function setJamStatus(text, cls) {
    var s = $('jam-status');
    if (!s) return;
    s.textContent = text;
    s.className = 'status' + (cls ? ' ' + cls : '');
  }
  function showJamError(msg) {
    var e = $('jam-error');
    if (!e) return;
    if (!msg) { e.classList.add('hidden'); e.textContent = ''; return; }
    e.textContent = msg; e.classList.remove('hidden');
  }
  function jamSend(type, payload) {
    if (!jam.ws || jam.ws.readyState !== 1) return false;
    try { jam.ws.send(JSON.stringify({ type: type, payload: payload || {} })); return true; } catch (e) { return false; }
  }
  function jamLeave(silent) {
    var wasActive = jam.active;
    jam.joined = false; jam.active = false;
    if (jam.ws) {
      var oldWs = jam.ws;
      jam.ws = null;
      try { oldWs.onclose = null; } catch (e) {}
      try { if (oldWs.readyState === 1) oldWs.send(JSON.stringify({ type: 'leave_room', payload: {} })); } catch (e) {}
      // Give the leave frame a moment to flush before closing the socket.
      setTimeout(function () { try { oldWs.close(); } catch (e) {} }, 80);
    }
    clearTimeout(jam.reconnectTimer);
    clearTimeout(jam.applyingTimer);
    ytSuppressUntil = Date.now() + 700;
    if (ytReady && yt && typeof yt.stopVideo === 'function') { try { yt.stopVideo(); } catch (e) {} }
    if (jam.blobSha) { try { audio.pause(); audio.removeAttribute('src'); audio.load(); } catch (e) {} }
    jam.blobSha = ''; jam.ytVideoId = ''; jam.applying = false; jam.ytError = '';
    jam.playback = null; jam.snap = null; jam.people = []; jam.queue = []; jam.chat = [];
    jam.me.isHost = false; jam.me.isCoHost = false; jam.me.id = '';
    document.body.classList.remove('in-jam');
    var joinEl = $('jam-join'), roomEl = $('jam-room');
    if (joinEl) joinEl.classList.remove('hidden');
    if (roomEl) roomEl.classList.add('hidden');
    try { history.replaceState(null, '', location.pathname); } catch (e) {}
    updatePlayerBar();
    updateYtSlot();
    if (state.currentView === 'library') renderPlaylistDetail();
    else if (state.currentView === 'downloads') renderDownloads();
    if (wasActive && !silent) {
      jam.autoJoinSuppressUntil = Date.now() + 30000;
      toast('Left the Jam room');
      setTimeout(scanJamNearby, 350);
    }
  }
  function renderJamNearby(rooms, scanning) {
    var box = $('jam-nearby');
    if (!box) return;
    clear(box);
    if (!rooms || !rooms.length) {
      box.appendChild(el('div', 'msg sys', scanning ? 'Looking for nearby rooms\u2026' : 'No nearby Onyx rooms found. Create one on a device on this Wi-Fi or join with a code.'));
      return;
    }
    rooms.forEach(function (r) {
      var row = el('div', 'nearby-row');
      var body = el('div', 'track-body');
      body.appendChild(el('div', 'track-title', r.room || ((r.host || 'Nearby host') + "'s room")));
      body.appendChild(el('div', 'track-artist', (r.host || 'Nearby') + ' \u2022 ' + r.code + ' \u2022 ' + (r.mode === 'collaborative' ? 'Open DJ' : 'Host only')));
      row.appendChild(body);
      var btn = el('button', 'btn small primary', 'Join');
      btn.type = 'button';
      btn.addEventListener('click', function () { jamJoinNearby(r); });
      row.appendChild(btn);
      box.appendChild(row);
    });
  }
  function jamJoinNearby(r) {
    var n = $('jam-name');
    var name = (n && n.value.trim()) || '';
    if (!name) { try { name = localStorage.getItem(JAM_NAME_KEY) || ''; } catch (e) {} }
    if (!name) name = 'Listener';
    if (n && !n.value.trim()) n.value = name;
    jam.nearbyAutoJoined[r.code] = true;
    joinJam(r.code, name);
  }
  function scanJamNearby() {
    if (!state.session || jam.active || jam.nearbyScanning) return;
    var view = $('jam-view'), wrap = $('jam-nearby-wrap');
    if (!view || view.classList.contains('hidden') || !wrap) return;
    jam.nearbyScanning = true;
    jam.lastNearbyScanAt = Date.now();
    renderJamNearby(jam.nearby || [], true);
    api('/api/v1/jam/nearby').then(function (res) {
      jam.nearbyScanning = false;
      var rooms = (res && Array.isArray(res.rooms)) ? res.rooms : [];
      jam.nearby = rooms;
      renderJamNearby(rooms, false);
      if (rooms.length === 1 && !jam.active && state.session) {
        var codeEl = $('jam-code'), nameEl = $('jam-name');
        var codeEntered = codeEl && codeEl.value.trim();
        var name = (nameEl && nameEl.value.trim()) || '';
        if (!name) { try { name = localStorage.getItem(JAM_NAME_KEY) || ''; } catch (e) {} }
        var r = rooms[0];
        if (!codeEntered && name && !jam.nearbyAutoJoined[r.code] && Date.now() >= (jam.autoJoinSuppressUntil || 0)) {
          jam.nearbyAutoJoined[r.code] = true;
          if (nameEl && !nameEl.value.trim()) nameEl.value = name;
          joinJam(r.code, name);
        }
      }
    }).catch(function () {
      jam.nearbyScanning = false;
      renderJamNearby(jam.nearby || [], false);
    });
  }
  function jamConnect() {
    if (!jam.joined) return;
    if (jam.ws) { try { jam.ws.onclose = null; jam.ws.close(); } catch (e) {} jam.ws = null; }
    setJamStatus('Connecting\u2026', '');
    var sock;
    try { sock = new WebSocket(JAM_WS); } catch (e) { jamScheduleReconnect(); return; }
    jam.ws = sock;
    sock.onopen = function () {
      jam.reconnects = 0;
      setJamStatus('Live', 'on');
      jamSend('join_room', { room_code: jam.code, name: jam.me.name });
    };
    sock.onmessage = function (ev) {
      var msg;
      try { msg = JSON.parse(ev.data); } catch (e) { return; }
      if (!msg || !msg.type) return;
      jamHandle(msg.type, msg.payload || {});
    };
    sock.onclose = function () {
      if (jam.ws !== sock) return;
      jam.ws = null;
      if (jam.joined) { setJamStatus('Reconnecting\u2026', 'err'); jamScheduleReconnect(); }
    };
    sock.onerror = function () { setJamStatus('Connection error', 'err'); };
  }
  function jamScheduleReconnect() {
    clearTimeout(jam.reconnectTimer);
    var wait = Math.min(15000, 700 * Math.pow(1.6, jam.reconnects++));
    jam.reconnectTimer = setTimeout(function () { if (jam.joined) jamConnect(); }, wait);
  }
  function jamHandle(type, p) {
    switch (type) {
      case 'sync_state':
        jam.snap = p;
        jam.roomMode = p.room_mode || 'host_only';
        jam.me.id = p.user_id || jam.me.id;
        jam.me.name = p.name || jam.me.name;
        jam.me.isHost = !!p.is_host;
        jam.me.isCoHost = !!(p.cohost_id && p.cohost_id === jam.me.id);
        jam.people = Array.isArray(p.participants) ? p.participants : [];
        jam.chat = Array.isArray(p.chat_history) ? p.chat_history.slice(-200) : [];
        jam.playback = p.playback || null;
        jam.queue = (p.playback && Array.isArray(p.playback.queue)) ? p.playback.queue : [];
        if (p.room_code) jam.code = p.room_code;
        jamRenderAll();
        applyJamPlayback(jam.playback, 'sync');
        break;
      case 'sync_playback':
        // Server playback_action broadcasts use { action, track, position_ms,
        // is_playing, server_time_ms } — the same shape as `track`, not the
        // `current_track` snapshot field. Merge the action into the snapshot
        // instead of replacing it, otherwise every host action looked like an
        // empty room and the web player stopped.
        var action = p.action || 'sync';
        var nextPlayback = jam.playback ? Object.assign({}, jam.playback) : {};
        if (p.track) nextPlayback.current_track = p.track;
        if (typeof p.position_ms === 'number') nextPlayback.position_ms = p.position_ms;
        if (typeof p.is_playing === 'boolean') nextPlayback.is_playing = p.is_playing;
        nextPlayback.server_time_ms = Number(p.server_time_ms) || Date.now();
        if (typeof p.revision === 'number') nextPlayback.revision = p.revision;
        if (Array.isArray(p.queue)) { nextPlayback.queue = p.queue; jam.queue = p.queue; }
        jam.playback = nextPlayback;
        jamRenderPlayback();
        jamRenderMode();
        jamRenderQueue();
        applyJamPlayback(nextPlayback, action);
        break;
      case 'queue_updated':
        jam.queue = Array.isArray(p.queue) ? p.queue : [];
        jamRenderQueue();
        break;
      case 'chat_message':
        jam.chat.push(p);
        if (jam.chat.length > 200) jam.chat.shift();
        jamRenderChat(true);
        break;
      case 'user_joined':
        if (p.user_id && !jam.people.some(function (x) { return x.user_id === p.user_id; })) {
          jam.people.push({ user_id: p.user_id, name: p.name || 'Listener', is_host: !!p.is_host, is_cohost: !!p.is_cohost });
        }
        jamRenderPeople();
        break;
      case 'user_left':
        jam.people = jam.people.filter(function (x) { return x.user_id !== p.user_id; });
        jamRenderPeople();
        break;
      case 'host_changed':
        if (p.host_id) {
          jam.people.forEach(function (x) { x.is_host = x.user_id === p.host_id; x.is_cohost = x.user_id === p.cohost_id; });
          if (jam.snap) { jam.snap.host_id = p.host_id; jam.snap.cohost_id = p.cohost_id; }
          jam.me.isHost = p.host_id === jam.me.id;
          jam.me.isCoHost = !!p.cohost_id && p.cohost_id === jam.me.id;
        }
        jamRenderPeople(); jamRenderMode();
        break;
      case 'cohost_changed':
        jam.people.forEach(function (x) { x.is_cohost = x.user_id === p.cohost_id; });
        if (jam.snap) jam.snap.cohost_id = p.cohost_id;
        jam.me.isCoHost = !!p.cohost_id && p.cohost_id === jam.me.id;
        jamRenderPeople(); jamRenderMode();
        break;
      case 'room_mode_changed':
        jam.roomMode = p.room_mode || 'host_only';
        if (jam.snap) jam.snap.room_mode = jam.roomMode;
        jamRenderMode();
        break;
      case 'cooldown':
        toast('That control is on cooldown for this room');
        break;
      case 'error':
        toast(p.message || 'The room refused that action');
        if (!jam.snap && jam.active) { jamLeave(true); showJamError(p.message || 'Could not join that room'); }
        break;
      case 'pong':
        break;
      default:
        break;
    }
  }
  function joinJam(codeInput, nameInput) {
    var code = String(codeInput || '').trim().toUpperCase().replace(/[^A-Z0-9]/g, '').slice(0, 12);
    var name = String(nameInput || '').trim().slice(0, 32);
    if (code.length < 3) { showJamError('Enter the room code (at least 3 characters).'); return; }
    if (!name) { showJamError('Pick a name to show in the room.'); return; }
    showJamError('');
    if (jam.active) jamLeave(true);
    if (player.playing) pauseLocal();
    ytSuppressUntil = Date.now() + 700;
    try { localStorage.setItem(JAM_NAME_KEY, name); } catch (e) {}
    jam.code = code; jam.me.name = name; jam.me.id = ''; jam.me.isHost = false; jam.me.isCoHost = false;
    jam.joined = true; jam.active = true; jam.userWantsPlay = false; jam.ytVideoId = '';
    jam.snap = null; jam.playback = null; jam.people = []; jam.queue = []; jam.chat = [];
    jam.roomMode = 'host_only'; jam.ytError = ''; jam.reconnects = 0;
    document.body.classList.add('in-jam');
    $('jam-join').classList.add('hidden');
    $('jam-room').classList.remove('hidden');
    $('jam-room-pill').textContent = 'Room ' + code;
    $('jam-chat-input').value = '';
    try { history.replaceState(null, '', '/app/?jam=' + encodeURIComponent(code)); } catch (e) {}
    updatePlayerBar();
    ensureYT();
    jamRenderAll();
    jamConnect();
  }
  function jamAction(name, extra) {
    if (!jamCanControl()) { toast('Only the host can control this room'); return; }
    var payload = { action: name, position_ms: Math.round(jamCurrentPosition()), client_time_ms: Date.now() };
    if (name === 'play') payload.is_playing = true;
    else if (name === 'pause') payload.is_playing = false;
    if (extra) Object.keys(extra).forEach(function (k) { payload[k] = extra[k]; });
    if (!jamSend('playback_action', payload)) toast('Not connected to the room');
  }
  function jamEnableAudio() {
    jam.userWantsPlay = true;
    $('jam-enable').classList.add('hidden');
    var p = jam.playback;
    var d = p && jamDownload(p.current_track);
    if (d) { playJamBlob(d, p); jamRenderPlayback(); return; }
    if (p && p.current_track && isYouTubeId(jamTrackId(p.current_track))) {
      if (ytReady && yt) {
        jam.applying = true;
        clearTimeout(jam.applyingTimer);
        try {
          yt.seekTo(Math.max(0, jamCurrentPosition() / 1000), true);
          if (p.is_playing) yt.playVideo();
        } catch (e) {}
        jam.applyingTimer = setTimeout(function () { jam.applying = false; }, 600);
      } else ensureYT();
    }
    jamRenderPlayback();
  }
  function jamPauseYT() {
    if (ytReady && yt && typeof yt.pauseVideo === 'function') {
      jam.applying = true;
      try { yt.pauseVideo(); } catch (e) {}
      clearTimeout(jam.applyingTimer);
      jam.applyingTimer = setTimeout(function () { jam.applying = false; }, 400);
    }
  }
  function applyJamPlayback(p, action) {
    p = p || jam.playback;
    if (!jam.active) return;
    var t = p && p.current_track;
    if (!t) {
      jamPauseYT();
      if (jam.blobSha) { try { audio.pause(); audio.removeAttribute('src'); audio.load(); } catch (e) {} }
      jam.blobSha = ''; jam.ytVideoId = ''; jam.ytError = ''; jamRenderPlayback(); updateYtSlot(); return;
    }
    var id = jamTrackId(t);
    var download = jamDownload(t);
    if (download && download.blobSha) {
      playJamBlob(download, p); jamRenderPlayback(); updateYtSlot(); return;
    }
    if (jam.blobSha) {
      jam.blobSha = '';
      try { audio.pause(); audio.removeAttribute('src'); audio.load(); } catch (e) {}
    }
    if (!isYouTubeId(id)) {
      jamPauseYT(); jam.ytVideoId = ''; jam.ytError = ''; jamRenderPlayback(); updateYtSlot(); return;
    }
    var target = jamCurrentPosition();
    var changed = id !== jam.ytVideoId;
    if (changed) jam.ytError = '';
    jam.ytVideoId = id;
    jamRenderPlayback();
    updateYtSlot();
    if (!ytReady || !yt) { ensureYT(); return; }
    if (changed) {
      jam.applying = true;
      clearTimeout(jam.applyingTimer);
      jam.applyingTimer = setTimeout(function () { jam.applying = false; }, 1100);
      try { yt.loadVideoById({ videoId: id, startSeconds: Math.max(0, target / 1000) }); } catch (e) { toast('Could not start the video'); }
    } else if (action === 'seek' || action === 'sync') {
      var actual = target;
      try { actual = (yt.getCurrentTime ? yt.getCurrentTime() : target / 1000) * 1000; } catch (e) {}
      if (Math.abs(actual - target) > 1200) {
        jam.applying = true;
        try { yt.seekTo(Math.max(0, target / 1000), true); } catch (e) {}
        clearTimeout(jam.applyingTimer);
        jam.applyingTimer = setTimeout(function () { jam.applying = false; }, 500);
      }
    }
    try {
      if (p.is_playing) {
        if (jam.userWantsPlay) yt.playVideo();
        else if (changed) yt.pauseVideo();
      } else if (changed || action === 'pause' || action === 'sync') { yt.pauseVideo(); }
    } catch (e) {}
  }
  function jamOnYTState(ev) {
    if (jam.applying) return;
    var YTS = window.YT.PlayerState;
    if (ev.data === YTS.ENDED) return; // the host advances the queue
    if (ev.data === YTS.PAUSED) {
      if (jam.userWantsPlay && jamCanControl() && jam.playback && jam.playback.is_playing) jamAction('pause');
    }
  }
  function jamOnYTError(ev) {
    jam.ytError = ytErrorMessage(ev && ev.data);
    jamRenderPlayback();
  }

  // ---------- Jam rendering ----------
  function jamRenderView() {
    if (jam.active) return;
    var jn = $('jam-name');
    if (jn && !jn.value) {
      var saved = '';
      try { saved = localStorage.getItem(JAM_NAME_KEY) || ''; } catch (e) {}
      jn.value = saved || (state.account && (state.account.displayName || state.account.username)) || '';
    }
  }
  function renderJamView() {
    if (jam.active) { jamRenderAll(); } else { jamRenderView(); scanJamNearby(); }
  }
  function jamRenderMeta() {
    $('jam-room-pill').textContent = jam.code ? 'Room ' + jam.code : 'Room';
  }
  function jamRenderAll() {
    jamRenderMeta();
    jamRenderPlayback();
    jamRenderMode();
    jamRenderQueue();
    jamRenderPeople();
    jamRenderChat(true);
  }
  function jamRenderPlayback() {
    if (!jam.active) return;
    var p = jam.playback;
    var t = p && p.current_track;
    var art = $('jam-art'), ph = $('jam-art-ph');
    var enableBtn = $('jam-enable'), empty = $('jam-stage-empty');
    var playBtn = $('jam-play');
    if (!t) {
      $('jam-now-label').textContent = 'Waiting for the host';
      $('jam-title').textContent = 'Nothing playing yet';
      $('jam-artist').textContent = 'The room will start when the host presses play.';
      if (art) art.hidden = true;
      if (ph) ph.hidden = false;
      if (empty) empty.classList.add('hidden');
      if (enableBtn) enableBtn.classList.add('hidden');
      if (playBtn) playBtn.textContent = '\u25b6';
      $('jam-pos').textContent = '0:00';
      $('jam-dur').textContent = '0:00';
      $('jam-seek').value = '0';
      return;
    }
    var id = jamTrackId(t);
    var isYt = isYouTubeId(id);
    var hasDownload = !!jamDownload(t);
    $('jam-now-label').textContent = p.is_playing ? 'Now playing' : 'Paused';
    $('jam-title').textContent = t.title || 'Unknown track';
    $('jam-artist').textContent = (t.artist || 'Unknown artist') + (t.album ? ' \u00b7 ' + t.album : '');
    var artUrl = t.artwork_url || t.artworkUrl || (isYt ? 'https://i.ytimg.com/vi/' + id + '/mqdefault.jpg' : '');
    if (art && ph) {
      if (artUrl) {
        if (art.getAttribute('src') !== artUrl) art.src = artUrl;
        art.hidden = false; ph.hidden = true;
        art.onerror = function () { art.hidden = true; ph.hidden = false; };
      } else { art.hidden = true; ph.hidden = false; }
    }
    if (playBtn) playBtn.textContent = p.is_playing ? '\u275a\u275a' : '\u25b6';
    var dur = Number(t.duration_ms) || 0;
    $('jam-dur').textContent = dur > 0 ? fmtTime(dur) : '--:--';
    if (empty) {
      if (!isYt && !hasDownload) {
        empty.textContent = 'This track is not available in your synced downloads or on YouTube.';
        empty.classList.remove('hidden');
      } else if (!hasDownload && jam.ytError) {
        empty.textContent = jam.ytError + '. The host device still plays it.';
        empty.classList.remove('hidden');
      } else empty.classList.add('hidden');
    }
    if (enableBtn) {
      var showEnable = (hasDownload || (isYt && !jam.ytError)) &&
        (!jam.userWantsPlay || (!hasDownload && !ytReady));
      enableBtn.classList.toggle('hidden', !showEnable);
    }
  }
  function jamRenderMode() {
    if (!jam.active) return;
    var mode = jamRoomMode();
    var can = jamCanControl();
    var pill = $('jam-mode-pill');
    if (pill) pill.textContent = (can ? 'You can control' : 'Host controls') + ' \u00b7 ' + (mode === 'collaborative' ? 'Open DJ' : 'Host only');
    var t = jam.playback && jam.playback.current_track;
    $('jam-seek').disabled = !can || !t;
    $('jam-play').disabled = !t;
    $('jam-prev').disabled = !can || !t;
    $('jam-next').disabled = !can || !t;
  }
  function jamRenderQueue() {
    if (!jam.active) return;
    var box = $('jam-queue');
    clear(box);
    var up = jam.queue || [];
    $('jam-queue-count').textContent = String(up.length);
    if (!up.length) { box.appendChild(el('div', 'msg sys', 'The host hasn\u2019t shared a queue yet.')); return; }
    up.forEach(function (t, i) {
      var row = el('div', 'track');
      row.appendChild(el('span', 'track-num', String(i + 1).padStart(2, '0')));
      var body = el('div', 'track-body');
      body.appendChild(el('div', 'track-title', t.title || 'Unknown'));
      body.appendChild(el('div', 'track-artist', t.artist || ''));
      row.appendChild(body);
      box.appendChild(row);
    });
  }
  function jamRenderPeople() {
    if (!jam.active) return;
    var box = $('jam-people');
    clear(box);
    if (!jam.people.length) { box.appendChild(el('div', 'msg sys', 'Nobody here yet.')); }
    else {
      var sorted = jam.people.slice().sort(function (a, b) { return (b.is_host ? 2 : 0) + (b.is_cohost ? 1 : 0) - ((a.is_host ? 2 : 0) + (a.is_cohost ? 1 : 0)); });
      sorted.forEach(function (p) {
        var row = el('div', 'person');
        row.appendChild(el('span', 'dot'));
        row.appendChild(el('span', '', (p.name || 'Listener') + (p.user_id === jam.me.id ? ' (you)' : '')));
        if (p.is_host || p.is_cohost) row.appendChild(el('span', 'tag', p.is_cohost ? 'Co-host' : 'Host'));
        box.appendChild(row);
      });
    }
    $('jam-people-count').textContent = String(jam.people.length);
  }
  function jamRenderChat(scroll) {
    if (!jam.active) return;
    var box = $('jam-chat');
    clear(box);
    if (!jam.chat.length) { box.appendChild(el('div', 'msg sys', 'No messages yet. Say hi.')); return; }
    jam.chat.slice(-120).forEach(function (m) {
      var row = el('div', 'msg');
      row.appendChild(el('b', '', (m.user_name || 'Listener') + ': '));
      row.appendChild(document.createTextNode(m.text || ''));
      box.appendChild(row);
    });
    if (scroll) box.scrollTop = box.scrollHeight;
  }
  function updateJamTick() {
    if (!jam.active) return;
    var p = jam.playback;
    var t = p && p.current_track;
    if (!t) return;
    var dur = Number(t.duration_ms) || 0;
    var pos = jamCurrentPosition();
    $('jam-pos').textContent = fmtTime(pos);
    var seek = $('jam-seek');
    if (seek && !seek._dragging) seek.value = String(dur > 0 ? Math.round(Math.min(1, Math.max(0, pos / dur)) * 1000) : 0);
  }

  // ---------------------------------------------------------------------------
  // Auth actions
  // ---------------------------------------------------------------------------
  function submitAuth(e) {
    if (e) e.preventDefault();
    var register = state.authMode === 'register';
    var username = ($('auth-username').value || '').trim().toLowerCase();
    var password = $('auth-password').value || '';
    var deviceName = ($('auth-device').value || '').trim() || defaultDeviceName();
    var displayName = ($('auth-display').value || '').trim();
    showAuthError('');
    if (!username) { showAuthError('Enter your Onyx username.'); return; }
    if (!password) { showAuthError('Enter your Onyx password.'); return; }
    if (register && password.length < 8) { showAuthError('Passwords need at least 8 characters.'); return; }
    var btn = $('auth-submit');
    btn.disabled = true;
    var prevText = btn.textContent;
    btn.textContent = register ? 'Creating account\u2026' : 'Signing in\u2026';
    var body = { username: username, password: password, deviceName: deviceName, platform: detectPlatform() };
    if (register) { body.displayName = displayName || username; }
    api(register ? '/api/v1/register' : '/api/v1/login', { method: 'POST', body: body, noAuth: true }).then(function (session) {
      state.session = session;
      state.account = session.account; state.device = session.device; state.devices = session.devices || null;
      state.platform = detectPlatform();
      state.docs = newDocs(); state.cursor = 0; state.hydrated = false; state.selectedPlaylistId = null; state.selectedPlaylist = null;
      storeSession();
      $('auth-password').value = '';
      var jn = $('jam-name');
      if (jn) jn.value = (session.account && (session.account.displayName || session.account.username)) || '';
      var params = new URLSearchParams(location.search);
      var jamParam = (params.get('jam') || '').replace(/[^A-Za-z0-9]/g, '').toUpperCase().slice(0, 12);
      state.currentView = jamParam ? 'jam' : 'library';
      if (jamParam) $('jam-code').value = jamParam;
      renderViews();
      showView(state.currentView);
      setSyncStatus('syncing');
      startEvents();
      validateSession();
      // Warm up the YouTube IFrame API now so the first play click starts
      // instantly inside the user gesture instead of waiting for the API.
      setTimeout(ensureYT, 600);
      toast(register ? 'Account created \u2014 syncing your library' : 'Welcome back, ' + ((session.account && (session.account.displayName || session.account.username)) || username));
    }).catch(function (err) {
      showAuthError(err && err.message ? err.message : 'Could not sign in');
    }).then(function () {
      btn.disabled = false;
      btn.textContent = prevText;
    });
  }
  function signOut(message) {
    jamLeave(true);
    stopEvents();
    clearTimeout(syncTimer); clearTimeout(snapshotTimer);
    if (player.current) { pauseLocal(); }
    player.queue = []; player.index = -1; player.current = null; player.playing = false; player.kind = null;
    try { audio.pause(); audio.removeAttribute('src'); } catch (e) {}
    if (ytReady && yt && typeof yt.stopVideo === 'function') { try { yt.stopVideo(); } catch (e) {} }
    state.session = null; state.account = null; state.device = null; state.devices = null;
    state.docs = newDocs(); state.cursor = 0; state.hydrated = false;
    state.playlists = []; state.downloads = []; state.dlIndex = {}; state.selectedPlaylistId = null; state.selectedPlaylist = null;
    state.lastSyncAt = 0; state.currentView = 'library';
    try { localStorage.removeItem(SESSION_KEY); } catch (e) {}
    idb.del('snapshot');
    document.body.classList.remove('has-player', 'library-tracks');
    renderViews();
    state.authMode = 'login'; renderAuth();
    showAuthError(message || '');
    showView('auth');
  }

  // ---------------------------------------------------------------------------
  // Events
  // ---------------------------------------------------------------------------
  function bindSeek(el, onSeek) {
    if (!el) return;
    function start() { el._dragging = true; }
    function end() { el._dragging = false; }
    on(el, 'pointerdown', start); on(el, 'touchstart', start, { passive: true }); on(el, 'mousedown', start);
    ['pointerup', 'pointercancel', 'touchend', 'touchcancel', 'mouseup', 'blur'].forEach(function (ev) { on(el, ev, end); });
    on(el, 'change', function () { el._dragging = false; onSeek(Number(el.value) / 1000); });
  }
  function bindEvents() {
    audio = $('audio');

    // Auth
    on($('auth-tab-login'), 'click', function () { state.authMode = 'login'; renderAuth(); showAuthError(''); });
    on($('auth-tab-register'), 'click', function () { state.authMode = 'register'; renderAuth(); showAuthError(''); });
    on($('auth-form'), 'submit', submitAuth);
    on($('auth-device'), 'focus', function () { if (!$('auth-device').value) $('auth-device').value = defaultDeviceName(); });

    // Tabs & brand
    Array.prototype.forEach.call(document.querySelectorAll('.tab'), function (t) {
      on(t, 'click', function () { showView(t.getAttribute('data-tab')); });
    });
    on($('brand-link'), 'click', function (e) { e.preventDefault(); if (state.session) showView('library'); else if (jam.active) showView('jam'); });

    // Library
    on($('playlist-filter'), 'input', function (e) { state.playlistFilter = e.target.value || ''; renderPlaylistList(); });
    on($('track-filter'), 'input', function (e) { state.trackFilter = e.target.value || ''; state.trackLimit = TRACK_PAGE; renderPlaylistDetail(); });
    on($('playlist-list'), 'click', function (e) {
      var item = e.target.closest ? e.target.closest('.pl-item') : null;
      if (!item) return;
      selectPlaylist(item.getAttribute('data-id'), { scrollTop: true });
    });
    on($('back-to-playlists'), 'click', function () {
      // Go back to the playlist list on mobile without forgetting the selection.
      state.mobileShowTracks = false;
      document.body.classList.remove('library-tracks');
    });
    on($('refresh-lib'), 'click', function () { if (state.session) { toast('Syncing library\u2026'); syncLibrary(false); } });
    on($('account-sync'), 'click', function () { if (state.session) { toast('Syncing library\u2026'); syncLibrary(false); } });
    on($('play-all'), 'click', function () { if (state.selectedPlaylist) playPlaylist(state.selectedPlaylist, false, firstPlayableIndex(state.selectedPlaylist)); });
    on($('shuffle-all'), 'click', function () { if (state.selectedPlaylist) playPlaylist(state.selectedPlaylist, true, 0); });
    on($('show-more-tracks'), 'click', function () { state.trackLimit += TRACK_PAGE; renderPlaylistDetail(); });
    on($('track-list'), 'click', function (e) {
      var add = e.target.closest ? e.target.closest('[data-add]') : null;
      var pl = state.selectedPlaylist;
      if (!pl) return;
      if (add) {
        e.stopPropagation();
        var ai = Number(add.getAttribute('data-add'));
        if (pl.tracks[ai]) addToQueue(pl.tracks[ai]);
        return;
      }
      var row = e.target.closest ? e.target.closest('.track-row') : null;
      if (!row) return;
      var idx = Number(row.getAttribute('data-idx'));
      var enr = enrichTrack(pl.tracks[idx]);
      if (!isPlayable(enr)) {
        toast(enr.blobSha ? 'Could not load this track' : 'This track has no YouTube link or Hub download, so it only plays in Onyx apps');
        return;
      }
      playTracks(pl.tracks, idx, pl.title);
    });
    on($('track-list'), 'keydown', function (e) {
      if (e.key !== 'Enter' && e.key !== ' ') return;
      if (!e.target.classList || !e.target.classList.contains('track-row')) return;
      e.preventDefault();
      e.target.click();
    });

    // Downloads
    on($('play-downloads'), 'click', function () { playDownloads(0); });
    on($('show-more-downloads'), 'click', function () { state.downloadLimit += DOWNLOAD_PAGE; renderDownloads(); });
    on($('downloads-list'), 'click', function (e) {
      var add = e.target.closest ? e.target.closest('[data-dl-add]') : null;
      if (add) {
        e.stopPropagation();
        var ai = Number(add.getAttribute('data-dl-add'));
        if (state.downloads[ai]) addToQueue(downloadToTrack(state.downloads[ai]));
        return;
      }
      var row = e.target.closest ? e.target.closest('.track-row') : null;
      if (!row) return;
      playDownloads(Number(row.getAttribute('data-dl')));
    });
    on($('downloads-list'), 'keydown', function (e) {
      if (e.key !== 'Enter' && e.key !== ' ') return;
      if (!e.target.classList || !e.target.classList.contains('track-row')) return;
      e.preventDefault();
      e.target.click();
    });

    // Account
    on($('account-signout'), 'click', function () { signOut(''); });
    on($('device-list'), 'click', function (e) {
      var btn = e.target.closest ? e.target.closest('[data-remove-device]') : null;
      if (!btn) return;
      var id = btn.getAttribute('data-remove-device');
      if (!window.confirm('Remove this device from your Onyx account? It will need to sign in again.')) return;
      api('/api/v1/devices/' + encodeURIComponent(id), { method: 'DELETE' }).then(function () {
        toast('Device removed'); refreshMe();
      }).catch(function (err) { toast(err.message || 'Could not remove device'); });
    });

    // Player
    on($('btn-play'), 'click', togglePlay);
    on($('btn-prev'), 'click', prevTrack);
    on($('btn-next'), 'click', function () { nextTrack(false); });
    on($('btn-shuffle'), 'click', function () { player.shuffle = !player.shuffle; updateModeButtons(); toast(player.shuffle ? 'Shuffle on' : 'Shuffle off'); });
    on($('btn-repeat'), 'click', function () {
      player.repeat = player.repeat === 'off' ? 'all' : player.repeat === 'all' ? 'one' : 'off';
      updateModeButtons(); toast('Repeat: ' + (player.repeat === 'off' ? 'off' : player.repeat === 'all' ? 'queue' : 'one track'));
    });
    bindSeek($('seek'), function (frac) { seekTo(frac * localDurationMs()); });
    on($('volume'), 'input', function (e) {
      state.volume = Math.max(0, Math.min(1, Number(e.target.value) / 100));
      if (state.volume > 0) state.muted = false;
      try { localStorage.setItem(VOLUME_KEY, String(state.volume)); } catch (err) {}
      applyVolume();
    });
    on($('btn-mute'), 'click', function () {
      state.muted = !state.muted;
      applyVolume();
      toast(state.muted ? 'Muted' : 'Sound on');
    });
    on($('btn-lyrics'), 'click', function () {
      var drawer = $('lyrics-drawer');
      $('queue-drawer').classList.add('hidden');
      drawer.classList.toggle('hidden');
      if (!drawer.classList.contains('hidden')) { renderWebLyrics(); updateWebLyrics(enginePositionMs()); }
    });
    on($('lyrics-close'), 'click', function () { $('lyrics-drawer').classList.add('hidden'); });
    on($('btn-queue'), 'click', function () {
      $('lyrics-drawer').classList.add('hidden');
      var d = $('queue-drawer');
      d.classList.toggle('hidden');
      if (!d.classList.contains('hidden')) updateQueueDrawer();
    });
    on($('queue-close'), 'click', function () { $('queue-drawer').classList.add('hidden'); });
    on($('queue-list'), 'click', function (e) {
      var item = e.target.closest ? e.target.closest('.q-item') : null;
      if (!item) return;
      playAt(Number(item.getAttribute('data-q')));
    });

    // Audio element events
    on(audio, 'playing', function () { if (!jam.active && player.kind === 'audio') { player.errorFor = null; player.errorStreak = 0; if (!player.playing) markPlaying(true); } });
    on(audio, 'pause', function () { if (!jam.active && player.kind === 'audio' && player.playing) markPlaying(false); });
    on(audio, 'ended', function () { if (!jam.active && player.kind === 'audio') handleTrackEnded(); });
    on(audio, 'error', function () {
      if (jam.active || player.kind !== 'audio' || !player.current) return;
      onPlaybackError('Hub audio file could not be loaded');
    });
    on(audio, 'loadedmetadata', function () { if (!jam.active) updateLocalTick(); });

    // Jam
    on($('jam-join-form'), 'submit', function (e) {
      e.preventDefault();
      joinJam($('jam-code').value, $('jam-name').value);
    });
    on($('jam-nearby-refresh'), 'click', function () { jam.nearbyAutoJoined = {}; scanJamNearby(); });
    on($('jam-code'), 'input', function (e) { e.target.value = String(e.target.value || '').toUpperCase().replace(/[^A-Z0-9]/g, '').slice(0, 12); });
    on($('jam-leave'), 'click', function () { jamLeave(false); });
    on($('jam-enable'), 'click', jamEnableAudio);
    on($('jam-play'), 'click', function () {
      var playing = jam.playback && jam.playback.is_playing;
      if (!jam.userWantsPlay && !playing) jamEnableAudio();
      jamAction(playing ? 'pause' : 'play');
    });
    on($('jam-prev'), 'click', function () { jamAction('skip_prev'); });
    on($('jam-next'), 'click', function () { jamAction('skip_next'); });
    bindSeek($('jam-seek'), function (frac) {
      var t = jam.playback && jam.playback.current_track;
      if (!t) return;
      var dur = Number(t.duration_ms) || 0;
      jamAction('seek', { position_ms: dur > 0 ? Math.round(dur * frac) : 0 });
    });
    on($('jam-chat-form'), 'submit', function (e) {
      e.preventDefault();
      var input = $('jam-chat-input');
      var text = (input.value || '').trim();
      if (!text) return;
      if (jamSend('send_chat', { text: text })) input.value = '';
      else toast('Not connected');
    });

    // PWA install prompt
    window.addEventListener('beforeinstallprompt', function (e) {
      e.preventDefault();
      state.deferredInstall = e;
      var btn = $('install-btn'); if (btn) btn.classList.remove('hidden');
      if (state.currentView === 'account') renderAccount();
    });
    window.addEventListener('appinstalled', function () {
      state.deferredInstall = null;
      var btn = $('install-btn'); if (btn) btn.classList.add('hidden');
      toast('Onyx Web installed');
    });
    on($('install-btn'), 'click', promptInstall);
    on($('account-install'), 'click', promptInstall);

    // Network/visibility lifecycle
    window.addEventListener('online', function () { if (state.session) { syncLibrary(false); if (state.syncStatus === 'offline') setSyncStatus('ok'); } });
    window.addEventListener('offline', function () { setSyncStatus('offline'); });
    document.addEventListener('visibilitychange', function () {
      if (document.visibilityState === 'visible') {
        if (state.session && !jam.active) syncLibrary(false);
        if (jam.active && jam.joined && (!jam.ws || jam.ws.readyState > 1)) jamConnect();
      }
    });
    window.addEventListener('resize', updateYtSlot);
    window.addEventListener('scroll', updateYtSlot, true);
    window.addEventListener('keydown', function (e) {
      if (e.code === 'Space' && e.target === document.body) { e.preventDefault(); togglePlay(); }
    });
  }
  function promptInstall() {
    if (!state.deferredInstall) { toast('Use your browser menu \u2192 Install app / Add to Home Screen'); return; }
    var ev = state.deferredInstall;
    state.deferredInstall = null;
    try { ev.prompt(); } catch (e) {}
    var btn = $('install-btn'); if (btn) btn.classList.add('hidden');
    if (ev.userChoice && ev.userChoice.then) ev.userChoice.then(function () { if (state.currentView === 'account') renderAccount(); }).catch(function () {});
  }

  // ---------------------------------------------------------------------------
  // Timers
  // ---------------------------------------------------------------------------
  function tick() {
    updateYtSlot();
    if (jam.active) updateJamTick();
    else if (player.current) updateLocalTick();
  }
  function slowTick() {
    // 1) Presence beacon while a local track is playing
    if (state.session && player.current && player.playing && !jam.active) sendBeacon();
    // 2) Jam keepalive & drift correction
    if (jam.active && jam.joined) {
      if (Date.now() - jam.lastPingAt > 25000) { jam.lastPingAt = Date.now(); jamSend('ping', { client_time_ms: Date.now() }); }
      var p = jam.playback;
      if (p && p.current_track && p.is_playing && jam.userWantsPlay && jam.blobSha && audio.readyState >= 2) {
        if (Math.abs(audio.currentTime * 1000 - jamCurrentPosition()) > 1800) {
          try { audio.currentTime = jamCurrentPosition() / 1000; } catch (e) {}
        }
      }
      if (p && p.current_track && p.is_playing && jam.userWantsPlay && ytReady && yt && isYouTubeId(jam.ytVideoId) && !jam.applying) {
        var target = jamCurrentPosition();
        var actual = target;
        try { actual = (yt.getCurrentTime ? yt.getCurrentTime() : target / 1000) * 1000; } catch (e) {}
        if (Math.abs(actual - target) > 1800) {
          jam.applying = true;
          try { yt.seekTo(Math.max(0, target / 1000), true); } catch (e) {}
          clearTimeout(jam.applyingTimer);
          jam.applyingTimer = setTimeout(function () { jam.applying = false; }, 400);
        }
      }
    }
    // 3) Other devices' now playing while on the Devices view
    if (state.session && state.currentView === 'account') {
      otherNowCounter++;
      if (otherNowCounter % 2 === 0) refreshOtherNow();
    }
    // 4) Nearby Jam discovery while on the Jam join screen
    if (state.session && state.currentView === 'jam' && !jam.active && document.visibilityState === 'visible' &&
        Date.now() - (jam.lastNearbyScanAt || 0) >= 6000) {
      scanJamNearby();
    }
  }

  // ---------------------------------------------------------------------------
  // Bootstrap
  // ---------------------------------------------------------------------------
  function init() {
    audio = $('audio');
    state.authMode = 'login';
    state.session = readStoredSession();
    var dn = $('auth-device');
    if (dn) dn.placeholder = defaultDeviceName();
    bindEvents();
    initVolume();
    registerMediaSession();
    if (audio) audio.volume = state.volume;
    $('jam-name').placeholder = 'Listener';

    var params = new URLSearchParams(location.search);
    var jamParam = (params.get('jam') || params.get('code') || '').replace(/[^A-Za-z0-9]/g, '').toUpperCase().slice(0, 12);
    if (jamParam) $('jam-code').value = jamParam;
    try { var savedName = localStorage.getItem(JAM_NAME_KEY); if (savedName) $('jam-name').value = savedName; } catch (e) {}

    renderAuth();

    idb.open().then(function () {
      if (!state.session) {
        state.currentView = 'auth';
        renderViews();
        return;
      }
      state.platform = state.session.platform || detectPlatform();
      if (!state.account) state.account = state.session.account;
      if (!state.device) state.device = state.session.device;
      var jn = $('jam-name');
      if (jn && !jn.value) jn.value = (state.account && (state.account.displayName || state.account.username)) || '';
      return loadSnapshot().then(function () {
        rebuildLibrary();
        state.currentView = jamParam ? 'jam' : 'library';
        renderViews();
        showView(state.currentView);
        if (state.hydrated) setSyncStatus('ok');
        startEvents();
        validateSession();
        setTimeout(ensureYT, 900);
      });
    });

    setInterval(tick, 500);
    setInterval(slowTick, 5000);
    setInterval(function () {
      if (state.session && document.visibilityState === 'visible' && !jam.active && !state.syncing) syncLibrary(false);
    }, 60000);

    if ('serviceWorker' in navigator) {
      window.addEventListener('load', function () {
        navigator.serviceWorker.register('/app/sw.js').catch(function () {});
      });
    }
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();
})();
