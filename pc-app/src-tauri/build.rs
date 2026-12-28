fn main() {
    // Listing our commands makes each one need its own permission in capabilities/.
    let commands = tauri_build::AppManifest::new().commands(&[
        "get_view",
        "switch_device",
        "rename_device",
        "set_rumble",
        "set_auto_attach",
        "set_start_at_login",
        "set_mouse_mode",
        "pair_start",
        "pair_choose",
        "pair_address",
        "pair_code",
        "pair_cancel",
        "unpair",
        "window_minimize",
        "window_close",
        "install_driver",
        "restart_pc",
        "open_log_folder",
        "check_for_update",
        "open_download_page",
    ]);
    tauri_build::try_build(tauri_build::Attributes::new().app_manifest(commands)).expect("build script failed");
}
