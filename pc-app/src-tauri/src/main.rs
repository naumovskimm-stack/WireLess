//! The window and the tray around `wireless-controller`.

// No console window.
#![windows_subsystem = "windows"]

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use tauri::image::Image;
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::webview::NewWindowResponse;
use tauri::{include_image, AppHandle, Emitter, Manager, RunEvent, State, WebviewWindow, WebviewWindowBuilder};
use wireless_controller::{file_log, names, Controller, Setup, View};
use wireless_core::config::Store;
use wireless_core::discovery;
use wireless_core::driver::{self, Driver, UsbipExe};
use wireless_core::mouse::MouseMode;
use wireless_core::{update, win};

const BROWSE: Duration = Duration::from_secs(3);
/// Windows allows a few seconds at sign-out.
const SIGN_OUT: Duration = Duration::from_secs(5);
const QUIT: Duration = Duration::from_secs(15);
/// How long `--quit` waits for the running copy.
const ASKED_QUIT: Duration = Duration::from_secs(20);

/// The last published view, so that the window never waits for the controller.
#[derive(Default)]
struct Latest(Arc<Mutex<Option<View>>>);

#[tauri::command]
fn get_view(latest: State<'_, Latest>) -> Option<View> {
    latest.0.lock().unwrap_or_else(|e| e.into_inner()).clone()
}

#[tauri::command]
fn switch_device(controller: State<'_, Controller>, busid: String, on: bool) -> bool {
    controller.switch(&busid, on)
}

#[tauri::command]
fn set_rumble(controller: State<'_, Controller>, busid: String, on: bool) -> bool {
    controller.rumble(&busid, on)
}

#[tauri::command]
fn rename_device(controller: State<'_, Controller>, busid: String, name: Option<String>) -> bool {
    controller.rename(&busid, name)
}

#[tauri::command]
fn set_auto_attach(controller: State<'_, Controller>, on: bool) {
    controller.set_auto_attach(on);
}

#[tauri::command]
fn set_start_at_login(controller: State<'_, Controller>, on: bool) {
    controller.set_start_at_login(on);
}

#[tauri::command]
fn set_mouse_mode(controller: State<'_, Controller>, on: bool) {
    controller.set_mouse_mode(on);
}

#[tauri::command]
fn pair_start(controller: State<'_, Controller>) {
    controller.pair_start();
}

#[tauri::command]
fn pair_choose(controller: State<'_, Controller>, index: usize) {
    controller.pair_choose(index);
}

#[tauri::command]
fn pair_address(controller: State<'_, Controller>, address: String) -> bool {
    controller.pair_address(&address)
}

#[tauri::command]
fn pair_code(controller: State<'_, Controller>, code: String) -> bool {
    controller.pair_code(&code)
}

#[tauri::command]
fn pair_cancel(controller: State<'_, Controller>) {
    controller.pair_cancel();
}

#[tauri::command]
fn unpair(controller: State<'_, Controller>) {
    controller.unpair();
}

// The window has no Windows title bar; these stand in for two of its buttons.
#[tauri::command]
fn window_minimize(window: WebviewWindow) {
    let _ = window.minimize();
}

/// Like Alt+F4, this ends in the tray: a controller must not drop because the window went away.
#[tauri::command]
fn window_close(window: WebviewWindow) {
    let _ = window.close();
}

// The driver card. None of the three takes anything from the page.
#[tauri::command]
fn install_driver(controller: State<'_, Controller>) {
    controller.install_driver();
}

#[tauri::command]
async fn restart_pc(controller: State<'_, Controller>) -> Result<(), ()> {
    if controller.restart_wanted() {
        win::restart_pc().map_err(drop)?;
    }
    Ok(())
}

/// The settings folder, which holds the logs.
struct LogFolder(PathBuf);

#[tauri::command]
fn open_log_folder(folder: State<'_, LogFolder>) {
    let _ = win::open_folder(&folder.0);
}

/// Only on the button: the program never looks for updates by itself.
#[tauri::command]
async fn check_for_update() -> Result<Option<String>, ()> {
    let asked = tauri::async_runtime::spawn_blocking(|| update::check(env!("CARGO_PKG_VERSION")));
    asked.await.map_err(drop)?.map_err(drop)
}

#[tauri::command]
fn open_download_page() {
    let _ = win::open_page(update::DOWNLOAD_PAGE);
}

/// Before the controllers are detached, so that no mouse button stays down.
fn stop_mouse(app: &AppHandle) {
    if let Some(mouse) = app.try_state::<Arc<MouseMode>>() {
        mouse.stop();
    }
}

/// What tray Quit does.
fn quit_app(app: &AppHandle) {
    let app = app.clone();
    thread::spawn(move || {
        stop_mouse(&app);
        app.state::<Controller>().quit(QUIT);
        app.exit(0);
    });
}

/// The driver installer next to the program, but only in a copy under Program Files, where
/// nothing but an administrator can have changed it.
fn bundled_installer(exe: &Path) -> Option<PathBuf> {
    let programs = PathBuf::from(std::env::var_os("ProgramW6432").or_else(|| std::env::var_os("ProgramFiles"))?);
    let installer = exe.parent()?.join("driver").join(driver::INSTALLER);
    (exe.starts_with(programs) && installer.is_file()).then_some(installer)
}

/// Where the web view keeps its files when this copy has a settings folder of its own.
struct WebData(Option<PathBuf>);

/// Made only when someone wants to see it and destroyed when closed: the web view is most of the
/// program's memory, and the tray needs none of it.
fn create_window(app: &AppHandle) -> tauri::Result<()> {
    let config = app.config().app.windows[0].clone();
    let mut window = WebviewWindowBuilder::from_config(app, &config)?
        // Only the bundled pages.
        .on_navigation(|url| url.host_str() == Some("tauri.localhost"))
        .on_new_window(|_, _| NewWindowResponse::Deny);
    if let Some(dir) = app.state::<WebData>().0.clone() {
        window = window.data_directory(dir);
    }
    window.build()?;
    Ok(())
}

