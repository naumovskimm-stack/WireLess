//! The logic behind the window, without the window: one thread owns the connection to the TV,
//! pairing and the settings, and publishes a [`View`] after every change.

use std::fs;
use std::io::Write;
use std::net::{Ipv4Addr, SocketAddrV4};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use wireless_core::config::{ConfigError, PairedTv, Store};
use wireless_core::discovery::Found;
use wireless_core::driver::{Driver, DriverError, Installed, ReceiveMode};
use wireless_core::session::{self, Options, RunError};
use wireless_core::state::{Command, Snapshot};
use wireless_core::wire::{self, BusId, CONTROL_PORT};
use wireless_core::{pairing, win, Log};

pub mod view;

pub use view::View;
use view::{failure_code, FoundTv, Notice, Pairing};

/// How often something that failed to start is tried again.
const RETRY: Duration = Duration::from_secs(2);
const DRIVER_RECHECK: Duration = Duration::from_secs(5);
/// Longer text from the window is refused; a TV keeps 40 characters.
const MAX_NAME_BYTES: usize = 256;

/// The parts that touch the outside world; tests replace them.
pub struct Setup {
    pub store: Arc<Store>,
    pub driver: Box<dyn Fn() -> Box<dyn Driver> + Send>,
    pub discover: Arc<dyn Fn() -> Vec<Found> + Send + Sync>,
    /// Held while this program is the one talking to the TV; shared with the command line.
    pub instance: String,
    /// The value under the Windows `Run` key.
    pub autostart_value: String,
    pub autostart_command: String,
    /// Point an outdated sign-in entry of ours at this program. Off with a settings folder of its own.
    pub repair_login: bool,
    pub log: Log,
    /// Runs the bundled driver installer; None in a copy that is not installed.
    pub install: Option<Arc<dyn Fn() -> Installed + Send + Sync>>,
    /// Where that installer writes its log.
    pub setup_log: String,
    pub publish: Box<dyn Fn(&View) + Send>,
}

/// The names that keep a copy with its own settings folder apart from the real one.
pub fn names(dir: &Path, custom: bool) -> (String, String) {
    let mut instance = "WireLess-run".to_string();
    let mut autostart = "WireLess".to_string();
    if custom {
        let hash = wire::to_hex(&wire::sha256(&[dir.to_string_lossy().as_bytes()])[..4]);
        instance += &hash;
        autostart = format!("{autostart}-{hash}");
    }
    (instance, autostart)
}

/// To `wireless.log` in the settings folder, which is replaced once it passes 1 MiB.
pub fn file_log(dir: &Path) -> Log {
    let _ = fs::create_dir_all(dir);
    let path = dir.join("wireless.log");
    if fs::metadata(&path).is_ok_and(|m| m.len() > 1 << 20) {
        let _ = fs::rename(&path, dir.join("wireless.old.log"));
    }
    let file = Mutex::new(fs::OpenOptions::new().create(true).append(true).open(path).ok());
    Arc::new(move |line: &str| {
        if let Some(file) = file.lock().unwrap_or_else(|e| e.into_inner()).as_mut() {
            let _ = writeln!(file, "{}  {line}", win::local_time());
        }
    })
}

/// Whether a `Run` entry starts another copy of this window program in the background, and so is
/// one we wrote ourselves and then left behind. Anything else is left alone.
fn outdated_entry(entry: &str, ours: &str) -> bool {
    fn program(command: &str) -> Option<&str> {
        let path = command.strip_prefix('"')?.strip_suffix("\" --background")?;
        let name = path.rsplit(['\\', '/']).next()?;
        (!path.contains('"') && name.eq_ignore_ascii_case("wireless-app.exe")).then_some(path)
    }
    matches!((program(entry), program(ours)), (Some(old), Some(new)) if !old.eq_ignore_ascii_case(new))
}

/// The notice for a sign-in entry that Windows did not write. Error 5 is "access denied".
fn login_failure(error: &std::io::Error) -> &'static str {
    if error.raw_os_error() == Some(5) { "login_blocked" } else { "save_failed" }
}

