//! Onyx Hub account + sync client.
//!
//! The desktop app and the Android app speak the same tiny HTTP/JSON protocol:
//! documents for playlists/settings/downloads and content-addressed blobs for
//! audio. Keeping this module self-contained means the Windows app can sync
//! without changing the playback/download engines.

use std::collections::{BTreeMap, HashMap};
use std::io::ErrorKind;
use std::net::{IpAddr, UdpSocket};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use reqwest::StatusCode;
use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};
use tokio::sync::Mutex as AsyncMutex;

use crate::storage::app_database::AppDatabase;
use crate::storage::download_manager::DownloadManager;
use crate::storage::playlists::{PlaylistRepository, StoredTrack};
use crate::storage::prefs::Prefs;
use crate::storage::secure_store::SecureStore;

const SESSION_KEY: &str = "onyx_hub_session_v1";
const STATE_FILE: &str = "onyx_sync_state.json";
const SETTING_SYNC_MUSIC: &str = "onyx_hub_sync_music";
const SETTING_WIFI_ONLY: &str = "onyx_hub_wifi_only";
const SETTING_ENABLED: &str = "onyx_hub_enabled";

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct OnyxAccount {
    pub id: String,
    pub username: String,
    pub display_name: String,
    pub created_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct OnyxDevice {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub created_at: i64,
    pub last_seen_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct OnyxSession {
    pub token: String,
    pub account: OnyxAccount,
    pub device: OnyxDevice,
    #[serde(default)]
    pub devices: Vec<OnyxDevice>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
struct StoredSession {
    base_url: String,
    session: OnyxSession,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct OnyxDoc {
    pub collection: String,
    pub id: String,
    #[serde(default)]
    pub rev: i64,
    pub updated_at: i64,
    #[serde(default)]
    pub device_id: String,
    #[serde(default)]
    pub deleted: bool,
    #[serde(default)]
    pub payload: Option<Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct PushResult {
    #[serde(default)]
    collection: String,
    #[serde(default)]
    id: String,
    #[serde(default)]
    status: String,
    #[serde(default)]
    updated_at: i64,
    #[serde(default)]
    deleted: bool,
    #[serde(default)]
    payload: Option<Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct PushResponse {
    #[serde(default)]
    results: Vec<PushResult>,
    #[serde(default)]
    cursor: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct ChangesResponse {
    #[serde(default)]
    changes: Vec<OnyxDoc>,
    #[serde(default)]
    cursor: i64,
    #[serde(default)]
    has_more: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct BlobInitResponse {
    #[serde(default)]
    exists: bool,
    #[serde(default)]
    upload_id: String,
}

#[derive(Debug, Clone, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct NearbyHub {
    #[serde(default)]
    name: String,
    #[serde(default)]
    urls: Vec<String>,
    #[serde(default)]
    pair: bool,
    #[serde(default)]
    code: String,
    #[serde(default)]
    account_name: String,
    #[serde(default)]
    username: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct PairCodeResponse {
    #[serde(default)]
    code: String,
    #[serde(default)]
    expires_at: i64,
    #[serde(default)]
    urls: Vec<String>,
    #[serde(default)]
    pair_uri: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct DocMeta {
    hash: String,
    updated_at: i64,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct PersistedSync {
    #[serde(default)]
    cursor: i64,
    #[serde(default)]
    meta: HashMap<String, DocMeta>,
    #[serde(default)]
    blob_map: HashMap<String, String>,
    #[serde(default)]
    served_downloads: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct OnyxStatus {
    pub base_url: String,
    pub signed_in: bool,
    pub account_name: String,
    pub username: String,
    pub device_name: String,
    pub last_sync_at: i64,
    pub cursor: i64,
    pub sync_music: bool,
    pub wifi_only: bool,
    pub enabled: bool,
    pub syncing: bool,
    pub message: String,
    pub error: Option<String>,
    pub pending_downloads: usize,
    pub devices: Vec<OnyxDevice>,
}

#[derive(Debug, Clone, Serialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct OnyxPairInfo {
    pub code: String,
    pub expires_at: i64,
    pub urls: Vec<String>,
    pub pair_uri: String,
}

#[derive(Clone)]
struct LocalDoc {
    key: String,
    doc: OnyxDoc,
    hash: String,
}

pub struct OnyxSyncService {
    app_support_dir: PathBuf,
    prefs: Arc<Prefs>,
    secure: Arc<SecureStore>,
    db: Arc<AppDatabase>,
    playlists: Arc<PlaylistRepository>,
    downloads: Arc<DownloadManager>,
    http: reqwest::Client,
    stored: Mutex<Option<StoredSession>>,
    sync: Mutex<PersistedSync>,
    status: Mutex<OnyxStatus>,
    started: AtomicBool,
    sync_lock: AsyncMutex<()>,
    last_nearby_enable: Mutex<i64>,
    last_host_attempt: Mutex<i64>,
    last_sync_written: Mutex<i64>,
}

impl OnyxSyncService {
    pub fn new(
        app_support_dir: PathBuf,
        prefs: Arc<Prefs>,
        secure: Arc<SecureStore>,
        db: Arc<AppDatabase>,
        playlists: Arc<PlaylistRepository>,
        downloads: Arc<DownloadManager>,
        http: reqwest::Client,
    ) -> Self {
        let stored = load_stored_session(&secure);
        let sync = load_sync_state(&app_support_dir);
        let status = build_status(&prefs, stored.as_ref(), &sync);
        Self {
            app_support_dir,
            prefs,
            secure,
            db,
            playlists,
            downloads,
            http,
            stored: Mutex::new(stored),
            sync: Mutex::new(sync),
            status: Mutex::new(status),
            started: AtomicBool::new(false),
            sync_lock: AsyncMutex::new(()),
            last_nearby_enable: Mutex::new(0),
            last_host_attempt: Mutex::new(0),
            last_sync_written: Mutex::new(0),
        }
    }

    pub fn start(self: &Arc<Self>) {
        if self.started.swap(true, Ordering::SeqCst) {
            return;
        }
        let service = Arc::clone(self);
        tauri::async_runtime::spawn(async move {
            // Idle polling used to run every 6 seconds forever, even when the
            // app was in the tray and nothing changed, rewriting prefs/sync
            // state each pass. A 12 s cadence plus exponential backoff on
            // failures keeps sync responsive without waking the disk/network
            // dozens of times a minute.
            let mut backoff_secs: u64 = 12;
            loop {
                let signed_in = service
                    .stored
                    .lock()
                    .map(|guard| guard.is_some())
                    .unwrap_or(false);
                let mut ok = true;
                if !signed_in {
                    // This PC may be the one running Onyx Hub. Adopt its owner
                    // account through the loopback host endpoint so a wiped Hub
                    // database cannot leave the desktop asking for an account.
                    let due = service
                        .last_host_attempt
                        .lock()
                        .map(|last| now_millis() - *last > 15_000)
                        .unwrap_or(true);
                    if due {
                        if let Ok(mut last) = service.last_host_attempt.lock() {
                            *last = now_millis();
                        }
                        let _ = service.claim_host_session().await;
                    }
                }
                let signed_in = service
                    .stored
                    .lock()
                    .map(|guard| guard.is_some())
                    .unwrap_or(false);
                if signed_in && service.prefs.get_bool(SETTING_ENABLED).unwrap_or(true) {
                    if let Err(error) = service.sync_once().await {
                        ok = false;
                        crate::storage::diagnostics_log::DiagnosticsLog::detail(&format!(
                            "onyx sync pass failed: {error}"
                        ));
                    }
                }
                if ok {
                    backoff_secs = 12;
                } else {
                    backoff_secs = (backoff_secs * 2).min(60);
                }
                tokio::time::sleep(Duration::from_secs(backoff_secs)).await;
            }
        });
    }

    pub fn status(&self) -> OnyxStatus {
        self.refresh_status();
        self.status.lock().map(|s| s.clone()).unwrap_or_default()
    }

    pub fn set_sync_music(&self, enabled: bool) {
        self.prefs.set_bool(SETTING_SYNC_MUSIC, enabled);
        self.refresh_status();
    }

    pub fn set_wifi_only(&self, enabled: bool) {
        self.prefs.set_bool(SETTING_WIFI_ONLY, enabled);
        self.refresh_status();
    }

    pub fn set_enabled(&self, enabled: bool) {
        self.prefs.set_bool(SETTING_ENABLED, enabled);
        self.refresh_status();
    }

    pub async fn register(
        &self,
        base_url: &str,
        username: &str,
        password: &str,
        display_name: &str,
    ) -> Result<OnyxStatus, String> {
        let base = normalize_base_url(base_url);
        if base.is_empty() {
            return Err("Enter your PC's Onyx Hub address".into());
        }
        let body = json!({
            "username": username.trim(),
            "password": password,
            "displayName": if display_name.trim().is_empty() { username.trim() } else { display_name.trim() },
            "deviceName": device_name(),
            "platform": "windows",
        });
        let session: OnyxSession = self
            .post_json(&base, "/api/v1/register", None, &body)
            .await
            .map_err(|e| e.to_string())?;
        self.save_session(&base, session);
        Ok(self.status())
    }

    pub async fn login(
        &self,
        base_url: &str,
        username: &str,
        password: &str,
    ) -> Result<OnyxStatus, String> {
        let base = normalize_base_url(base_url);
        if base.is_empty() {
            return Err("Enter your PC's Onyx Hub address".into());
        }
        let body = json!({
            "username": username.trim(),
            "password": password,
            "deviceName": device_name(),
            "platform": "windows",
        });
        let session: OnyxSession = self
            .post_json(&base, "/api/v1/login", None, &body)
            .await
            .map_err(|e| e.to_string())?;
        self.save_session(&base, session);
        Ok(self.status())
    }

    pub fn sign_out(&self) {
        self.secure.delete(SESSION_KEY);
        if let Ok(mut guard) = self.stored.lock() {
            *guard = None;
        }
        if let Ok(mut guard) = self.sync.lock() {
            *guard = PersistedSync::default();
        }
        let _ = save_sync_state(&self.app_support_dir, &PersistedSync::default());
        self.refresh_status();
    }

    /// Pair this PC with an Onyx account on another PC/phone/Quest using an
    /// 8-digit code that device generated.
    pub async fn claim_pair(&self, base_url: &str, code: &str) -> Result<OnyxStatus, String> {
        let base = normalize_base_url(base_url);
        if base.is_empty() {
            return Err("Enter the Hub address shown on the other device".into());
        }
        let code: String = code.chars().filter(|c| c.is_ascii_digit()).collect();
        if code.len() != 8 {
            return Err("Enter the 8-digit pairing code".into());
        }
        let body = json!({
            "code": code,
            "deviceName": device_name(),
            "platform": "windows",
        });
        let session: OnyxSession = self
            .post_json(&base, "/api/v1/pair/claim", None, &body)
            .await
            .map_err(friendly_error)?;
        self.save_session(&base, session);
        let _ = self.sync_once().await;
        Ok(self.status())
    }

    /// Find a signed-in Onyx Hub on the local Wi-Fi and pair this PC with it.
    pub async fn quick_pair(&self) -> Result<OnyxStatus, String> {
        let discovered = tokio::task::spawn_blocking(discover_nearby_hub)
            .await
            .ok()
            .flatten()
            .ok_or_else(|| {
                "No nearby Onyx Hub. Keep both devices on the same Wi-Fi, or use the address and code."
                    .to_string()
            })?;
        if !discovered.pair || discovered.code.is_empty() {
            return Err(if discovered.account_name.is_empty() {
                "Onyx Hub is nearby, but it has no account yet. Create the account on the original device first.".into()
            } else {
                format!(
                    "Onyx Hub is nearby for {}, but nearby pairing is not enabled. Use its address and code.",
                    discovered.account_name
                )
            });
        }
        let mut urls: Vec<String> = discovered
            .urls
            .iter()
            .map(|u| normalize_base_url(u))
            .filter(|u| !u.is_empty())
            .collect();
        urls.sort_by_key(|u| server_url_priority(u));
        if urls.is_empty() {
            return Err("Onyx Hub replied without an address".into());
        }
        let body = json!({
            "code": discovered.code,
            "deviceName": device_name(),
            "platform": "windows",
        });
        let mut last_error = String::new();
        for base in urls {
            match self
                .post_json::<OnyxSession>(&base, "/api/v1/pair/claim", None, &body)
                .await
            {
                Ok(session) => {
                    self.save_session(&base, session);
                    let _ = self.sync_once().await;
                    return Ok(self.status());
                }
                Err(error) => last_error = error,
            }
        }
        Err(if last_error.is_empty() {
            "Onyx Hub replied, but none of its addresses are reachable".into()
        } else {
            last_error
        })
    }

    pub async fn pair_info(&self) -> Result<OnyxPairInfo, String> {
        let (base, token) = self
            .credentials()
            .ok_or_else(|| "Sign in first".to_string())?;
        let response: PairCodeResponse = self
            .post_json(&base, "/api/v1/pair/start", Some(&token), &json!({}))
            .await
            .map_err(|e| e.to_string())?;
        Ok(OnyxPairInfo {
            code: response.code,
            expires_at: response.expires_at,
            urls: response.urls,
            pair_uri: response.pair_uri,
        })
    }

    /// Runs right before a desktop update installer is launched: saves the PC's
    /// desktop logs as a diagnostics zip on the paired Hub first, then resets the
    /// local session/crash logs so the next version starts clean. If the Hub is
    /// unreachable the logs are kept (never lost). Returns true when the bundle
    /// was stored on the Hub and local logs were reset.
    pub async fn backup_and_reset_logs_before_update(&self, target_version: &str) -> bool {
        use crate::storage::diagnostics_log::DiagnosticsLog;
        DiagnosticsLog::info(&format!(
            "pre-update log backup started target={target_version} from={}",
            crate::models::app_info::APP_VERSION
        ));
        let Some((base, token)) = self.credentials() else {
            DiagnosticsLog::info("pre-update log backup skipped: desktop is not signed in to a Hub; local logs kept");
            return false;
        };
        let bundle = match DiagnosticsLog::build_bundle(target_version) {
            Ok(bytes) => bytes,
            Err(error) => {
                DiagnosticsLog::info(&format!(
                    "pre-update log backup failed: could not build bundle ({error}); local logs kept"
                ));
                return false;
            }
        };
        let bytes_len = bundle.len();
        let url = format!("{}/api/v1/diagnostics", base.trim_end_matches('/'));
        let response = self
            .http
            .post(&url)
            .bearer_auth(&token)
            .header("Content-Type", "application/zip")
            .timeout(std::time::Duration::from_secs(45))
            .body(bundle)
            .send()
            .await;
        match response {
            Ok(resp) if resp.status().is_success() => {
                let reset = DiagnosticsLog::reset_logs();
                DiagnosticsLog::info(&format!(
                    "pre-update logs saved to Hub ({bytes_len} bytes); local logs reset={reset} target={target_version}"
                ));
                reset
            }
            Ok(resp) => {
                DiagnosticsLog::info(&format!(
                    "pre-update log backup failed: Hub returned HTTP {}; local logs kept",
                    resp.status()
                ));
                false
            }
            Err(error) => {
                DiagnosticsLog::info(&format!(
                    "pre-update log backup failed: {error}; local logs kept"
                ));
                false
            }
        }
    }

    pub async fn sync_now(&self) -> Result<OnyxStatus, String> {
        self.sync_once().await?;
        Ok(self.status())
    }

    /// Live playback beacon from another device (normally the phone). This is
    /// a small GET against the Hub's in-memory endpoint, not a sync document.
    pub async fn remote_now_playing(&self) -> Option<Value> {
        let (base, token) = self.credentials()?;
        self.get_json::<Value>(&base, "/api/v1/playback/now", &token)
            .await
            .ok()
    }

    /// Loopback-only adoption of the Hub owner account. Every other device
    /// pairs with a code; this exists so the PC that runs the Hub can never be
    /// locked out by a reset data directory.
    async fn claim_host_session(&self) -> Result<(), String> {
        let base = normalize_base_url("http://127.0.0.1:3769");
        let body = json!({
            "deviceName": device_name(),
            "platform": "windows",
        });
        let session: OnyxSession = self
            .post_json(&base, "/api/v1/host/session", None, &body)
            .await
            .map_err(|e| e.to_string())?;
        self.save_session(&base, session);
        Ok(())
    }

    async fn sync_once(&self) -> Result<(), String> {
        let _guard = self.sync_lock.lock().await;
        let Some((base, token)) = self.credentials() else {
            self.refresh_status();
            return Ok(());
        };
        self.enable_nearby_pairing(&base, &token).await;
        self.set_syncing(true, "Checking for changes…", None);
        if let Err(error) = self.pull(&base, &token).await {
            if is_unauthorized_error(&error) {
                self.set_syncing(false, "Reconnecting to this PC's Hub…", None);
                let _ = self.claim_host_session().await;
                return Err(error);
            }
            self.set_syncing(false, "Will retry automatically", Some(error.clone()));
            return Err(error);
        }
        if let Err(error) = self.push(&base, &token).await {
            if is_unauthorized_error(&error) {
                self.set_syncing(false, "Reconnecting to this PC's Hub…", None);
                let _ = self.claim_host_session().await;
                return Err(error);
            }
            self.set_syncing(false, "Will retry automatically", Some(error.clone()));
            return Err(error);
        }
        if self.prefs.get_bool(SETTING_SYNC_MUSIC).unwrap_or(true) {
            if let Err(error) = self.sync_audio(&base, &token).await {
                self.set_syncing(false, "Music sync will retry", Some(error));
                return Ok(());
            }
        }
        // Writing this pref rewrites shared_preferences.json; once a minute is
        // plenty for a "last synced" label and avoids a disk write every pass.
        let now = now_millis();
        let due = self
            .last_sync_written
            .lock()
            .map(|mut last| {
                if now - *last >= 60_000 {
                    *last = now;
                    true
                } else {
                    false
                }
            })
            .unwrap_or(true);
        if due {
            self.prefs.set_int("onyx_hub_last_sync_at", now);
        }
        crate::storage::diagnostics_log::DiagnosticsLog::detail("onyx sync pass completed");
        self.set_syncing(false, "Synced just now", None);
        self.refresh_status();
        Ok(())
    }

    /// Marks this account as the Quick Pair target for phones on the same
    /// Wi-Fi. Refreshed every few minutes; failing here never blocks sync.
    async fn enable_nearby_pairing(&self, base: &str, token: &str) {
        let now = now_millis();
        let due = self
            .last_nearby_enable
            .lock()
            .map(|last| now - *last > 4 * 60 * 1000)
            .unwrap_or(false);
        if !due {
            return;
        }
        let result: Result<Value, String> = self
            .post_json(base, "/api/v1/pair/nearby/enable", Some(token), &json!({}))
            .await;
        if result.is_ok() {
            if let Ok(mut last) = self.last_nearby_enable.lock() {
                *last = now;
            }
        }
    }

    async fn pull(&self, base: &str, token: &str) -> Result<(), String> {
        let (mut since, mut meta) = {
            let sync = self.sync.lock().map_err(|_| "sync state lock".to_string())?;
            (sync.cursor, sync.meta.clone())
        };
        let device_id = self.device_id();
        let mut pulled = 0usize;
        let mut state_changed = false;
        loop {
            let path = format!("/api/v1/sync/changes?since={since}&limit=500");
            let response: ChangesResponse = self
                .get_json(base, &path, token)
                .await
                .map_err(|e| e.to_string())?;
            let previous_since = since;
            for doc in &response.changes {
                let key = doc_key(doc);
                if !doc.device_id.is_empty() && doc.device_id == device_id {
                    // Echo of our own push. The Hub canonicalizes payloads, so
                    // replacing the local hash with the server copy's hash made
                    // the next push look changed and re-uploaded the whole doc.
                    // Keep the hash we stored when pushing; only seed meta when
                    // we have never seen this document.
                    if !meta.contains_key(&key) {
                        meta.insert(
                            key,
                            DocMeta {
                                hash: payload_hash(doc.payload.as_ref()),
                                updated_at: doc.updated_at,
                            },
                        );
                        state_changed = true;
                    }
                    continue;
                }
                if let Some(previous) = meta.get(&key) {
                    if doc.updated_at < previous.updated_at {
                        continue;
                    }
                }
                self.apply_remote(base, token, doc).await?;
                meta.insert(
                    key,
                    DocMeta {
                        hash: payload_hash(doc.payload.as_ref()),
                        updated_at: doc.updated_at,
                    },
                );
                pulled += 1;
                state_changed = true;
            }
            since = response.cursor;
            if since != previous_since {
                state_changed = true;
            }
            if state_changed {
                if let Ok(mut sync) = self.sync.lock() {
                    sync.cursor = since;
                    sync.meta = meta.clone();
                }
                // Only touch onyx_sync_state.json when something actually
                // moved; an empty poll used to rewrite the file every pass.
                let _ = self.persist_sync();
            }
            if !response.has_more {
                break;
            }
        }
        if pulled > 0 {
            self.set_syncing(true, &format!("{pulled} changes from your other devices"), None);
        }
        Ok(())
    }

    async fn push(&self, base: &str, token: &str) -> Result<(), String> {
        let local = self.build_local_docs();
        let (meta, changed): (HashMap<String, DocMeta>, Vec<LocalDoc>) = {
            let sync = self.sync.lock().map_err(|_| "sync state lock".to_string())?;
            let changed = local
                .values()
                .filter(|doc| {
                    sync.meta
                        .get(&doc.key)
                        .map(|previous| previous.hash != doc.hash)
                        .unwrap_or(true)
                })
                .cloned()
                .collect();
            (sync.meta.clone(), changed)
        };
        let _ = meta;
        if changed.is_empty() {
            return Ok(());
        }
        self.set_syncing(true, &format!("Sending {} changes…", changed.len()), None);
        for chunk in changed.chunks(200) {
            let docs: Vec<Value> = chunk
                .iter()
                .map(|local| serde_json::to_value(&local.doc).unwrap_or(Value::Null))
                .collect();
            let body = json!({ "docs": docs });
            let response: PushResponse = self
                .post_json(base, "/api/v1/sync/push", Some(token), &body)
                .await
                .map_err(|e| e.to_string())?;
            for (index, result) in response.results.iter().enumerate() {
                let Some(sent) = chunk.get(index) else { continue };
                match result.status.as_str() {
                    "applied" => {
                        if let Ok(mut sync) = self.sync.lock() {
                            sync.meta.insert(
                                sent.key.clone(),
                                DocMeta {
                                    hash: sent.hash.clone(),
                                    updated_at: result.updated_at.max(sent.doc.updated_at),
                                },
                            );
                        }
                    }
                    "conflict" => {
                        if let Some(payload) = &result.payload {
                            let server_doc = OnyxDoc {
                                collection: sent.doc.collection.clone(),
                                id: sent.doc.id.clone(),
                                rev: 0,
                                updated_at: result.updated_at,
                                device_id: String::new(),
                                deleted: result.deleted,
                                payload: Some(payload.clone()),
                            };
                            let newer = self
                                .sync
                                .lock()
                                .ok()
                                .and_then(|sync| sync.meta.get(&sent.key).map(|m| m.updated_at))
                                .unwrap_or(0)
                                <= result.updated_at;
                            if newer {
                                self.apply_remote(base, token, &server_doc).await?;
                            }
                            if let Ok(mut sync) = self.sync.lock() {
                                sync.meta.insert(
                                    sent.key.clone(),
                                    DocMeta {
                                        hash: payload_hash(Some(payload)),
                                        updated_at: result.updated_at,
                                    },
                                );
                            }
                        }
                    }
                    _ => {
                        // The Hub rejected this document (oversized payload,
                        // invalid JSON/id…). Retrying it unchanged every loop
                        // spammed pushes forever; record the server hash so it
                        // is only sent again when its local content changes.
                        crate::storage::diagnostics_log::DiagnosticsLog::detail(&format!(
                            "onyx sync push rejected {}: {}",
                            sent.key, result.status
                        ));
                        if let Ok(mut sync) = self.sync.lock() {
                            sync.meta.insert(
                                sent.key.clone(),
                                DocMeta {
                                    hash: sent.hash.clone(),
                                    updated_at: sent.doc.updated_at,
                                },
                            );
                        }
                    }
                }
            }
        }
        let _ = self.persist_sync();
        Ok(())
    }

    fn build_local_docs(&self) -> BTreeMap<String, LocalDoc> {
        let now = now_millis();
        let existing = self.sync.lock().map(|s| s.meta.clone()).unwrap_or_default();
        let blob_map = self.sync.lock().map(|s| s.blob_map.clone()).unwrap_or_default();
        let mut out = BTreeMap::new();

        let mut add = |collection: &str, id: &str, payload: Value| {
            let key = format!("{collection}/{id}");
            if payload.to_string().len() > 4_000_000 {
                return;
            }
            let hash = payload_hash(Some(&payload));
            let previous = existing.get(&key);
            let updated_at = if previous.map(|p| p.hash.as_str()) == Some(hash.as_str()) {
                previous.map(|p| p.updated_at).unwrap_or(now)
            } else {
                now.max(previous.map(|p| p.updated_at + 1).unwrap_or(0))
            };
            out.insert(
                key.clone(),
                LocalDoc {
                    key,
                    hash,
                    doc: OnyxDoc {
                        collection: collection.to_string(),
                        id: id.to_string(),
                        rev: 0,
                        updated_at,
                        device_id: self.device_id(),
                        deleted: false,
                        payload: Some(payload),
                    },
                },
            );
        };

        for key in self.prefs.portable_pref_keys() {
            if !is_syncable_setting(&key) {
                continue;
            }
            if let Some(value) = self.prefs.portable_pref(&key) {
                add("setting", &key, value);
            }
        }

        for playlist in self.playlists.all().into_iter().filter(|p| !p.is_liked_songs() || p.tracks.len() > 0) {
            let tracks: Vec<Value> = playlist
                .tracks
                .iter()
                .map(stored_to_android_track)
                .collect();
            let tracks_json = serde_json::to_string(&tracks).unwrap_or_else(|_| "[]".to_string());
            add(
                "playlist",
                &playlist.id.to_string(),
                json!({
                    "id": playlist.id,
                    "title": playlist.title,
                    "subtitle": playlist.subtitle,
                    "mode": playlist.mode,
                    "tracksJson": tracks_json,
                    "createdAtMillis": playlist.created_at_millis,
                    "discoverSignature": "",
                    "customCoverUri": playlist.custom_cover_uri,
                    "isPinned": playlist.is_pinned,
                }),
            );
        }

        let exclusions = self.db.with_conn(|conn| {
            let Ok(mut stmt) = conn.prepare(
                "SELECT track_key, excluded_at_millis, track_name, artist_name \
                 FROM recommendation_exclusions;",
            ) else {
                return Vec::new();
            };
            let Ok(rows) = stmt.query_map([], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, i64>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?,
                ))
            }) else {
                return Vec::new();
            };
            rows.filter_map(Result::ok).collect::<Vec<_>>()
        });
        for (track_key, excluded_at, track_name, artist_name) in exclusions {
            add(
                "exclusion",
                &track_key,
                json!({
                    "trackKey": track_key,
                    "excludedAtMillis": excluded_at,
                    "trackName": track_name,
                    "artistName": artist_name,
                }),
            );
        }

        let rows = self.read_download_rows();
        for row in rows {
            let Some(sha) = blob_map.get(&row.track_key) else {
                continue;
            };
            add(
                "download",
                &row.track_key,
                json!({
                    "trackKey": row.track_key,
                    "title": row.title,
                    "artist": row.artist,
                    "album": row.album,
                    "artworkUrl": row.artwork_url,
                    "blobSha": sha,
                    "filename": Path::new(&row.file_path).file_name().and_then(|n| n.to_str()).unwrap_or("audio").to_string(),
                    "formatBadge": row.format_badge,
                    "durationMs": row.duration_ms,
                    "bitrateKbps": row.bitrate_kbps,
                    "isLossless": row.is_lossless,
                    "hasLyrics": row.has_lyrics,
                    "syncedLyrics": "",
                    "plainLyrics": "",
                    "downloadedAtMillis": row.downloaded_at_millis,
                }),
            );
        }

        out
    }

    async fn apply_remote(
        &self,
        base: &str,
        token: &str,
        doc: &OnyxDoc,
    ) -> Result<(), String> {
        let Some(payload) = &doc.payload else {
            return Ok(());
        };
        match doc.collection.as_str() {
            "playlist" => self.apply_playlist(doc, payload),
            "setting" => {
                if is_syncable_setting(&doc.id) {
                    self.prefs.set_portable_pref(&doc.id, payload.clone());
                }
                Ok(())
            }
            "exclusion" => self.apply_exclusion(doc, payload),
            "stat" => self.apply_stat(payload),
            "download" => self.apply_download(base, token, payload).await,
            _ => Ok(()),
        }
    }

    fn apply_playlist(&self, doc: &OnyxDoc, payload: &Value) -> Result<(), String> {
        let id = payload
            .get("id")
            .and_then(Value::as_i64)
            .or_else(|| doc.id.parse::<i64>().ok())
            .unwrap_or(0);
        if doc.deleted {
            if id != 0 && self
                .playlists
                .all()
                .into_iter()
                .any(|p| p.id == id && p.is_liked_songs())
            {
                // Never let a remote tombstone delete the Liked Songs row.
                return Ok(());
            }
            self.db
                .with_conn(|conn| conn.execute("DELETE FROM saved_playlists WHERE id = ?;", [&doc.id]));
            self.playlists.refresh();
            return Ok(());
        }
        if id == 0 {
            return Ok(());
        }
        let title = payload.get("title").and_then(Value::as_str).unwrap_or("");
        let subtitle = payload.get("subtitle").and_then(Value::as_str).unwrap_or("");
        let mode = payload.get("mode").and_then(Value::as_str).unwrap_or("custom");
        let created = payload
            .get("createdAtMillis")
            .and_then(Value::as_i64)
            .unwrap_or(0);
        let pinned = payload
            .get("isPinned")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let cover = payload
            .get("customCoverUri")
            .and_then(Value::as_str)
            .unwrap_or("");
        let tracks_json = payload
            .get("tracksJson")
            .and_then(Value::as_str)
            .unwrap_or("[]");
        // Never replace a playlist with an empty one just because another
        // client sent a shape this build does not understand.
        let Ok(android_tracks) = serde_json::from_str::<Vec<Value>>(tracks_json) else {
            return Ok(());
        };
        let tracks: Vec<StoredTrack> = android_tracks
            .iter()
            .map(android_to_stored_track)
            .collect();
        let encoded = serde_json::to_string(&tracks).unwrap_or_else(|_| "[]".to_string());
        let is_liked = mode == "liked" || title.eq_ignore_ascii_case("Liked Songs");
        if is_liked {
            // An empty liked snapshot (fresh install / blank secondary device)
            // must never blank this PC's liked songs.
            if tracks.is_empty() {
                return Ok(());
            }
            let liked_rows: Vec<_> = self
                .playlists
                .all()
                .into_iter()
                .filter(|p| p.is_liked_songs())
                .collect();
            if let Some(target) = liked_rows.iter().find(|p| p.id == id) {
                // Same canonical liked row (e.g. phone): accept its non-empty list.
                let keep_cover = if cover.is_empty() {
                    target.custom_cover_uri.clone()
                } else {
                    cover.to_string()
                };
                self.playlists.upsert_backup_row(
                    target.id,
                    if title.is_empty() { target.title.as_str() } else { title },
                    if subtitle.is_empty() { target.subtitle.as_str() } else { subtitle },
                    "liked",
                    &encoded,
                    if created > 0 { created } else { target.created_at_millis },
                    true,
                    None,
                    if keep_cover.is_empty() { None } else { Some(keep_cover.as_str()) },
                );
                for other in liked_rows.iter().filter(|p| p.id != target.id) {
                    self.playlists.delete(other.id);
                }
            } else if let Some(canonical) = liked_rows.iter().max_by_key(|p| p.tracks.len()) {
                // Different row id from another device: merge into this PC's
                // existing liked row instead of creating a duplicate liked list.
                let mut merged = canonical.tracks.clone();
                let mut seen: std::collections::HashSet<String> =
                    merged.iter().map(StoredTrack::key).collect();
                for track in &tracks {
                    if seen.insert(track.key()) {
                        merged.push(track.clone());
                    }
                }
                let merged_json =
                    serde_json::to_string(&merged).unwrap_or_else(|_| "[]".to_string());
                self.playlists.upsert_backup_row(
                    canonical.id,
                    canonical.title.as_str(),
                    canonical.subtitle.as_str(),
                    "liked",
                    &merged_json,
                    canonical.created_at_millis,
                    true,
                    None,
                    if canonical.custom_cover_uri.is_empty() {
                        None
                    } else {
                        Some(canonical.custom_cover_uri.as_str())
                    },
                );
                for other in liked_rows.iter().filter(|p| p.id != canonical.id) {
                    self.playlists.delete(other.id);
                }
            } else {
                self.playlists.upsert_backup_row(
                    id,
                    if title.is_empty() { "Liked Songs" } else { title },
                    if subtitle.is_empty() { "Your loved tracks" } else { subtitle },
                    "liked",
                    &encoded,
                    created,
                    true,
                    None,
                    if cover.is_empty() { None } else { Some(cover) },
                );
            }
            self.playlists.refresh();
            return Ok(());
        }
        self.playlists.upsert_backup_row(
            id,
            title,
            subtitle,
            mode,
            &encoded,
            created,
            pinned,
            None,
            if cover.is_empty() { None } else { Some(cover) },
        );
        self.playlists.refresh();
        Ok(())
    }

    fn apply_exclusion(&self, doc: &OnyxDoc, payload: &Value) -> Result<(), String> {
        let track_key = payload
            .get("trackKey")
            .and_then(Value::as_str)
            .unwrap_or(&doc.id)
            .to_string();
        if doc.deleted {
            self.db.with_conn(|conn| {
                conn.execute(
                    "DELETE FROM recommendation_exclusions WHERE track_key = ?;",
                    [&track_key],
                )
            });
            return Ok(());
        }
        let excluded_at = payload
            .get("excludedAtMillis")
            .and_then(Value::as_i64)
            .unwrap_or_else(now_millis);
        let track_name = payload.get("trackName").and_then(Value::as_str).unwrap_or("");
        let artist_name = payload.get("artistName").and_then(Value::as_str).unwrap_or("");
        let _ = self.db.with_conn(|conn| {
            conn.execute(
                "INSERT INTO recommendation_exclusions(\
                 track_key, excluded_at_millis, track_name, artist_name) \
                 VALUES(?, ?, ?, ?) \
                 ON CONFLICT(track_key) DO UPDATE SET \
                 excluded_at_millis = excluded.excluded_at_millis, \
                 track_name = excluded.track_name, artist_name = excluded.artist_name;",
                rusqlite::params![track_key, excluded_at, track_name, artist_name],
            )
        });
        Ok(())
    }

    /// Phone play counts are imported into the local play log so the Windows
    /// Stats page reflects listening that happened on the phone. Desktop plays
    /// are deliberately not pushed back yet: Android stores an aggregate per
    /// track, so a naive two-way last-write-wins would erase phone plays.
    fn apply_stat(&self, payload: &Value) -> Result<(), String> {
        let title = payload.get("title").and_then(Value::as_str).unwrap_or("");
        let artist = payload.get("artist").and_then(Value::as_str).unwrap_or("");
        if title.trim().is_empty() || artist.trim().is_empty() {
            return Ok(());
        }
        let album = payload.get("album").and_then(Value::as_str).unwrap_or("");
        let artwork = payload.get("artworkUrl").and_then(Value::as_str).unwrap_or("");
        let play_count = payload
            .get("playCount")
            .and_then(Value::as_i64)
            .unwrap_or(0)
            .clamp(0, 200);
        let last_played = payload
            .get("lastPlayedAtMillis")
            .and_then(Value::as_i64)
            .unwrap_or_else(now_millis);
        for index in 0..play_count {
            self.db.import_local_play_at(
                title,
                artist,
                album,
                0,
                artwork,
                last_played - index * 1_000,
            );
        }
        Ok(())
    }

    async fn apply_download(
        &self,
        base: &str,
        token: &str,
        payload: &Value,
    ) -> Result<(), String> {
        let track_key = payload
            .get("trackKey")
            .and_then(Value::as_str)
            .unwrap_or("")
            .trim();
        if track_key.is_empty() {
            return Ok(());
        }
        let sha = payload
            .get("blobSha")
            .and_then(Value::as_str)
            .unwrap_or("");
        if sha.is_empty() {
            return Ok(());
        }
        if self
            .db
            .with_conn(|conn| {
                conn.query_row(
                    "SELECT file_path FROM downloaded_tracks WHERE track_key = ? LIMIT 1;",
                    [track_key],
                    |row| row.get::<_, Option<String>>(0),
                )
                .ok()
                .flatten()
            })
            .map(|path| Path::new(&path).is_file())
            .unwrap_or(false)
        {
            return Ok(());
        }

        let filename = payload
            .get("filename")
            .and_then(Value::as_str)
            .unwrap_or("audio.flac");
        let safe_title = payload
            .get("title")
            .and_then(Value::as_str)
            .unwrap_or("audio")
            .chars()
            .map(|c| if c.is_ascii_alphanumeric() || " ._-".contains(c) { c } else { '_' })
            .take(80)
            .collect::<String>();
        let ext = Path::new(filename)
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("flac");
        let dir = self.app_support_dir.join("onyx_music");
        let _ = std::fs::create_dir_all(&dir);
        let path = dir.join(format!("{}-{}.{}", &sha[..sha.len().min(12)], safe_title, ext));

        let url = format!("{base}/api/v1/blobs/{sha}");
        let response = self
            .http
            .get(url)
            .bearer_auth(token)
            .send()
            .await
            .map_err(|e| format!("Could not download {safe_title}: {e}"))?;
        if !response.status().is_success() {
            return Err(format!("Could not download {safe_title}: HTTP {}", response.status()));
        }
        let bytes = response
            .bytes()
            .await
            .map_err(|e| format!("Could not read {safe_title}: {e}"))?;
        std::fs::write(&path, &bytes).map_err(|e| format!("Could not save {safe_title}: {e}"))?;

        let title = payload.get("title").and_then(Value::as_str).unwrap_or("");
        let artist = payload.get("artist").and_then(Value::as_str).unwrap_or("");
        let album = payload.get("album").and_then(Value::as_str).unwrap_or("");
        let artwork = payload.get("artworkUrl").and_then(Value::as_str).unwrap_or("");
        let badge = payload.get("formatBadge").and_then(Value::as_str).unwrap_or("AUDIO");
        let duration = payload.get("durationMs").and_then(Value::as_i64).unwrap_or(0);
        let bitrate = payload.get("bitrateKbps").and_then(Value::as_i64).unwrap_or(0);
        let lossless = payload.get("isLossless").and_then(Value::as_bool).unwrap_or(false);
        let has_lyrics = payload.get("hasLyrics").and_then(Value::as_bool).unwrap_or(false);
        let downloaded_at = payload
            .get("downloadedAtMillis")
            .and_then(Value::as_i64)
            .unwrap_or_else(now_millis);
        let path_string = path.to_string_lossy().to_string();
        let _ = self.db.with_conn(|conn| {
            conn.execute(
                "INSERT INTO downloaded_tracks(\
                 track_key, title, artist, album, artwork_url, file_path, file_size_bytes, \
                 format_badge, duration_ms, bitrate_kbps, is_lossless, has_lyrics, \
                 lrc_file_path, downloaded_at_millis) \
                 VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '', ?) \
                 ON CONFLICT(track_key) DO UPDATE SET \
                 title = excluded.title, artist = excluded.artist, album = excluded.album, \
                 artwork_url = excluded.artwork_url, file_path = excluded.file_path, \
                 file_size_bytes = excluded.file_size_bytes, format_badge = excluded.format_badge, \
                 duration_ms = excluded.duration_ms, bitrate_kbps = excluded.bitrate_kbps, \
                 is_lossless = excluded.is_lossless, has_lyrics = excluded.has_lyrics, \
                 downloaded_at_millis = excluded.downloaded_at_millis;",
                rusqlite::params![
                    track_key,
                    title,
                    artist,
                    album,
                    artwork,
                    path_string,
                    bytes.len() as i64,
                    badge,
                    duration,
                    bitrate,
                    if lossless { 1 } else { 0 },
                    if has_lyrics { 1 } else { 0 },
                    downloaded_at,
                ],
            )
        });
        self.downloads.refresh();
        self.refresh_status();
        Ok(())
    }

    async fn sync_audio(&self, base: &str, token: &str) -> Result<(), String> {
        if !self.prefs.get_bool(SETTING_SYNC_MUSIC).unwrap_or(true) {
            return Ok(());
        }
        let rows = self.read_download_rows();
        let mut uploaded = 0usize;
        for row in rows {
            if row.file_path.trim().is_empty() {
                continue;
            }
            let file = Path::new(&row.file_path);
            if !file.is_file() {
                continue;
            }
            if self
                .sync
                .lock()
                .map(|s| s.blob_map.contains_key(&row.track_key))
                .unwrap_or(false)
            {
                continue;
            }
            self.set_syncing(true, &format!("Uploading {}…", row.title), None);
            let bytes = std::fs::read(file).map_err(|e| format!("Could not read {}: {e}", row.title))?;
            let mut digest = Sha256::new();
            digest.update(&bytes);
            let sha = format!("{:x}", digest.finalize());
            let init_body = json!({
                "sha256": sha,
                "size": bytes.len(),
                "contentType": "application/octet-stream",
                "filename": file.file_name().and_then(|n| n.to_str()).unwrap_or("audio"),
            });
            let init: BlobInitResponse = self
                .post_json(base, "/api/v1/blobs/init", Some(token), &init_body)
                .await
                .map_err(|e| e.to_string())?;
            if !init.exists {
                let url = format!("{base}/api/v1/blobs/upload/{}?offset=0", init.upload_id);
                let response = self
                    .http
                    .put(url)
                    .bearer_auth(token)
                    .header("Content-Type", "application/octet-stream")
                    .body(bytes)
                    .send()
                    .await
                    .map_err(|e| format!("Could not upload {}: {e}", row.title))?;
                if !response.status().is_success() {
                    return Err(format!("Could not upload {}: HTTP {}", row.title, response.status()));
                }
            }
            if let Ok(mut sync) = self.sync.lock() {
                sync.blob_map.insert(row.track_key.clone(), sha);
            }
            uploaded += 1;
        }
        if uploaded > 0 {
            let _ = self.persist_sync();
            self.push(base, token).await?;
        }
        Ok(())
    }

    fn read_download_rows(&self) -> Vec<DownloadRow> {
        self.db.with_conn(|conn| {
            let Ok(mut stmt) = conn.prepare(
                "SELECT track_key, title, artist, album, artwork_url, file_path, \
                 file_size_bytes, format_badge, duration_ms, bitrate_kbps, is_lossless, \
                 has_lyrics, downloaded_at_millis FROM downloaded_tracks \
                 ORDER BY downloaded_at_millis DESC;",
            ) else {
                return Vec::new();
            };
            let Ok(rows) = stmt.query_map([], |r| {
                Ok(DownloadRow {
                    track_key: r.get(0)?,
                    title: r.get(1)?,
                    artist: r.get(2)?,
                    album: r.get(3)?,
                    artwork_url: r.get(4)?,
                    file_path: r.get(5)?,
                    file_size_bytes: r.get(6)?,
                    format_badge: r.get(7)?,
                    duration_ms: r.get(8)?,
                    bitrate_kbps: r.get(9)?,
                    is_lossless: r.get::<_, Option<i64>>(10)?.unwrap_or(0) != 0,
                    has_lyrics: r.get::<_, Option<i64>>(11)?.unwrap_or(0) != 0,
                    downloaded_at_millis: r.get(12)?,
                })
            }) else {
                return Vec::new();
            };
            rows.filter_map(Result::ok).collect()
        })
    }

    fn save_session(&self, base_url: &str, session: OnyxSession) {
        let stored = StoredSession {
            base_url: base_url.to_string(),
            session,
        };
        if let Ok(encoded) = serde_json::to_string(&stored) {
            self.secure.write(SESSION_KEY, Some(&encoded));
        }
        if let Ok(mut guard) = self.stored.lock() {
            *guard = Some(stored);
        }
        if let Ok(mut guard) = self.sync.lock() {
            *guard = PersistedSync::default();
        }
        let _ = save_sync_state(&self.app_support_dir, &PersistedSync::default());
        self.refresh_status();
    }

    fn credentials(&self) -> Option<(String, String)> {
        self.stored.lock().ok().and_then(|guard| {
            guard.as_ref().map(|stored| {
                (
                    stored.base_url.clone(),
                    stored.session.token.clone(),
                )
            })
        })
    }

    fn device_id(&self) -> String {
        self.stored
            .lock()
            .ok()
            .and_then(|g| g.as_ref().map(|s| s.session.device.id.clone()))
            .unwrap_or_default()
    }

    fn refresh_status(&self) {
        let stored = self.stored.lock().ok().and_then(|g| g.clone());
        let sync = self.sync.lock().map(|s| s.clone()).unwrap_or_default();
        let mut next = build_status(&self.prefs, stored.as_ref(), &sync);
        if let Ok(current) = self.status.lock() {
            next.syncing = current.syncing;
            next.message = current.message.clone();
            next.error = current.error.clone();
        }
        if let Ok(mut guard) = self.status.lock() {
            *guard = next;
        }
    }

    fn set_syncing(&self, syncing: bool, message: &str, error: Option<String>) {
        if let Ok(mut status) = self.status.lock() {
            status.syncing = syncing;
            status.message = message.to_string();
            status.error = error;
        }
    }

    fn persist_sync(&self) -> Result<(), String> {
        let snapshot = self
            .sync
            .lock()
            .map_err(|_| "sync state lock".to_string())?
            .clone();
        save_sync_state(&self.app_support_dir, &snapshot)
    }

    async fn get_json<T: DeserializeOwned>(
        &self,
        base: &str,
        path: &str,
        token: &str,
    ) -> Result<T, reqwest::Error> {
        let response = self
            .http
            .get(format!("{base}{path}"))
            .bearer_auth(token)
            .send()
            .await?;
        response.error_for_status()?.json::<T>().await
    }

    async fn post_json<T: DeserializeOwned>(
        &self,
        base: &str,
        path: &str,
        token: Option<&str>,
        body: &Value,
    ) -> Result<T, String> {
        let mut request = self
            .http
            .post(format!("{base}{path}"))
            .header("Content-Type", "application/json")
            .json(body);
        if let Some(token) = token {
            request = request.bearer_auth(token);
        }
        let response = request
            .send()
            .await
            .map_err(|e| format!("Can't reach Onyx Hub: {e}"))?;
        let status = response.status();
        let text = response.text().await.unwrap_or_default();
        if !status.is_success() {
            let message = serde_json::from_str::<Value>(&text)
                .ok()
                .and_then(|value| value.get("error").and_then(Value::as_str).map(str::to_string))
                .unwrap_or_else(|| text.chars().take(220).collect());
            return Err(friendly_error_text(status, &message));
        }
        serde_json::from_str::<T>(&text).map_err(|e| format!("Onyx Hub returned an invalid response: {e}"))
    }
}

#[derive(Debug, Clone, Default)]
struct DownloadRow {
    track_key: String,
    title: String,
    artist: String,
    album: String,
    artwork_url: String,
    file_path: String,
    file_size_bytes: i64,
    format_badge: String,
    duration_ms: i64,
    bitrate_kbps: i64,
    is_lossless: bool,
    has_lyrics: bool,
    downloaded_at_millis: i64,
}

fn build_status(
    prefs: &Prefs,
    stored: Option<&StoredSession>,
    sync: &PersistedSync,
) -> OnyxStatus {
    let mut status = OnyxStatus {
        sync_music: prefs.get_bool(SETTING_SYNC_MUSIC).unwrap_or(true),
        wifi_only: prefs.get_bool(SETTING_WIFI_ONLY).unwrap_or(true),
        enabled: prefs.get_bool(SETTING_ENABLED).unwrap_or(true),
        last_sync_at: prefs.get_int("onyx_hub_last_sync_at").unwrap_or(0),
        cursor: sync.cursor,
        ..OnyxStatus::default()
    };
    if let Some(stored) = stored {
        status.base_url = stored.base_url.clone();
        status.signed_in = true;
        status.account_name = stored.session.account.display_name.clone();
        status.username = stored.session.account.username.clone();
        status.device_name = stored.session.device.name.clone();
        status.devices = stored.session.devices.clone();
    }
    status
}

fn load_stored_session(secure: &SecureStore) -> Option<StoredSession> {
    let raw = secure.read(SESSION_KEY)?;
    serde_json::from_str::<StoredSession>(&raw).ok()
}

fn load_sync_state(dir: &Path) -> PersistedSync {
    std::fs::read_to_string(dir.join(STATE_FILE))
        .ok()
        .and_then(|raw| serde_json::from_str::<PersistedSync>(&raw).ok())
        .unwrap_or_default()
}

fn save_sync_state(dir: &Path, state: &PersistedSync) -> Result<(), String> {
    let path = dir.join(STATE_FILE);
    let temp = dir.join(format!("{STATE_FILE}.tmp"));
    let encoded = serde_json::to_string(state).map_err(|e| e.to_string())?;
    std::fs::write(&temp, encoded).map_err(|e| e.to_string())?;
    std::fs::rename(&temp, &path).map_err(|e| e.to_string())
}

/// Every Onyx device can be the initiator. It broadcasts a tiny UDP probe on
/// the local Wi-Fi and the Hub answers with a short-lived code and its URLs.
fn discover_nearby_hub() -> Option<NearbyHub> {
    let socket = UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.set_broadcast(true).ok()?;
    socket
        .set_read_timeout(Some(Duration::from_millis(450)))
        .ok()?;
    let payload = b"ONYX_DISCOVER_V1";
    let mut targets = vec!["255.255.255.255:3768".to_string()];
    if let Ok(probe) = UdpSocket::bind("0.0.0.0:0") {
        if probe.connect("8.8.8.8:80").is_ok() {
            if let Ok(local) = probe.local_addr() {
                if let IpAddr::V4(ip) = local.ip() {
                    let octets = ip.octets();
                    targets.push(format!(
                        "{}.{}.{}.255:3768",
                        octets[0], octets[1], octets[2]
                    ));
                }
            }
        }
    }
    for target in &targets {
        let _ = socket.send_to(payload, target);
    }
    let deadline = Instant::now() + Duration::from_millis(2600);
    let mut buffer = [0u8; 4096];
    let mut seen: Option<NearbyHub> = None;
    while Instant::now() < deadline {
        match socket.recv_from(&mut buffer) {
            Ok((len, _)) => {
                let Ok(hub) = serde_json::from_slice::<NearbyHub>(&buffer[..len]) else {
                    continue;
                };
                if hub.pair && !hub.code.is_empty() {
                    return Some(hub);
                }
                seen = Some(hub);
            }
            Err(error)
                if error.kind() == ErrorKind::WouldBlock || error.kind() == ErrorKind::TimedOut =>
            {
                continue
            }
            Err(_) => break,
        }
    }
    seen
}

fn server_url_priority(url: &str) -> u8 {
    let host = url
        .split_once("://")
        .map(|(_, rest)| rest)
        .unwrap_or(url)
        .split('/')
        .next()
        .unwrap_or("")
        .split(':')
        .next()
        .unwrap_or("");
    if host.starts_with("192.168.") {
        0
    } else if host.starts_with("10.") {
        1
    } else if host.starts_with("100.") {
        3
    } else if host.starts_with("172.") {
        4
    } else {
        9
    }
}

fn normalize_base_url(raw: &str) -> String {
    let mut value = raw.trim().to_string();
    if value.is_empty() {
        return value;
    }
    if !value.starts_with("http://") && !value.starts_with("https://") {
        value = format!("http://{value}");
    }
    value.trim_end_matches('/').to_string()
}

fn device_name() -> String {
    std::env::var("COMPUTERNAME")
        .ok()
        .filter(|name| !name.trim().is_empty())
        .unwrap_or_else(|| "Windows PC".to_string())
}

fn now_millis() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn doc_key(doc: &OnyxDoc) -> String {
    format!("{}/{}", doc.collection, doc.id)
}

fn payload_hash(payload: Option<&Value>) -> String {
    let encoded = payload.map(Value::to_string).unwrap_or_else(|| "null".to_string());
    let mut digest = Sha256::new();
    digest.update(encoded.as_bytes());
    format!("{:x}", digest.finalize())
}

fn is_syncable_setting(key: &str) -> bool {
    // Legacy flutter.* mirror keys duplicate the real key; syncing both
    // doubled every setting document (and let flutter.lw_now_playing slip past
    // the exact-match blocklist).
    let key = key.strip_prefix("flutter.").unwrap_or(key);
    if key.is_empty() || key.starts_with("onyx_") {
        return false;
    }
    let blocked = [
        "token", "cookie", "secret", "session", "apikey", "api_key", "password", "credential",
        "sp_dc", "device_id", "oauth", "authorization",
    ];
    let lower = key.to_lowercase();
    // "auth" is blocked unless it is the harmless autohide setting.
    let has_auth = lower.contains("auth") && !lower.contains("autohide");
    if has_auth || blocked.iter().any(|part| lower.contains(part)) {
        return false;
    }
    if key.starts_with("lw_lyrics_offset_") {
        return false;
    }
    !matches!(
        key,
        "state"
            | "enabled"
            | "auto_per_device"
            | "device_labels"
            | "device_profiles"
            | "force_software_volume"
            | "internal_direct_enabled"
            | "usb_exclusive_enabled"
            | "lw_now_playing"
            | "ytm_last_sync_at"
            | "ytm_playlist_mappings"
            | "ytm_library_playlist_cache"
            | "yt_liked_songs_journal_v1"
            | "lw_clarity_preset"
            | "lw_playback_mode"
            | "lw_mini_pos_x"
            | "lw_mini_pos_y"
            | "lw_ignored_update_version"
    )
}

fn friendly_error(error: String) -> String {
    error
}

fn is_unauthorized_error(error: &str) -> bool {
    let lower = error.to_lowercase();
    error.contains("Wrong username or password")
        || lower.contains("unauthorized")
        || lower.contains("not signed in")
        || lower.contains("invalid token")
        || error.contains("401")
}

fn friendly_error_text(status: StatusCode, message: &str) -> String {
    match status {
        StatusCode::UNAUTHORIZED => "Wrong username or password".to_string(),
        StatusCode::CONFLICT => message.to_string(),
        StatusCode::TOO_MANY_REQUESTS => "Too many attempts; wait a few minutes".to_string(),
        _ => message.to_string(),
    }
}

fn stored_to_android_track(track: &StoredTrack) -> Value {
    let url = if !track.video_id.is_empty() {
        format!("https://music.youtube.com/watch?v={}", track.video_id)
    } else {
        track.playback_url.clone()
    };
    json!({
        "name": &track.name,
        "artist": &track.artist,
        "url": url,
        "image": &track.artwork_url,
        "album": &track.album,
        "durationMs": track.duration_seconds.max(0) * 1000,
    })
}

fn android_to_stored_track(value: &Value) -> StoredTrack {
    let url = value.get("url").and_then(Value::as_str).unwrap_or("");
    let video_id = youtube_video_id(url);
    let playback_url = if video_id.is_empty() && !url.is_empty() && !url.starts_with("http") {
        url.to_string()
    } else {
        String::new()
    };
    let image = value
        .get("image")
        .and_then(Value::as_str)
        .or_else(|| value.get("artworkUrl").and_then(Value::as_str))
        .unwrap_or("");
    StoredTrack {
        name: value.get("name").and_then(Value::as_str).unwrap_or("").to_string(),
        artist: value.get("artist").and_then(Value::as_str).unwrap_or("").to_string(),
        artwork_url: image.to_string(),
        video_id,
        album: value.get("album").and_then(Value::as_str).unwrap_or("").to_string(),
        duration_seconds: value
            .get("durationMs")
            .and_then(Value::as_i64)
            .map(|ms| (ms / 1000).max(0))
            .unwrap_or(0),
        playback_url,
        added_at_millis: 0,
    }
}

fn youtube_video_id(url: &str) -> String {
    if url.is_empty() {
        return String::new();
    }
    if let Some(rest) = url.split("v=").nth(1) {
        return rest
            .split(['&', '#'])
            .next()
            .unwrap_or("")
            .trim()
            .to_string();
    }
    if let Some(rest) = url.split("youtu.be/").nth(1) {
        return rest
            .split(['?', '&', '#'])
            .next()
            .unwrap_or("")
            .trim()
            .to_string();
    }
    String::new()
}

/// One-off helper for the settings UI: list all portable preference keys.
pub fn portable_pref_keys(prefs: &Prefs) -> Vec<String> {
    prefs.portable_pref_keys().into_iter().collect()
}

/// Bind an arbitrary map into a `serde_json` object (used by tests/UI later).
pub fn map_from_value(value: Value) -> Map<String, Value> {
    value.as_object().cloned().unwrap_or_default()
}
