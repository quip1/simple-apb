// SPDX-License-Identifier: AGPL-3.0-or-later
//! The Windows app's shell. The app itself (screens, player, sync rule) is
//! the web code in desktop/src; this side keeps files on disk, talks to the
//! server for it, serves audio and covers on the media: address, downloads
//! books, and updates the app. See docs/ARCHITECTURE.md, "Windows app".

mod downloads;
mod media;
mod net;
mod store;

use std::path::PathBuf;
use std::sync::Mutex;
use std::time::Duration;
use tauri::{AppHandle, Emitter, Manager, State};
use tauri_plugin_updater::UpdaterExt;

struct Shell {
    data: PathBuf,
    api: reqwest::Client,
    transfer: reqwest::Client,
    session: Mutex<media::Session>,
    downloads: downloads::Downloads,
    update: Mutex<Option<tauri_plugin_updater::Update>>,
}

type Res<T> = Result<T, String>;

#[tauri::command]
fn load_state(shell: State<Shell>) -> Res<Option<String>> {
    store::read_state(&shell.data).map_err(|e| e.to_string())
}

#[tauri::command]
fn save_state(shell: State<Shell>, text: String) -> Res<()> {
    store::write_state(&shell.data, &text).map_err(|e| e.to_string())
}

/// This computer's name, as the device name places are saved under.
#[tauri::command]
fn device_name() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "Windows PC".into())
}

#[tauri::command]
async fn http(
    shell: State<'_, Shell>,
    req: net::HttpRequest,
) -> Result<serde_json::Value, net::HttpError> {
    net::call(&shell.api, req).await
}

/// Tells the media: handler which server and token to use, and whether
/// the app is in offline mode (then it serves only what's on disk).
#[tauri::command]
fn set_session(shell: State<Shell>, server: Option<String>, token: Option<String>, offline: bool) {
    *shell.session.lock().unwrap() = media::Session {
        server,
        token,
        offline,
    };
}

#[tauri::command]
fn downloaded(shell: State<Shell>) -> Vec<String> {
    store::downloaded(&shell.data)
}

#[tauri::command]
fn download(
    app: AppHandle,
    shell: State<Shell>,
    id: String,
    files: Vec<downloads::FileInfo>,
) -> Res<()> {
    if !store::valid_id(&id) {
        return Err("bad id".into());
    }
    let s = shell.session.lock().unwrap().clone();
    let (Some(server), Some(token)) = (s.server, s.token) else {
        return Err("signed out".into());
    };
    if s.offline {
        return Err("offline".into());
    }
    let Some(cancel) = shell.downloads.start(&id) else {
        return Ok(()); // already running
    };
    let job = downloads::Job {
        data: shell.data.clone(),
        server,
        token,
        id: id.clone(),
        files,
        cancel,
    };
    tauri::async_runtime::spawn(async move {
        let shell = app.state::<Shell>();
        let a = app.clone();
        downloads::run(&shell.transfer, job, move |p| {
            let _ = a.emit("download", p);
        })
        .await;
        shell.downloads.finish(&id);
    });
    Ok(())
}

#[tauri::command]
fn cancel_download(shell: State<Shell>, id: String) {
    shell.downloads.cancel(&id);
}

#[tauri::command]
async fn remove_download(shell: State<'_, Shell>, id: String) -> Res<()> {
    if !store::valid_id(&id) {
        return Err("bad id".into());
    }
    shell.downloads.cancel(&id);
    // Let a running download notice and close its file first.
    for _ in 0..50 {
        if !shell.downloads.is_running(&id) {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    downloads::remove(&shell.data, &id).map_err(|e| e.to_string())
}

/// Installs the update found at start-up and restarts into it.
#[tauri::command]
async fn install_update(app: AppHandle, shell: State<'_, Shell>) -> Res<()> {
    let update = shell.update.lock().unwrap().take();
    let Some(update) = update else {
        return Err("no update".into());
    };
    update
        .download_and_install(|_, _| {}, || {})
        .await
        .map_err(|e| e.to_string())?;
    app.restart();
}

#[tauri::command]
fn quit(app: AppHandle) {
    app.exit(0);
}

#[derive(serde::Serialize, Clone)]
struct UpdateInfo {
    version: String,
}

async fn check_update(app: AppHandle) {
    let Ok(updater) = app.updater() else { return };
    if let Ok(Some(update)) = updater.check().await {
        let info = UpdateInfo {
            version: update.version.clone(),
        };
        *app.state::<Shell>().update.lock().unwrap() = Some(update);
        let _ = app.emit("update", info);
    }
}

pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _, _| {
            if let Some(w) = app.get_webview_window("main") {
                let _ = w.unminimize();
                let _ = w.set_focus();
            }
        }))
        .plugin(tauri_plugin_updater::Builder::new().build())
        .register_asynchronous_uri_scheme_protocol("media", |ctx, req, responder| {
            let app = ctx.app_handle().clone();
            let path = req.uri().path().to_string();
            let range = req
                .headers()
                .get(tauri::http::header::RANGE)
                .and_then(|v| v.to_str().ok())
                .map(str::to_string);
            tauri::async_runtime::spawn(async move {
                let shell = app.state::<Shell>();
                let session = shell.session.lock().unwrap().clone();
                let mut resp =
                    media::handle(&shell.data, session, &shell.transfer, &path, range).await;
                resp.headers_mut().insert(
                    tauri::http::header::ACCESS_CONTROL_ALLOW_ORIGIN,
                    tauri::http::HeaderValue::from_static("*"),
                );
                responder.respond(resp);
            });
        })
        .setup(|app| {
            let data = app.path().app_data_dir()?;
            std::fs::create_dir_all(&data)?;
            app.manage(Shell {
                data,
                api: net::api_client(),
                transfer: net::transfer_client(),
                session: Mutex::new(media::Session::default()),
                downloads: downloads::Downloads::default(),
                update: Mutex::new(None),
            });
            tauri::async_runtime::spawn(check_update(app.handle().clone()));
            Ok(())
        })
        .on_window_event(|window, event| {
            // Closing: the app saves the place first, then calls quit. If it
            // doesn't within 3 seconds, the window closes anyway.
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = window.emit("closing", ());
                let app = window.app_handle().clone();
                std::thread::spawn(move || {
                    std::thread::sleep(Duration::from_secs(3));
                    app.exit(0);
                });
            }
        })
        .invoke_handler(tauri::generate_handler![
            load_state,
            save_state,
            device_name,
            http,
            set_session,
            downloaded,
            download,
            cancel_download,
            remove_download,
            install_update,
            quit
        ])
        .run(tauri::generate_context!())
        .expect("error while running Simple APB");
}