/// The address without its port.
fn host(address: &str) -> String {
    address.rsplit_once(':').map_or(address, |(host, _)| host).to_string()
}

/// `a.b.c.d` or `a.b.c.d:port`.
fn parse_address(text: &str) -> Option<SocketAddrV4> {
    let text = text.trim();
    text.parse::<SocketAddrV4>()
        .ok()
        .or_else(|| text.parse::<Ipv4Addr>().ok().map(|ip| SocketAddrV4::new(ip, CONTROL_PORT)))
}

enum Message {
    Snapshot(u64, Snapshot),
    Ended(u64, Option<String>),
    Get(Sender<View>),
    Switch(BusId, bool),
    Rename(BusId, Option<String>),
    Rumble(BusId, bool),
    AutoAttach(bool),
    StartAtLogin(bool),
    MouseMode(bool),
    PairStart,
    PairChoose(usize),
    PairAddress(SocketAddrV4),
    PairCode(String),
    PairCancel,
    Unpair,
    Found(u64, Vec<Found>),
    CodeAsked(u64),
    CodeRight(u64),
    Paired(u64, Result<PairedTv, String>),
    InstallDriver,
    DriverInstalled(Installed),
    Quit(Sender<()>),
}

/// What the window can ask for. Every argument is checked here or by the owning thread.
#[derive(Clone)]
pub struct Controller {
    messages: Sender<Message>,
}

impl Controller {
    pub fn start(setup: Setup) -> Controller {
        let (messages, incoming) = channel();
        let owner = messages.clone();
        thread::spawn(move || Owner::new(setup, owner).serve(incoming));
        Controller { messages }
    }

    fn send(&self, message: Message) {
        let _ = self.messages.send(message);
    }

    pub fn view(&self) -> Option<View> {
        let (answer, view) = channel();
        self.send(Message::Get(answer));
        view.recv_timeout(Duration::from_secs(20)).ok()
    }

    /// Only a bus ID of the protocol's form is taken, and only one in the current list is used.
    pub fn switch(&self, busid: &str, on: bool) -> bool {
        let Some(busid) = BusId::parse(busid) else { return false };
        self.send(Message::Switch(busid, on));
        true
    }

    /// None goes back to the maker's name. The TV does the real cleaning.
    pub fn rename(&self, busid: &str, name: Option<String>) -> bool {
        let Some(busid) = BusId::parse(busid) else { return false };
        if name.as_ref().is_some_and(|n| n.len() > MAX_NAME_BYTES) {
            return false;
        }
        self.send(Message::Rename(busid, name));
        true
    }

    pub fn rumble(&self, busid: &str, on: bool) -> bool {
        let Some(busid) = BusId::parse(busid) else { return false };
        self.send(Message::Rumble(busid, on));
        true
    }

    pub fn set_auto_attach(&self, on: bool) {
        self.send(Message::AutoAttach(on));
    }

    pub fn set_start_at_login(&self, on: bool) {
        self.send(Message::StartAtLogin(on));
    }

    pub fn set_mouse_mode(&self, on: bool) {
        self.send(Message::MouseMode(on));
    }

    pub fn pair_start(&self) {
        self.send(Message::PairStart);
    }

    /// One of the listed TVs.
    pub fn pair_choose(&self, index: usize) {
        self.send(Message::PairChoose(index));
    }

    pub fn pair_address(&self, text: &str) -> bool {
        let Some(address) = parse_address(text) else { return false };
        self.send(Message::PairAddress(address));
        true
    }

    /// Six digits; spaces are allowed.
    pub fn pair_code(&self, text: &str) -> bool {
        let digits: String = text.chars().filter(|c| !c.is_whitespace()).collect();
        if digits.len() != 6 || !digits.bytes().all(|b| b.is_ascii_digit()) {
            return false;
        }
        self.send(Message::PairCode(digits));
        true
    }

    /// Also closes the pairing screen.
    pub fn pair_cancel(&self) {
        self.send(Message::PairCancel);
    }

