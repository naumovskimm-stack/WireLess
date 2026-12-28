// Sample data for the page in an ordinary browser: `index.html?scenario=devices&page=settings`.
// Nothing here talks to a TV or a PC. All names are examples.

const device = (busid, name, state, extra = {}) => ({
  busid, name, original_name: null, rumble: null, vid: '2dc8', pid: '310a', state, kind: 'controller', reason: null, wanted: true,
  busy: false,
  ...extra,
});
const failed = (busid, name, reason) => device(busid, name, 'error', { reason });

const base = {
  connection: 'connected', driver: null, driverFound: '', canInstall: true, installing: false, installFailed: null, tvName: 'Living room TV', tvAddress: '192.168.1.20', version: '1.0.0', autoAttachNew: true, mouseMode: true,
  startAtLogin: true, cliStartsAtLogin: false, notice: null, pairing: null, devices: [],
};

const typical = [
  device('1-1', 'Game controller', 'attached'),
  device('1-2', 'Racing wheel', 'available', { kind: 'other' }),
  device('1-3', 'Flight stick', 'needs_permission'),
];

// The same example devices as in the user's picture, for comparing.
const picture = [
  device('1-1', 'Logitech K400 Keyboard', 'attached', { kind: 'keyboard' }),
  device('1-2', 'SanDisk Ultra 64 GB', 'attached', { kind: 'drive' }),
  device('1-3', 'Xbox Wireless Controller', 'available'),
  device('1-4', 'USB Serial Adapter', 'available', { kind: 'serial' }),
];

const states = [
  device('1-1', 'Switched off', 'available'),
  device('1-2', 'Waiting for permission', 'needs_permission'),
  device('1-3', 'On its way', 'enabled'),
  device('1-4', 'Ready, not wanted here', 'enabled', { wanted: false }),
  device('1-5', 'In use', 'attached'),
  device('1-6', 'Webcam', 'unsupported'),
  device('1-7', 'Switch request open', 'available', { busy: true }),
];

const reasons = [
  'permission_denied', 'claim_failed', 'storage_mounted', 'duplicate_key', 'device_gone',
  'timeout', 'driver_missing', 'driver_error', 'usb_stuck', 'anything_else',
].map((reason, i) => failed(`2-${i + 1}`, `Device with ${reason.replaceAll('_', ' ')}`, reason));

// Two controllers of one make, one of them renamed, and one the TV cannot rename yet.
const maker = '8BitDo Ultimate 2C Wireless Controller';
const renamable = [
  device('1-1', 'Blue controller', 'attached', { original_name: maker, rumble: true }),
  device('1-2', maker, 'available', { original_name: maker, rumble: false }),
  device('1-3', maker, 'needs_permission'),
];

const tvs = [{ name: 'Living room TV', address: '192.168.1.20' }, { name: 'Bedroom TV', address: '192.168.1.31' }];
const pairing = (step, extra = {}) => ({
  connection: 'not_paired', tvName: '', tvAddress: '', startAtLogin: false,
  pairing: { step, tvs: [], tvName: 'Living room TV', error: null, ...extra },
});

