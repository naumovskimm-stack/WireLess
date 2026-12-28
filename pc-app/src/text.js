// The words for every state (docs/m3-tasks.md section 3, docs/m3-look.md section 3).

const REASONS = {
  permission_denied: 'Permission was refused. Switch on to ask again',
  claim_failed: 'The TV is using this device',
  storage_mounted: 'Eject the drive on the TV first',
  duplicate_key: 'Two identical devices. Choose one on the TV',
  device_gone: 'Unplugged',
  refused: 'Could not connect. Trying again',
  timeout: 'Could not connect. Trying again',
  network: 'Could not connect. Trying again',
  driver_missing: 'The USB driver is missing on the PC',
  driver_error: "The PC's USB driver reported an error",
  usb_stuck: 'Unplug the device and plug it in again',
};

/** The switch shows on only when the TV has the device on and this PC wants it. */
export function switchOn(device) {
  const on = ['needs_permission', 'enabled', 'attached'].includes(device.state)
    || (device.state === 'error' && device.reason !== 'permission_denied');
  return on && device.wanted;
}

// The short word in the pill and the sentence under the name (docs/m3-look.md section 3).
// stalled: on its way for more than 10 seconds. Protocol v1 cannot say why.
export function deviceWords(device, stalled = false) {
  switch (device.state) {
    case 'available': return { word: 'Available', line: 'Switch on to use it on this PC', tone: 'off' };
    case 'needs_permission': return { word: 'Waiting', line: 'Approve on the TV', tone: 'wait' };
    case 'enabled': return device.wanted && !stalled
      ? { word: 'Connecting', line: 'Getting it ready', tone: 'wait' }
      : { word: 'Ready', line: 'Ready on the TV', tone: 'off' };
    case 'attached': return { word: 'Attached', line: 'Windows sees it as plugged in here', tone: 'good' };
    case 'unsupported':
      return { word: 'Not supported', line: 'This kind of device does not work yet', tone: 'off' };
    default: return {
      word: 'Problem',
      line: (device.state === 'error' && REASONS[device.reason]) || 'Something went wrong',
      tone: 'bad',
    };
  }
}

export const CONNECTIONS = {
  not_paired: { status: 'Not paired', tone: 'off', text: 'No TV is paired yet.' },
  searching: { status: 'Looking for the TV', tone: 'wait', text: 'This takes a few seconds.' },
  connected: { status: 'Connected', tone: 'good', text: 'Devices switched on here or on the TV appear on this PC.' },
  offline: { status: 'TV offline', tone: 'off', text: 'The TV cannot be reached. WireLess keeps trying.' },
  wrong_tv: { status: 'Not the paired TV', tone: 'bad', text: "Something else answered at the TV's address." },
  forgotten: { status: 'The TV forgot this PC', tone: 'bad', text: 'The TV no longer knows this PC.' },
  version: { status: 'Update needed', tone: 'bad', text: 'The TV app and this program are different versions.' },
  settings_damaged: { status: 'Settings file damaged', tone: 'bad', text: 'A copy was kept. Pair the TV again.' },
  cli_running: { status: 'Command-line version running', tone: 'wait', text: 'It has the TV now. This app takes over when it stops.' },
};

const BEFORE = 'USB devices, including mouse and keyboard, may stop for a few seconds. Save your work and stop copying to USB drives. A restore point is recommended. The PC must restart afterwards.';

/** The driver card: what to say, and the one button, if any. */
export function driverCard({ driver, driverFound, canInstall, installing, installFailed }) {
  if (installing) return { text: 'Installing the USB driver. Answer the Windows question if it appears.' };
  const offer = (first, button) => ({
    text: [installFailed && `The driver was not installed. The setup log is here: ${installFailed}`, `${first} ${BEFORE}`]
      .filter(Boolean).join('\n'),
    button: canInstall ? button : undefined,
    action: 'installDriver',
  });
  switch (driver) {
    case 'missing':
      return offer('The USB driver is missing on this PC, so devices cannot be attached.', 'Install the driver');
    case 'version':
      return offer(`This PC has USB driver version ${driverFound}, and WireLess needs 0.9.8.1. Other programs may use the one you have.`, 'Replace it');
    case 'restart':
      return { text: 'Restart the PC to finish. Save your work first.', button: 'Restart now', action: 'restartPc' };
    case 'error': return { text: 'The USB driver on this PC is not responding.' };
    default: return null;
  }
}

export function noticeText({ failure, name }) {
  switch (failure) {
    case 'no_answer': return `The TV did not answer about ${name}.`;
    case 'unknown_device': return `${name} is no longer there.`;
    case 'connection_lost': return `The connection was lost before ${name} could change.`;
    case 'cannot_rename': return `The TV could not rename ${name}.`;
    case 'cannot_rumble': return `The TV could not change rumble for ${name}.`;
    case 'login_blocked': return 'Windows or your antivirus blocked this change.';
    default: return 'The setting could not be saved.';
  }
}

export function pairingText(pairing) {
  switch (pairing.step) {
    case 'searching': return 'Looking for TVs on this network…';
    case 'choose': return pairing.tvs.length
      ? 'On the TV, open WireLess and choose "Pair a PC". Then choose your TV here.'
      : 'No TV was found. On the TV, open WireLess and choose "Pair a PC".';
    case 'connecting': return `Connecting to ${pairing.tvName}…`;
    case 'code': return `${pairing.tvName} now shows a code. Type it here.`;
    case 'confirm': return 'The code is right. Now choose Allow on the TV.';
    case 'done': return `Paired with ${pairing.tvName}.`;
    default: return pairing.error ?? 'Pairing did not work.';
  }
}