    pub fn unpair(&self) {
        self.send(Message::Unpair);
    }

    /// Only after the user chose it on the card. Takes nothing from the window.
    pub fn install_driver(&self) {
        self.send(Message::InstallDriver);
    }

    /// True only while a restart is what the driver card asks for.
    pub fn restart_wanted(&self) -> bool {
        self.view().is_some_and(|v| v.driver == Some("restart"))
    }

    /// Detaches everything and waits for it, at most `limit`.
    pub fn quit(&self, limit: Duration) {
        let (done, wait) = channel();
        self.send(Message::Quit(done));
        let _ = wait.recv_timeout(limit);
    }
}

struct Session {
    number: u64,
    stop: Arc<AtomicBool>,
    commands: Sender<Command>,
    thread: JoinHandle<()>,
}

struct Attempt {
    number: u64,
    found: Vec<Found>,
    code: Option<Sender<String>>,
    cancel: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}

struct Owner {
    setup: Setup,
    messages: Sender<Message>,
    view: View,
    published: Option<View>,
    instance: Option<win::Instance>,
    session: Option<Session>,
    pairing: Option<Attempt>,
    numbers: u64,
    next_retry: Instant,
    next_driver_check: Instant,
    damaged: bool,
    /// Notices are numbered here, once for the life of the program: the window remembers the
    /// last number it showed, and each connection starts its own count at 1.
    notices: u64,
    /// Connection number and its own notice number of the last one taken over.
    reported: Option<(u64, u64)>,
}

impl Owner {
    fn new(setup: Setup, messages: Sender<Message>) -> Owner {
        let view = View {
            connection: "not_paired",
            driver: None,
            driver_found: String::new(),
            can_install: setup.install.is_some(),
            installing: false,
            install_failed: None,
            tv_name: String::new(),
            tv_address: String::new(),
            version: env!("CARGO_PKG_VERSION"),
            auto_attach_new: true,
            start_at_login: false,
            mouse_mode: true,
            cli_starts_at_login: false,
            devices: Vec::new(),
            notice: None,
            pairing: None,
        };
        Owner {
            setup,
            messages,
            view,
            published: None,
            instance: None,
            session: None,
            pairing: None,
            numbers: 0,
            next_retry: Instant::now(),
            next_driver_check: Instant::now(),
            damaged: false,
            notices: 0,
            reported: None,
        }
    }

    fn serve(mut self, incoming: Receiver<Message>) {
        (self.setup.log)("started. USB data travels over your network without encryption");
        self.ensure_session();
        self.repair_login();
        self.read_login();
        loop {
            self.publish();
            match incoming.recv_timeout(Duration::from_millis(500)) {
                Ok(Message::Quit(done)) => {
                    self.cancel_pairing();
                    self.stop_session();
                    self.instance = None;
                    (self.setup.log)("stopped");
                    let _ = done.send(());
                    return;
                }
                Ok(message) => self.handle(message),
                Err(RecvTimeoutError::Timeout) => self.tick(),
                Err(RecvTimeoutError::Disconnected) => return,
            }
        }
    }

    fn publish(&mut self) {
        if self.published.as_ref() != Some(&self.view) {
            (self.setup.publish)(&self.view);
            self.published = Some(self.view.clone());
        }
    }

    fn tick(&mut self) {
        let now = Instant::now();
        if self.session.is_none() && self.pairing.is_none() {
            if now >= self.next_retry {
                self.ensure_session();
            }
            if now >= self.next_driver_check {
                let problem = (self.setup.driver)().check().err();
                self.view.set_driver(problem.as_ref());
                // A working driver is not asked again and again.
                self.next_driver_check = now + if problem.is_some() { DRIVER_RECHECK } else { Duration::from_secs(3600) };
            }
        }
    }

