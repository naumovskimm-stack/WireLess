// Draws the view. Names come from the TV, so text is only ever set as text.
import { connect } from './backend.js';
import { icon } from './icons.js';
import { CONNECTIONS, deviceWords, driverCard, noticeText, pairingText, switchOn } from './text.js';

const $ = (id) => document.getElementById(id);
const cards = new Map();
let view;
let backend;
let seenNotice = 0;
let noticeTimer;
let shownStep;
let page;
let paired;
const TITLES = { devices: 'Devices on your TV', connection: 'Connection', settings: 'Settings' };
// When each device started waiting to be attached.
const waiting = new Map();
const STALL = 10000;

function stalled(device, connected) {
  if (!connected || device.state !== 'enabled' || !device.wanted) {
    waiting.delete(device.busid);
    return false;
  }
  if (!waiting.has(device.busid)) {
    waiting.set(device.busid, Date.now());
    setTimeout(drawDevices, STALL + 50);
  }
  return Date.now() - waiting.get(device.busid) >= STALL;
}

function setSwitch(button, on, disabled, busy = false) {
  button.setAttribute('aria-checked', String(on));
  button.setAttribute('aria-busy', String(busy));
  // Not `disabled`: that would drop the keyboard focus while waiting.
  button.setAttribute('aria-disabled', String(disabled));
}

const off = (button) => button.getAttribute('aria-disabled') === 'true';

const find = (busid) => view.devices.find((d) => d.busid === busid);

/** Swaps the name for its text field, and back. */
function editName(element, open) {
  element.querySelector('.heading').hidden = open;
  element.querySelector('.edit').hidden = !open;
}

const editing = (element) => !element.querySelector('.edit').hidden;

function closeName(element) {
  editName(element, false);
  element.querySelector('.rename').focus();
}

/** null goes back to the maker's name. Only the TV's answer changes what is shown. */
function saveName(element, busid, name) {
  // A switch request is still open: keep the field, so nothing typed is lost.
  if (find(busid).busy) return;
  closeName(element);
  backend.renameDevice(busid, name);
}

function card(busid) {
  const element = $('device').content.firstElementChild.cloneNode(true);
  const button = element.querySelector('.switch');
  button.addEventListener('click', () => {
    if (!off(button)) backend.switchDevice(busid, button.getAttribute('aria-checked') !== 'true');
  });
  const rumble = element.querySelector('.rumble');
  rumble.addEventListener('click', () => {
    if (!off(rumble)) backend.setRumble(busid, rumble.getAttribute('aria-pressed') !== 'true');
  });
  const pencil = element.querySelector('.rename');
  const form = element.querySelector('.edit');
  const input = form.querySelector('input');
  pencil.addEventListener('click', () => {
    if (off(pencil)) return;
    const device = find(busid);
    input.value = device.name;
    input.setAttribute('aria-label', `New name for ${device.name}`);
    form.querySelector('.original').hidden = device.name === device.original_name;
    editName(element, true);
    input.focus();
    input.select();
  });
  form.addEventListener('submit', (event) => {
    event.preventDefault();
    const name = input.value.trim();
    if (name === find(busid).name) closeName(element);
    else saveName(element, busid, name || null);
  });
  form.querySelector('.cancel').addEventListener('click', () => closeName(element));
  form.querySelector('.original').addEventListener('click', () => saveName(element, busid, null));
  form.addEventListener('keydown', (event) => {
    if (event.key !== 'Escape') return;
    event.preventDefault();
    closeName(element);
  });
  return element;
}

function drawDevices() {
  const list = $('devices');
  const connected = view.connection === 'connected';
  const present = new Set(view.devices.map((d) => d.busid));
  for (const [busid, element] of cards) {
    if (present.has(busid)) continue;
    // Keep the keyboard somewhere sensible when the focused device goes away.
    if (element.contains(document.activeElement)) {
      (element.nextElementSibling ?? element.previousElementSibling)?.querySelector('.switch').focus();
    }
    element.remove();
    cards.delete(busid);
    waiting.delete(busid);
  }
  view.devices.forEach((device, index) => {
    let element = cards.get(device.busid);
    if (!element) {
      element = card(device.busid);
      cards.set(device.busid, element);
    }
    if (list.children[index] !== element) list.insertBefore(element, list.children[index] ?? null);
    const tile = element.querySelector('.tile');
    if (tile.dataset.kind !== device.kind) {
      tile.dataset.kind = device.kind;
      tile.replaceChildren(icon(device.kind));
    }
    const name = element.querySelector('.name');
    name.textContent = device.name;
    name.title = `${device.name} (${device.vid}:${device.pid})`;
    const pencil = element.querySelector('.rename');
    const renamable = connected && !!device.original_name;
    if (!renamable && editing(element)) {
      const held = element.contains(document.activeElement);
      editName(element, false);
      if (held) element.querySelector('.switch').focus();
    }
    pencil.hidden = !renamable;
    pencil.setAttribute('aria-label', `Rename ${device.name}`);
    pencil.title = `Rename ${device.name}`;
    pencil.setAttribute('aria-disabled', String(device.busy));
    const rumble = element.querySelector('.rumble');
    const rumbles = connected && typeof device.rumble === 'boolean';
    if (!rumbles && document.activeElement === rumble) element.querySelector('.switch').focus();
    rumble.hidden = !rumbles;
    rumble.textContent = device.rumble ? 'Rumble on' : 'Rumble off';
    rumble.setAttribute('aria-label', `Rumble for ${device.name}`);
    rumble.setAttribute('aria-pressed', String(!!device.rumble));
    rumble.setAttribute('aria-disabled', String(device.busy));
    const words = deviceWords(device, stalled(device, connected));
    const line = device.busy ? 'Waiting for the TV' : words.line;
    element.querySelector('.line').textContent = line;
    element.classList.toggle('dim', !connected);
    const pill = element.querySelector('.word');
    pill.textContent = words.word;
    pill.dataset.tone = words.tone;
    const button = element.querySelector('.switch');
    button.setAttribute('aria-label', `${device.name}: ${words.word}. ${line}`);
    setSwitch(button, switchOn(device), !connected || device.busy || device.state === 'unsupported', device.busy);
  });
  const empty = $('empty');
  empty.hidden = view.devices.length > 0;
  empty.textContent = view.connection === 'connected'
    ? 'No devices. Plug a controller or other USB device into the TV.'
    : view.connection === 'not_paired'
      ? 'Pair your TV to see its USB devices here.'
      : 'No devices to show.';
}

