//! Tauri commands for the Onyx Hub account and cross-device sync.

use serde_json::Value;
use tauri::{Emitter, State};

use crate::commands::state::AppState;
use crate::integrations::onyx::{OnyxPairInfo, OnyxStatus};

#[tauri::command]
pub fn onyx_status(state: State<'_, AppState>) -> OnyxStatus {
    state.onyx.status()
}

#[tauri::command]
pub async fn onyx_register(
    state: State<'_, AppState>,
    base_url: String,
    username: String,
    password: String,
    display_name: String,
) -> Result<OnyxStatus, String> {
    state
        .onyx
        .register(&base_url, &username, &password, &display_name)
        .await
}

#[tauri::command]
pub async fn onyx_login(
    state: State<'_, AppState>,
    base_url: String,
    username: String,
    password: String,
) -> Result<OnyxStatus, String> {
    state
        .onyx
        .login(&base_url, &username, &password)
        .await
}

#[tauri::command]
pub fn onyx_sign_out(state: State<'_, AppState>) {
    state.onyx.sign_out();
}

#[tauri::command]
pub async fn onyx_sync_now(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
) -> Result<OnyxStatus, String> {
    let status = state.onyx.sync_now().await?;
    let _ = app.emit("onyx:synced", &status);
    Ok(status)
}

#[tauri::command]
pub fn onyx_set_sync_music(state: State<'_, AppState>, enabled: bool) {
    state.onyx.set_sync_music(enabled);
}

#[tauri::command]
pub fn onyx_set_wifi_only(state: State<'_, AppState>, enabled: bool) {
    state.onyx.set_wifi_only(enabled);
}

#[tauri::command]
pub fn onyx_set_enabled(state: State<'_, AppState>, enabled: bool) {
    state.onyx.set_enabled(enabled);
}

#[tauri::command]
pub async fn onyx_pair_start(state: State<'_, AppState>) -> Result<OnyxPairInfo, String> {
    state.onyx.pair_info().await
}

#[tauri::command]
pub async fn onyx_pair_claim(
    state: State<'_, AppState>,
    base_url: String,
    code: String,
) -> Result<OnyxStatus, String> {
    state.onyx.claim_pair(&base_url, &code).await
}

#[tauri::command]
pub async fn onyx_quick_pair(state: State<'_, AppState>) -> Result<OnyxStatus, String> {
    state.onyx.quick_pair().await
}

#[tauri::command]
pub async fn onyx_remote_now_playing(
    state: State<'_, AppState>,
) -> Result<Option<Value>, String> {
    Ok(state.onyx.remote_now_playing().await)
}