    /// An update in another folder leaves the sign-in entry on the old program, which would then
    /// start first and keep this one out. Only while the user's switch is on.
    fn repair_login(&mut self) {
        if !self.setup.repair_login || !self.setup.store.load().is_ok_and(|c| c.settings.start_at_login) {
            return;
        }
        let command = &self.setup.autostart_command;
        if !win::autostart(&self.setup.autostart_value).is_some_and(|entry| outdated_entry(&entry, command)) {
            return;
        }
        match win::set_autostart(&self.setup.autostart_value, Some(command)) {
            Ok(()) => (self.setup.log)("start at sign-in now starts this version"),
            Err(e) => (self.setup.log)(&format!("start at sign-in could not be updated: {e}")),
        }
    }

    fn read_login(&mut self) {
        let entry = win::autostart(&self.setup.autostart_value);
        self.view.start_at_login = entry.as_deref() == Some(self.setup.autostart_command.as_str());
        self.view.cli_starts_at_login = !self.view.start_at_login && entry.is_some_and(|e| e.ends_with(" run --background"));
    }

    fn failed(&mut self, failure: &'static str) {
        self.notice(String::new(), failure);
    }

    fn notice(&mut self, name: String, failure: &'static str) {
        self.notices += 1;
        self.view.notice = Some(Notice { number: self.notices, name, failure });
    }

    /// The command line writes the same settings file, and the lock on it only works inside one
    /// program, so this one leaves the file alone meanwhile.
    fn read_only(&self) -> bool {
        self.view.connection == "cli_running"
    }

    /// The pairing, the settings and whether the command line holds the TV.
    fn ensure_session(&mut self) {
        self.next_retry = Instant::now() + RETRY;
        if self.session.is_some() || self.pairing.is_some() {
            return;
        }
        let config = match self.setup.store.load() {
            Ok(config) => config,
            Err(ConfigError::Damaged(path)) => {
                (self.setup.log)(&ConfigError::Damaged(path).to_string());
                self.damaged = true;
                self.idle("settings_damaged");
                return;
            }
            Err(e) => {
                (self.setup.log)(&e.to_string());
                return;
            }
        };
        self.view.auto_attach_new = config.settings.auto_attach_new;
        self.view.mouse_mode = config.settings.mouse_mode;
        let Some(paired) = config.paired_tv else {
            // Only damage seen in this run: an old renamed file must not be blamed for ever.
            self.idle(if self.damaged { "settings_damaged" } else { "not_paired" });
            return;
        };
        self.view.tv_name = wire::clean(&paired.name);
        self.view.tv_address = host(&paired.last_address);
        if self.instance.is_none() {
            self.instance = win::single_instance(&self.setup.instance);
        }
        if self.instance.is_none() {
            self.idle("cli_running");
            return;
        }
        self.numbers += 1;
        let number = self.numbers;
        let stop = Arc::new(AtomicBool::new(false));
        let (commands, incoming) = channel();
        let report = self.messages.clone();
        let discover = self.setup.discover.clone();
        let options = Options {
            mode: ReceiveMode::Default,
            discover: Box::new(move || discover()),
            report: Box::new(move |snapshot| {
                let _ = report.send(Message::Snapshot(number, snapshot.clone()));
            }),
            commands: incoming,
            request_limit: session::REQUEST_LIMIT,
        };
        let store = self.setup.store.clone();
        let driver = (self.setup.driver)();
        let log = self.setup.log.clone();
        let ended = self.messages.clone();
        let flag = stop.clone();
        let thread = thread::spawn(move || {
            let problem = match session::run(store, driver, options, flag, log.clone()) {
                Ok(()) => None,
                Err(e) => {
                    log(&e.to_string());
                    Some(match e {
                        RunError::Config(ConfigError::Damaged(_)) => "damaged".into(),
                        other => other.to_string(),
                    })
                }
            };
            let _ = ended.send(Message::Ended(number, problem));
        });
        self.session = Some(Session { number, stop, commands, thread });
        self.view.connection = "searching";
    }

    /// No connection: only what is stored is shown.
    fn idle(&mut self, connection: &'static str) {
        self.view.connection = connection;
        self.view.devices.clear();
        if connection != "cli_running" {
            self.view.tv_name.clear();
            self.view.tv_address.clear();
        }
    }