/** The line under the page title. */
function count() {
  if (page !== 'devices') return '';
  if (view.connection !== 'connected') return 'Not connected to the TV';
  const attached = view.devices.filter((d) => d.state === 'attached').length;
  return `${view.devices.length} plugged in · ${attached} attached to this PC`;
}

function show(next) {
  const pages = Object.keys(TITLES);
  const nav = document.querySelector('nav');
  // The pill glides between pages, but is simply there on first show.
  if (page !== undefined && next !== page) nav.dataset.dir = pages.indexOf(next) > pages.indexOf(page) ? 'down' : 'up';
  nav.dataset.at = pages.indexOf(next);
  page = next;
  for (const button of document.querySelectorAll('nav button')) {
    if (button.dataset.page === page) button.setAttribute('aria-current', 'page');
    else button.removeAttribute('aria-current');
  }
  for (const name of Object.keys(TITLES)) $(`${name}-page`).hidden = name !== page;
  $('title').textContent = TITLES[page];
  $('count').textContent = count();
}

function drawNotice() {
  const notice = view.notice;
  if (!notice || notice.number === seenNotice) return;
  seenNotice = notice.number;
  $('notice-text').textContent = noticeText(notice);
  $('notice').hidden = false;
  clearTimeout(noticeTimer);
  noticeTimer = setTimeout(() => { $('notice').hidden = true; }, 10000);
}

function drawPairing() {
  const pairing = view.pairing;
  $('pairing').hidden = !pairing;
  $('tv-panel').hidden = !!pairing;
  const step = pairing?.step;
  const changed = step !== shownStep;
  shownStep = step;
  if (!pairing) return;
  $('pairing-text').textContent = pairingText(pairing);
  $('pairing-text').classList.toggle('error', step === 'failed');
  $('tvs').hidden = step !== 'choose';
  $('address-form').hidden = step !== 'choose';
  $('code-form').hidden = step !== 'code';
  $('again').hidden = step !== 'failed';
  $('cancel').textContent = step === 'done' ? 'Done' : 'Cancel';
  if (!changed) return;
  $('form-error').hidden = true;
  $('code').value = '';
  $('tvs').replaceChildren(...pairing.tvs.map((tv, index) => {
    const item = document.createElement('li');
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = `${tv.name} (${tv.address})`;
    button.addEventListener('click', () => backend.pairChoose(index));
    item.append(button);
    return item;
  }));
  const focus = step === 'code' ? $('code')
    : step === 'choose' ? ($('tvs').querySelector('button') ?? $('address'))
      : step === 'failed' ? $('again')
        : step === 'done' ? $('cancel') : $('pairing-title');
  focus.focus();
}

function drawDriver() {
  const content = driverCard(view);
  $('driver').hidden = !content;
  if (!content) return;
  if ($('driver-text').textContent !== content.text) $('driver-text').textContent = content.text;
  $('driver-button').hidden = !content.button;
  $('driver-button').textContent = content.button ?? '';
  $('driver-button').dataset.action = content.action ?? '';
}