fn show(app: &AppHandle) {
    let app = app.clone();
    // Making a window from inside an event handler can hang on Windows.
    thread::spawn(move || match app.get_webview_window("main") {
        Some(window) => {
            let _ = window.show();
            let _ = window.unminimize();
            let _ = window.set_focus();
        }
        // A second request at the same moment finds the name taken, which is fine.
        None => drop(create_window(&app)),
    });
}

/// The icon drawn for the notification area: 16 px at 100% scale, and larger with the scale.
fn tray_icon(scale: f64) -> Image<'static> {
    if scale < 1.1 {
        include_image!("icons/tray-16.png")
    } else if scale < 1.6 {
        include_image!("icons/tray-24.png")
    } else {
        include_image!("icons/tray-32.png")
    }
}

/// The settings folder, and whether it is another one than the usual.
fn data_dir() -> Option<(PathBuf, bool)> {
    if let Some(dir) = std::env::var_os("WIRELESS_CONFIG_DIR") {
        return Some((dir.into(), true));
    }
    Some((PathBuf::from(std::env::var_os("LOCALAPPDATA")?).join("WireLess"), false))
}

fn main() {
    let background = std::env::args().any(|a| a == "--background");
    let Some((dir, custom)) = data_dir() else { return };
    // The name `--quit` looks for, apart for each settings folder.
    let running = format!("{}-app", names(&dir, custom).0);
    if std::env::args().any(|a| a == "--quit") {
        // Ends here: no window, no tray. Used by the installer before it touches the files.
        std::process::exit(i32::from(!win::ask_to_quit(&running, ASKED_QUIT)));
    }
    let listener = win::listen_for_quit(&running);
    let latest = Latest::default();
    let view = latest.0.clone();

    let app = tauri::Builder::default()
        // First, so that a second start ends before it does anything else.
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| show(app)))
        .manage(latest)
        .invoke_handler(tauri::generate_handler![
            get_view,
            switch_device,
            rename_device,
            set_rumble,
            set_auto_attach,
            set_start_at_login,
            set_mouse_mode,
            pair_start,
            pair_choose,
            pair_address,
            pair_code,
            pair_cancel,
            unpair,
            window_minimize,
            window_close,
            install_driver,
            restart_pc,
            open_log_folder,
            check_for_update,
            open_download_page,
        ])
        .setup(move |app| {
            app.manage(WebData(custom.then(|| dir.join("webview"))));
            if !background {
                create_window(app.handle())?;
            }

            let open = MenuItem::with_id(app, "open", "Open WireLess", true, None::<&str>)?;
            let quit = MenuItem::with_id(app, "quit", "Quit", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&open, &quit])?;
            let tray = TrayIconBuilder::with_id("main")
                .tooltip("WireLess")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .on_menu_event(|app, event| match event.id().as_ref() {
                    "open" => show(app),
                    "quit" => quit_app(app),
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } =
                        event
                    {
                        show(tray.app_handle());
                    }
                });
            // Windows would shrink the 32 px window icon; the small sizes have their own simpler art.
            let scale = app.primary_monitor().ok().flatten().map_or(1.0, |m| m.scale_factor());
            tray.icon(tray_icon(scale)).build(app)?;

            let (instance, autostart_value) = names(&dir, custom);
            let exe = std::env::current_exe()?;
            let handle = app.handle().clone();
            let store = Arc::new(Store::new(&dir));
            let setup_log = dir.join("driver-setup.log");
            let setup_log_text = setup_log.display().to_string();
            let install = bundled_installer(&exe).map(|installer| {
                Arc::new(move || driver::install(&installer, &setup_log))
                    as Arc<dyn Fn() -> driver::Installed + Send + Sync>
            });
            app.manage(LogFolder(dir.clone()));
            let log = file_log(&dir);
            let mouse = Arc::new(MouseMode::start(log.clone()));
            app.manage(mouse.clone());
            app.manage(Controller::start(Setup {
                store,
                driver: Box::new(|| Box::new(UsbipExe::installed()) as Box<dyn Driver>),
                discover: Arc::new(|| discovery::discover(discovery::SERVICE, BROWSE)),
                instance,
                autostart_value,
                autostart_command: format!("\"{}\" --background", exe.display()),
                repair_login: !custom,
                log,
                install,
                setup_log: setup_log_text,
                publish: Box::new(move |new: &View| {
                    mouse.set(new.mouse_mode && new.devices.iter().any(|d| d.state == "attached"));
                    *view.lock().unwrap_or_else(|e| e.into_inner()) = Some(new.clone());
                    let _ = handle.emit("view", new);
                }),
            }));
            if let Some(listener) = listener {
                let handle = app.handle().clone();
                thread::spawn(move || {
                    listener.wait();
                    quit_app(&handle);
                    // Keeps the name taken until this process is gone.
                    thread::park();
                    drop(listener);
                });
            }
            Ok(())
        })
        .build(tauri::generate_context!())
        .expect("WireLess could not start");

    app.run(|app, event| match event {
        // The window was closed: stay in the tray, a controller must not drop for that.
        // Quit gives a code and goes through.
        RunEvent::ExitRequested { code: None, api, .. } => api.prevent_exit(),
        // Also reached when Windows signs out or shuts down. After Quit there is nothing left.
        RunEvent::Exit => {
            stop_mouse(app);
            if let Some(controller) = app.try_state::<Controller>() {
                controller.quit(SIGN_OUT);
            }
        }
        _ => {}
    });
}
