// The real backend when the page runs inside the app, the fake one everywhere else.

export async function connect(show) {
  const tauri = window.__TAURI__;
  if (!tauri) {
    const { fake } = await import('./fake.js');
    return fake(show);
  }
  const { invoke } = tauri.core;
  let live = false;
  await tauri.event.listen('view', (event) => { live = true; show(event.payload); });
  const first = await invoke('get_view');
  // An event that arrived meanwhile is newer.
  if (first && !live) show(first);
  return {
    switchDevice: (busid, on) => invoke('switch_device', { busid, on }),
    renameDevice: (busid, name) => invoke('rename_device', { busid, name }),
    setRumble: (busid, on) => invoke('set_rumble', { busid, on }),
    setAutoAttach: (on) => invoke('set_auto_attach', { on }),
    setStartAtLogin: (on) => invoke('set_start_at_login', { on }),
    setMouseMode: (on) => invoke('set_mouse_mode', { on }),
    pairStart: () => invoke('pair_start'),
    pairChoose: (index) => invoke('pair_choose', { index }),
    pairAddress: (address) => invoke('pair_address', { address }),
    pairCode: (code) => invoke('pair_code', { code }),
    pairCancel: () => invoke('pair_cancel'),
    unpair: () => invoke('unpair'),
    minimize: () => invoke('window_minimize'),
    close: () => invoke('window_close'),
    installDriver: () => invoke('install_driver'),
    restartPc: () => invoke('restart_pc'),
    openLogs: () => invoke('open_log_folder'),
    checkForUpdate: () => invoke('check_for_update'),
    openDownloadPage: () => invoke('open_download_page'),
  };
}