function draw(next) {
  view = next;
  // The window is made anew each time it is opened; a notice from before it must not come back.
  if (page === undefined && window.__TAURI__) seenNotice = view.notice?.number ?? 0;
  $('app').hidden = false;
  const connection = CONNECTIONS[view.connection] ?? CONNECTIONS.offline;
  const name = view.tvName || 'No TV yet';
  for (const id of ['tv-name', 'panel-name']) $(id).textContent = name;
  $('panel-address').textContent = view.tvAddress;
  // Set only on change, so that screen readers hear it once.
  for (const id of ['tv-status', 'panel-status']) {
    if ($(id).textContent !== connection.status) $(id).textContent = connection.status;
    $(id).parentElement.dataset.tone = connection.tone;
  }
  $('panel-text').textContent = connection.text;
  $('pair').textContent = view.tvName ? 'Pair again' : 'Pair a TV';
  $('pair').hidden = view.connection === 'cli_running';
  $('unpair').hidden = !view.tvName || view.connection === 'cli_running';
  // The command line writes the same settings file meanwhile.
  const busy = view.connection === 'cli_running';
  setSwitch($('auto'), view.autoAttachNew, busy);
  setSwitch($('login'), view.startAtLogin, busy);
  setSwitch($('mouse'), view.mouseMode, busy);
  $('busy-hint').hidden = !busy;
  $('login-hint').hidden = !view.cliStartsAtLogin;
  $('version').textContent = view.version;
  drawDriver();
  // With no TV paired the app is about pairing one; pairing itself is on that page too.
  const nowPaired = view.connection !== 'not_paired' && view.connection !== 'settings_damaged';
  if (page === undefined || (paired && !nowPaired)) show(nowPaired ? 'devices' : 'connection');
  if (view.pairing && page !== 'connection') show('connection');
  paired = nowPaired;
  drawNotice();
  drawDevices();
  drawPairing();
  $('count').textContent = count();
}

function formError(text) {
  $('form-error').textContent = text;
  $('form-error').hidden = false;
}

async function start() {
  backend = await connect(draw);
  for (const button of document.querySelectorAll('nav button')) {
    button.addEventListener('click', () => {
      if (view.pairing) backend.pairCancel();
      view.pairing = null;
      drawPairing();
      show(button.dataset.page);
    });
  }
  $('driver-button').addEventListener('click', () => backend[$('driver-button').dataset.action]?.());
  $('logs').addEventListener('click', () => backend.openLogs());
  let newer = null;
  $('update').addEventListener('click', async () => {
    const button = $('update');
    if (off(button)) return;
    if (newer) return backend.openDownloadPage();
    // Not `disabled`: that would drop the keyboard focus.
    button.setAttribute('aria-busy', 'true');
    button.setAttribute('aria-disabled', 'true');
    $('update-line').textContent = 'Checking…';
    // Long enough for the bar to be seen instead of a flash.
    const shown = new Promise((done) => setTimeout(done, 400));
    let answer;
    try {
      newer = await backend.checkForUpdate();
      answer = newer ? `Version ${newer} is available.` : 'You have the newest version.';
    } catch {
      answer = 'Could not check. Is this PC online?';
    }
    await shown;
    $('update-line').textContent = answer;
    if (newer) button.textContent = 'Open download page';
    button.removeAttribute('aria-busy');
    button.removeAttribute('aria-disabled');
  });
  $('minimize').addEventListener('click', () => backend.minimize());
  $('close').addEventListener('click', () => backend.close());
  $('pair').addEventListener('click', () => backend.pairStart());
  $('again').addEventListener('click', () => backend.pairStart());
  $('cancel').addEventListener('click', () => {
    const done = view.pairing?.step === 'done';
    backend.pairCancel();
    if (done) show('devices');
    else $('title').focus();
  });
  $('auto').addEventListener('click', () => { if (!off($('auto'))) backend.setAutoAttach(!view.autoAttachNew); });
  $('login').addEventListener('click', () => { if (!off($('login'))) backend.setStartAtLogin(!view.startAtLogin); });
  $('mouse').addEventListener('click', () => { if (!off($('mouse'))) backend.setMouseMode(!view.mouseMode); });
  $('notice-close').addEventListener('click', () => { $('notice').hidden = true; });
  $('unpair').addEventListener('click', () => {
    const dialog = $('confirm');
    dialog.showModal();
    // offsetLeft and offsetTop ignore the scale of the running animation.
    const from = $('unpair').getBoundingClientRect();
    dialog.style.transformOrigin = `${from.left + from.width / 2 - dialog.offsetLeft}px ${from.top + from.height / 2 - dialog.offsetTop}px`;
  });
  $('keep').addEventListener('click', () => $('confirm').close());
  $('forget').addEventListener('click', () => { $('confirm').close(); backend.unpair(); });
  $('address-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    if (!(await backend.pairAddress($('address').value))) formError("That is not an IP address.");
  });
  $('code-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    if (!(await backend.pairCode($('code').value))) formError('The code has six digits.');
  });
  document.addEventListener('keydown', (event) => {
    if (event.key === 'Escape' && view?.pairing && !$('confirm').open) backend.pairCancel();
  });
  if (!window.__TAURI__) {
    const query = new URLSearchParams(location.search);
    if (query.get('page')) show(query.get('page'));
    // `edit=1-1` opens that device's name field, for screenshots.
    if (query.get('edit')) cards.get(query.get('edit'))?.querySelector('.rename').click();
    if (query.get('scenario') === 'unpair') {
      show('connection');
      $('confirm').showModal();
    }
  }
}

start();

// No browser menu on right-click; text fields keep theirs for copy and paste.
document.addEventListener('contextmenu', (event) => {
  if (!event.target.closest('input')) event.preventDefault();
});