    /// Detaches what is attached and ends the connection.
    fn stop_session(&mut self) {
        if let Some(session) = self.session.take() {
            session.stop.store(true, Ordering::SeqCst);
            let _ = session.thread.join();
        }
    }

    fn command(&mut self, command: Command) -> bool {
        self.session.as_ref().is_some_and(|s| s.commands.send(command).is_ok())
    }

    fn cancel_pairing(&mut self) {
        if let Some(mut attempt) = self.pairing.take() {
            attempt.cancel.store(true, Ordering::SeqCst);
            attempt.code = None;
            // It ends within a moment, except while it is still connecting.
            if let Some(thread) = attempt.thread.take() {
                let until = Instant::now() + Duration::from_secs(1);
                while !thread.is_finished() && Instant::now() < until {
                    thread::sleep(Duration::from_millis(20));
                }
            }
        }
        self.view.pairing = None;
    }

    fn current(&self, number: u64) -> bool {
        self.pairing.as_ref().is_some_and(|a| a.number == number)
    }

    fn step(&mut self, step: &'static str) {
        if let Some(pairing) = self.view.pairing.as_mut() {
            pairing.step = step;
        }
    }

    fn handle(&mut self, message: Message) {
        match message {
            Message::Get(answer) => {
                let _ = answer.send(self.view.clone());
            }
            Message::Snapshot(number, snapshot) => {
                if self.session.as_ref().is_some_and(|s| s.number == number) {
                    self.view.take(&snapshot);
                    if let Some(n) = &snapshot.notice
                        && self.reported != Some((number, n.number))
                    {
                        self.reported = Some((number, n.number));
                        self.notice(n.name.clone(), failure_code(n.failure));
                    }
                    // Discovery may have found the TV at a new address.
                    if let Ok(config) = self.setup.store.load()
                        && let Some(paired) = config.paired_tv
                    {
                        self.view.tv_address = host(&paired.last_address);
                    }
                }
            }
            Message::Ended(number, problem) => {
                if self.session.as_ref().is_some_and(|s| s.number == number) {
                    self.session = None;
                    self.damaged |= problem.as_deref() == Some("damaged");
                    self.next_retry = Instant::now() + RETRY;
                    if self.damaged {
                        self.idle("settings_damaged");
                    }
                }
            }
            Message::Switch(busid, on) => {
                if self.view.devices.iter().any(|d| d.busid == busid.as_str()) {
                    self.command(Command::Switch { busid, on });
                }
            }
            Message::Rename(busid, name) => {
                if self.view.devices.iter().any(|d| d.busid == busid.as_str()) {
                    self.command(Command::Rename { busid, name });
                }
            }
            Message::Rumble(busid, on) => {
                if self.view.devices.iter().any(|d| d.busid == busid.as_str()) {
                    self.command(Command::Rumble { busid, on });
                }
            }
            Message::AutoAttach(_) | Message::StartAtLogin(_) | Message::MouseMode(_) if self.read_only() => {}
            Message::AutoAttach(on) => {
                if !self.command(Command::AutoAttachNew(on)) {
                    match self.setup.store.update(|c| c.settings.auto_attach_new = on) {
                        Ok(()) => self.view.auto_attach_new = on,
                        Err(e) => {
                            (self.setup.log)(&e.to_string());
                            self.failed("save_failed");
                        }
                    }
                }
            }
            Message::StartAtLogin(on) => self.start_at_login(on),
            Message::MouseMode(on) => match self.setup.store.update(|c| c.settings.mouse_mode = on) {
                Ok(()) => self.view.mouse_mode = on,
                Err(e) => {
                    (self.setup.log)(&e.to_string());
                    self.failed("save_failed");
                }
            },
            Message::PairStart => self.pair_start(),
            Message::PairChoose(index) => {
                let found = self.pairing.as_ref().and_then(|a| a.found.get(index)).cloned();
                if let Some(found) = found {
                    self.pair_connect(found.address, found.name);
                }
            }
            Message::PairAddress(address) => {
                let name = self
                    .pairing
                    .as_ref()
                    .and_then(|a| a.found.iter().find(|f| f.address.ip() == address.ip()))
                    .map(|f| (f.address, f.name.clone()));
                match name {
                    Some((found, name)) => self.pair_connect(found, name),
                    None => self.pair_connect(address, address.ip().to_string()),
                }
            }
            Message::PairCode(digits) => {
                let waiting = self.view.pairing.as_ref().is_some_and(|p| p.step == "code");
                if waiting && let Some(code) = self.pairing.as_mut().and_then(|a| a.code.take()) {
                    let _ = code.send(digits);
                }
            }
            Message::PairCancel => {
                self.cancel_pairing();
                self.ensure_session();
            }
            Message::Unpair => {
                self.cancel_pairing();
                self.stop_session();
                match self.setup.store.update(|c| c.paired_tv = None) {
                    Ok(()) => {
                        (self.setup.log)("forgot the TV");
                        self.damaged = false;
                    }
                    Err(e) => {
                        (self.setup.log)(&e.to_string());
                        self.failed("save_failed");
                    }
                }
                self.ensure_session();
            }
            Message::Found(number, found) => {
                if self.current(number)
                    && let Some(pairing) = self.view.pairing.as_mut()
                    && pairing.step == "searching"
                {
                    pairing.tvs = found
                        .iter()
                        .map(|f| FoundTv { name: wire::clean(&f.name), address: f.address.ip().to_string() })
                        .collect();
                    pairing.step = "choose";
                    if let Some(attempt) = self.pairing.as_mut() {
                        attempt.found = found;
                    }
                }
            }
            Message::CodeAsked(number) if self.current(number) => self.step("code"),
            Message::CodeRight(number) if self.current(number) => self.step("confirm"),
            Message::Paired(number, result) if self.current(number) => {
                let saved = result.and_then(|tv| {
                    let name = wire::clean(&tv.name);
                    self.setup.store.update(|c| c.paired_tv = Some(tv)).map_err(|e| e.to_string())?;
                    Ok(name)
                });
                self.pairing = None;
                match saved {
                    Ok(name) => {
                        (self.setup.log)(&format!("paired with {name}"));
                        self.damaged = false;
                        self.view.pairing = Some(Pairing { tv_name: name, ..Pairing::step("done") });
                        self.ensure_session();
                    }
                    Err(error) => {
                        (self.setup.log)(&format!("pairing failed: {error}"));
                        if let Some(pairing) = self.view.pairing.as_mut() {
                            pairing.step = "failed";
                            pairing.error = Some(error);
                        }
                    }
                }
            }
            Message::InstallDriver => self.install_driver(),
            Message::DriverInstalled(outcome) => {
                self.view.installing = false;
                match outcome {
                    Installed::Done => {
                        (self.setup.log)("installed the USB driver; the PC has to restart");
                        self.view.set_driver(Some(&DriverError::RestartNeeded));
                    }
                    Installed::Refused => (self.setup.log)("the USB driver was not installed: Windows was told no"),
                    Installed::Failed => {
                        (self.setup.log)(&format!("the USB driver could not be installed, see {}", self.setup.setup_log));
                        self.view.install_failed = Some(self.setup.setup_log.clone());
                    }
                }
                self.next_driver_check = Instant::now();
            }
            Message::CodeAsked(_) | Message::CodeRight(_) | Message::Paired(..) | Message::Quit(_) => {}
        }
    }