export const SCENARIOS = {
  devices: { devices: typical },
  picture: { devices: picture, tvAddress: '192.168.1.42' },
  states: { devices: states },
  reasons: { devices: reasons },
  empty: {},
  rename: { devices: renamable },
  rename_fails: { devices: renamable },
  cannot_rename: { devices: renamable, notice: { number: 1, name: 'Blue controller', failure: 'cannot_rename' } },
  long_name: { devices: [device('1-1', 'A controller with a very long name that goes on and on <b>x</b>', 'attached')] },
  not_paired: { connection: 'not_paired', tvName: '', tvAddress: '', startAtLogin: false },
  searching: { connection: 'searching' },
  offline: { connection: 'offline', devices: typical },
  wrong_tv: { connection: 'wrong_tv', devices: typical },
  forgotten: { connection: 'forgotten' },
  version: { connection: 'version' },
  settings_damaged: { connection: 'settings_damaged', tvName: '', tvAddress: '', startAtLogin: false },
  cli_running: { connection: 'cli_running', startAtLogin: false, cliStartsAtLogin: true },
  driver_missing: { driver: 'missing', devices: typical.slice(1) },
  driver_version: { driver: 'version', driverFound: '0.9.7.7', devices: typical.slice(1) },
  driver_restart: { driver: 'restart', devices: typical.slice(1) },
  driver_error: { driver: 'error', devices: typical.slice(1) },
  driver_installing: { driver: 'missing', installing: true, devices: typical.slice(1) },
  driver_failed: { driver: 'missing', installFailed: 'C:\\Users\\example\\AppData\\Local\\WireLess\\driver-setup.log', devices: typical.slice(1) },
  driver_portable: { driver: 'missing', canInstall: false, devices: typical.slice(1) },
  no_answer: { devices: typical, notice: { number: 1, name: 'Racing wheel', failure: 'no_answer' } },
  unknown_device: { devices: typical, notice: { number: 1, name: 'Racing wheel', failure: 'unknown_device' } },
  connection_lost: { connection: 'offline', devices: typical, notice: { number: 1, name: 'Racing wheel', failure: 'connection_lost' } },
  unpair: { devices: typical },
  pair_searching: pairing('searching'),
  pair_choose: pairing('choose', { tvs }),
  pair_none_found: pairing('choose'),
  pair_connecting: pairing('connecting'),
  pair_code: pairing('code'),
  pair_confirm: pairing('confirm'),
  pair_done: { ...pairing('done'), connection: 'connected', tvName: 'Living room TV' },
  pair_failed: pairing('failed', { error: 'That is not the code on the TV. Nothing was paired.' }),
};

export function fake(show) {
  const query = new URLSearchParams(location.search);
  let view = structuredClone({ ...base, ...(SCENARIOS[query.get('scenario')] ?? SCENARIOS.devices) });
  const change = (patch) => { view = { ...view, ...patch }; show(view); };
  const step = (name, extra) => change({ pairing: { tvs: [], tvName: 'Living room TV', error: null, ...extra, step: name } });
  const update = (busid, patch) => change({ devices: view.devices.map((d) => (d.busid === busid ? { ...d, ...patch } : d)) });
  change({});
  return {
    minimize() {},
    close() {},
    openLogs() {},
    // `?update=1.0.4` shows a newer version, `?update=fail` a failed check, `?update=slow` a slow one.
    async checkForUpdate() {
      if (query.get('update') === 'fail') throw new Error('offline');
      if (query.get('update') === 'slow') return new Promise((done) => setTimeout(done, 4000, null));
      return query.get('update');
    },
    openDownloadPage() {},
    restartPc() {},
    installDriver() {
      change({ installing: true });
      setTimeout(() => change({ installing: false, driver: 'restart' }), 900);
    },
    switchDevice(busid, on) {
      update(busid, { busy: true });
      setTimeout(() => update(busid, { busy: false, wanted: true, state: on ? 'attached' : 'available' }), 600);
    },
    renameDevice(busid, name) {
      update(busid, { busy: true });
      setTimeout(() => {
        const device = view.devices.find((d) => d.busid === busid);
        if (query.get('scenario') === 'rename_fails') {
          update(busid, { busy: false });
          change({ notice: { number: (view.notice?.number ?? 0) + 1, name: device.name, failure: 'cannot_rename' } });
        } else {
          update(busid, { busy: false, name: name ?? device.original_name });
        }
      }, 600);
    },
    setRumble(busid, on) {
      update(busid, { busy: true });
      setTimeout(() => update(busid, { busy: false, rumble: on }), 600);
    },
    setAutoAttach: (on) => change({ autoAttachNew: on }),
    setStartAtLogin: (on) => change({ startAtLogin: on }),
    setMouseMode: (on) => change({ mouseMode: on }),
    pairStart: () => step('choose', { tvs }),
    pairChoose: () => step('code'),
    async pairAddress(address) {
      if (!/^\d+\.\d+\.\d+\.\d+(:\d+)?$/.test(address.trim())) return false;
      step('code');
      return true;
    },
    async pairCode(code) {
      if (!/^\d{6}$/.test(code.replaceAll(' ', ''))) return false;
      step('confirm');
      setTimeout(() => { step('done'); change({ connection: 'connected', tvName: 'Living room TV', devices: typical }); }, 900);
      return true;
    },
    pairCancel: () => change({ pairing: null }),
    unpair: () => change({ connection: 'not_paired', tvName: '', tvAddress: '', devices: [] }),
  };
}