    /// Only for a missing or a wrong driver. With either, we cannot have anything attached.
    fn install_driver(&mut self) {
        let Some(install) = self.setup.install.clone() else { return };
        if self.view.installing || !matches!(self.view.driver, Some("missing" | "version")) {
            return;
        }
        self.view.installing = true;
        self.view.install_failed = None;
        let messages = self.messages.clone();
        thread::spawn(move || {
            let _ = messages.send(Message::DriverInstalled(install()));
        });
    }

    fn start_at_login(&mut self, on: bool) {
        let command = on.then_some(self.setup.autostart_command.as_str());
        let done = win::set_autostart(&self.setup.autostart_value, command)
            .map_err(|e| (login_failure(&e), format!("Windows refused: {e}")))
            .and_then(|()| {
                self.setup.store.update(|c| c.settings.start_at_login = on).map_err(|e| ("save_failed", e.to_string()))
            });
        if let Err((failure, e)) = done {
            (self.setup.log)(&e);
            self.failed(failure);
        }
        self.read_login();
    }

    /// Opens the pairing screen and looks for TVs. The old connection ends first.
    fn pair_start(&mut self) {
        self.cancel_pairing();
        self.stop_session();
        if self.instance.is_none() {
            self.instance = win::single_instance(&self.setup.instance);
        }
        if self.instance.is_none() {
            self.idle("cli_running");
            return;
        }
        self.numbers += 1;
        let number = self.numbers;
        let cancel = Arc::new(AtomicBool::new(false));
        self.pairing = Some(Attempt { number, found: Vec::new(), code: None, cancel, thread: None });
        self.view.pairing = Some(Pairing::step("searching"));
        let discover = self.setup.discover.clone();
        let messages = self.messages.clone();
        thread::spawn(move || {
            let _ = messages.send(Message::Found(number, discover()));
        });
    }

    fn pair_connect(&mut self, address: SocketAddrV4, name: String) {
        let Some(attempt) = self.pairing.as_mut() else { return };
        if attempt.thread.is_some() {
            return;
        }
        let identity = match self.setup.store.identity() {
            Ok(identity) => identity,
            Err(e) => {
                (self.setup.log)(&e.to_string());
                self.failed("save_failed");
                return;
            }
        };
        let (code, typed) = channel();
        attempt.code = Some(code);
        let number = attempt.number;
        let cancel = attempt.cancel.clone();
        let messages = self.messages.clone();
        attempt.thread = Some(thread::spawn(move || {
            let asked = messages.clone();
            let right = messages.clone();
            let result = pairing::pair(
                address,
                &identity,
                &typed,
                &cancel,
                move || {
                    let _ = asked.send(Message::CodeAsked(number));
                },
                move || {
                    let _ = right.send(Message::CodeRight(number));
                },
            );
            let _ = messages.send(Message::Paired(number, result.map_err(|e| plain(&e))));
        }));
        if let Some(pairing) = self.view.pairing.as_mut() {
            pairing.step = "connecting";
            pairing.tv_name = wire::clean(&name);
        }
    }
}

/// A sentence for the window.
fn plain(error: &pairing::PairError) -> String {
    use pairing::PairError as E;
    match error {
        E::Connect(_) => "The TV did not answer. Check that it is on and the address is right.".into(),
        E::Lost(_) => "The connection to the TV was lost.".into(),
        E::Version => "The TV app and this program are different versions. Update both.".into(),
        E::WrongCode => "That is not the code on the TV. Nothing was paired.".into(),
        E::Refused(reason) => match reason.as_str() {
            "closed" => "First choose \"Pair a PC\" on the TV.".into(),
            "busy" => "Another PC is pairing with the TV.".into(),
            "denied" => "Deny was chosen on the TV.".into(),
            "timeout" => "Pairing on the TV timed out.".into(),
            _ => "The TV refused pairing.".into(),
        },
        E::Unexpected => "The TV sent something unexpected.".into(),
        E::Cancelled => "Cancelled.".into(),
    }
}

#[cfg(test)]
mod tests {
    use std::io::Error;

    use super::login_failure;

    /// P-L4: only "access denied" gets the message about Windows or the antivirus.
    #[test]
    fn a_refused_sign_in_entry_has_its_own_message() {
        assert_eq!(login_failure(&Error::from_raw_os_error(5)), "login_blocked");
        assert_eq!(login_failure(&Error::from_raw_os_error(2)), "save_failed");
        assert_eq!(login_failure(&Error::other("no code")), "save_failed");
        let text = include_str!("../../src/text.js");
        assert!(text.contains("case 'login_blocked': return 'Windows or your antivirus blocked this change.';"));
        assert!(text.contains("default: return 'The setting could not be saved.';"));
    }
}
