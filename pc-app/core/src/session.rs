//! `run`: stay connected to the paired TV and keep its devices attached.

use std::collections::{BTreeMap, BTreeSet};
use std::net::{Ipv4Addr, SocketAddrV4};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Receiver, RecvTimeoutError, Sender};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use crate::attach::Attacher;
use crate::config::{Config, ConfigError, DeviceSetting, Identity, PairedTv, Store};
use crate::discovery::Found;
use crate::driver::{Driver, DriverError, ReceiveMode};
use crate::link::{ConnectError, Link};
use crate::pairing::{greet, PairError};
use crate::state::{Board, Command, Connection, DeviceView, Failure, Notice, Report, Snapshot};
use crate::wire::{self, BusId, Device};
use crate::Log;

/// How long the TV has to answer a switch request.
pub const REQUEST_LIMIT: Duration = Duration::from_secs(10);
/// How often an unusable driver is looked at again.
const DRIVER_RECHECK: Duration = Duration::from_secs(5);

pub struct Options {
    pub mode: ReceiveMode,
    /// Looks for TVs on the network.
    pub discover: Box<dyn Fn() -> Vec<Found> + Send>,
    /// Receives a snapshot of everything whenever something changes.
    pub report: Report,
    /// Requests from a user interface; a dropped sender is fine.
    pub commands: Receiver<Command>,
    pub request_limit: Duration,
}

#[derive(Debug)]
pub enum RunError {
    NotPaired,
    Config(ConfigError),
}

impl std::fmt::Display for RunError {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        match self {
            RunError::NotPaired => write!(f, "No TV is paired. Run `wireless pair` first."),
            RunError::Config(e) => write!(f, "{e}"),
        }
    }
}

impl From<ConfigError> for RunError {
    fn from(e: ConfigError) -> Self {
        RunError::Config(e)
    }
}

// One event per message from the TV: size does not matter here.
#[allow(clippy::large_enum_variant)]
enum Event {
    Connected(u64, Ipv4Addr, Vec<Device>),
    Changed(String, Device),
    Detach(i64, Option<BusId>),
    Disconnected,
    Wanted(BusId),
    Quit,
}

/// The driver is slow, so it has its own thread and the connection keeps its pings.
fn worker(mut attacher: Attacher, events: Receiver<Event>, out: Sender<(u64, Value)>, board: Arc<Board>) {
    let mut connection = 0;
    let mut check = Instant::now();
    loop {
        // Looked at once at the start and on each connection, then only while it is broken.
        if Instant::now() >= check {
            let problem = attacher.check_driver();
            check = Instant::now() + if problem.is_some() { DRIVER_RECHECK } else { Duration::from_secs(3600) };
            board.change(|s| s.driver = problem);
        }
        match events.recv_timeout(Duration::from_millis(200)) {
            Ok(Event::Connected(n, tv, list)) => {
                connection = n;
                check = Instant::now();
                attacher.connected(tv, list, Instant::now());
            }
            Ok(Event::Changed(change, device)) => attacher.changed(&change, device, Instant::now()),
            Ok(Event::Detach(id, busid)) => attacher.detach_requested(id, busid),
            Ok(Event::Disconnected) => attacher.disconnected(Instant::now()),
            Ok(Event::Wanted(busid)) => attacher.wanted_now(&busid, Instant::now()),
            Ok(Event::Quit) | Err(RecvTimeoutError::Disconnected) => break,
            Err(RecvTimeoutError::Timeout) => attacher.tick(Instant::now()),
        }
        for message in attacher.take() {
            // A failed attach may mean the driver went away.
            if matches!(message["reason"].as_str(), Some("driver_missing" | "driver_error")) {
                check = Instant::now();
                let missing = message["reason"] == "driver_missing";
                board.change(|s| {
                    if missing && s.driver.is_none() {
                        s.driver = Some(DriverError::Missing);
                    }
                });
            }
            if out.send((connection, message)).is_err() {
                return;
            }
        }
    }
    attacher.shutdown();
}

/// Whether a device is attached by itself; a new final key is remembered. If the file cannot be
/// read, for example while antivirus holds it, what was last loaded counts: a controller in use
/// must not be detached for that.
fn auto_attach(store: &Store, key: &str, last: &mut Config) -> bool {
    let decide = |config: &mut Config| {
        let default = config.settings.auto_attach_new;
        // A provisional key must never be stored.
        if key.ends_with(":?") {
            return default;
        }
        match config.devices.iter().find(|d| d.key == key) {
            Some(device) => device.auto_attach,
            None => {
                config.devices.push(DeviceSetting { key: key.into(), auto_attach: default });
                default
            }
        }
    };
    let mut read = None;
    // An error after the read, while saving, leaves the value in place.
    let _ = store.update(|config| {
        read = Some(decide(config));
        last.clone_from(config);
    });
    read.unwrap_or_else(|| decide(&mut last.clone()))
}

/// What this PC wants for a key, without remembering anything.
fn wanted(store: &Store, key: &str) -> bool {
    store.load().is_ok_and(|config| {
        config.devices.iter().find(|d| d.key == key).map_or(config.settings.auto_attach_new, |d| d.auto_attach)
    })
}

fn want(store: &Store, key: &str) -> Result<(), ConfigError> {
    store.update(|config| match config.devices.iter_mut().find(|d| d.key == key) {
        Some(device) => device.auto_attach = true,
        None => config.devices.push(DeviceSetting { key: key.into(), auto_attach: true }),
    })
}

struct Request {
    busid: BusId,
    name: String,
    until: Instant,
}

/// Switch requests and what the snapshot needs to know about them.
struct Switches<'a> {
    store: &'a Store,
    board: &'a Board,
    events: &'a Sender<Event>,
    log: &'a Log,
    commands: Receiver<Command>,
    limit: Duration,
    pending: BTreeMap<i64, Request>,
    /// Switched on while the key was still provisional; remembered once it is final.
    later: BTreeSet<BusId>,
    next_id: i64,
    notices: u64,
}

impl Switches<'_> {
    fn failed(&mut self, name: String, failure: Failure) {
        self.notices += 1;
        let number = self.notices;
        self.board.change(|s| s.notice = Some(Notice { number, name, failure }));
    }

    /// Makes `wanted` and `busy` match the settings and the open requests.
    fn refresh(&self) {
        let auto_attach_new = self.store.load().map(|c| c.settings.auto_attach_new).ok();
        self.board.change(|s| {
            if let Some(value) = auto_attach_new {
                s.auto_attach_new = value;
            }
            for device in &mut s.devices {
                device.wanted = wanted(self.store, &device.key);
                device.busy = self.pending.values().any(|r| r.busid == device.busid);
            }
        });
    }

    /// Adds or replaces one device of the TV's list.
    fn upsert(&mut self, device: &Device) {
        if !device.key.ends_with(":?")
            && self.later.remove(&device.busid)
            && let Err(e) = want(self.store, &device.key)
        {
            (self.log)(&e.to_string());
        }
        let view = DeviceView {
            busid: device.busid.clone(),
            key: device.key.clone(),
            name: device.name.clone(),
            original_name: device.original_name.clone(),
            rumble: device.rumble,
            vid: device.vid.clone(),
            pid: device.pid.clone(),
            state: device.state.clone(),
            reason: device.reason.clone(),
            kind: device.kind.clone(),
            // Right from the start, so that no snapshot shows a switch that jumps.
            wanted: wanted(self.store, &device.key),
            busy: self.pending.values().any(|r| r.busid == device.busid),
        };
        self.board.change(|s| {
            match s.devices.iter_mut().find(|d| d.busid == view.busid) {
                Some(old) => *old = view,
                None => s.devices.push(view),
            }
            s.devices.sort_by(|a, b| a.busid.cmp(&b.busid));
        });
    }

    fn remove(&mut self, busid: &BusId) {
        self.later.remove(busid);
        self.board.change(|s| s.devices.retain(|d| d.busid != *busid));
    }

    /// The TV replied to request `id`; `error` holds its code when it refused.
    fn answered(&mut self, id: i64, error: Option<&str>) {
        if let Some(request) = self.pending.remove(&id) {
            match error {
                None => {}
                Some("unknown_device") => self.failed(request.name, Failure::UnknownDevice),
                Some("cannot_rename" | "bad_name") => self.failed(request.name, Failure::CannotRename),
                Some("cannot_rumble") => self.failed(request.name, Failure::CannotRumble),
                Some(_) => self.failed(request.name, Failure::NoAnswer),
            }
        }
    }

    fn lost(&mut self) {
        self.later.clear();
        if let Some(name) = std::mem::take(&mut self.pending).into_values().next().map(|r| r.name) {
            self.failed(name, Failure::ConnectionLost);
        }
    }

    /// Handles what the interface asked for; returns the messages for the TV.
    fn take(&mut self, connected: bool) -> Vec<Value> {
        let mut out = Vec::new();
        let late: Vec<i64> = self.pending.iter().filter(|(_, r)| r.until <= Instant::now()).map(|(id, _)| *id).collect();
        let mut changed = !late.is_empty();
        for id in late {
            if let Some(request) = self.pending.remove(&id) {
                self.later.remove(&request.busid);
                self.failed(request.name, Failure::NoAnswer);
            }
        }
        while let Ok(command) = self.commands.try_recv() {
            changed = true;
            match command {
                Command::AutoAttachNew(value) => {
                    if let Err(e) = self.store.update(|c| c.settings.auto_attach_new = value) {
                        (self.log)(&e.to_string());
                    }
                }
                Command::Switch { busid, on } => out.extend(self.switch(busid, on, connected)),
                Command::Rename { busid, name } => out.extend(self.rename(busid, name, connected)),
                Command::Rumble { busid, on } => out.extend(self.rumble(busid, on, connected)),
            }
        }
        if changed {
            self.refresh();
        }
        out
    }

    /// Waits in the same queue as the switch: one open request per device.
    fn rename(&mut self, busid: BusId, name: Option<String>, connected: bool) -> Option<Value> {
        let device = self.board.read(|s| s.devices.iter().find(|d| d.busid == busid).cloned())?;
        if device.original_name.is_none() || self.pending.values().any(|r| r.busid == busid) {
            return None;
        }
        if !connected {
            self.failed(device.name, Failure::ConnectionLost);
            return None;
        }
        self.next_id += 1;
        let request = Request { busid: busid.clone(), name: device.name, until: Instant::now() + self.limit };
        self.pending.insert(self.next_id, request);
        Some(json!({"type": "set_name", "id": self.next_id, "key": device.key, "busid": busid.as_str(), "name": name}))
    }

    /// Never sent to a TV that did not offer it.
    fn rumble(&mut self, busid: BusId, on: bool, connected: bool) -> Option<Value> {
        let device = self.board.read(|s| s.devices.iter().find(|d| d.busid == busid).cloned())?;
        if device.rumble.is_none() || self.pending.values().any(|r| r.busid == busid) {
            return None;
        }
        if !connected {
            self.failed(device.name, Failure::ConnectionLost);
            return None;
        }
        self.next_id += 1;
        let request = Request { busid: busid.clone(), name: device.name, until: Instant::now() + self.limit };
        self.pending.insert(self.next_id, request);
        Some(json!({"type": "set_rumble", "id": self.next_id, "key": device.key, "busid": busid.as_str(), "on": on}))
    }

    fn switch(&mut self, busid: BusId, on: bool, connected: bool) -> Option<Value> {
        let device = self.board.read(|s| s.devices.iter().find(|d| d.busid == busid).cloned())?;
        if !connected {
            self.failed(device.name, Failure::ConnectionLost);
            return None;
        }
        if device.state == "unsupported" || self.pending.values().any(|r| r.busid == busid) {
            return None;
        }
        if on {
            if device.key.ends_with(":?") {
                self.later.insert(busid.clone());
            } else if let Err(e) = want(self.store, &device.key) {
                (self.log)(&e.to_string());
            }
            let _ = self.events.send(Event::Wanted(busid.clone()));
            let off_on_tv = device.state == "available"
                || (device.state == "error" && device.reason.as_deref() == Some("permission_denied"));
            if !off_on_tv {
                return None;
            }
        } else {
            self.later.remove(&busid);
        }
        self.next_id += 1;
        let request = Request { busid: busid.clone(), name: device.name, until: Instant::now() + self.limit };
        self.pending.insert(self.next_id, request);
        Some(json!({"type": "set_enabled", "id": self.next_id, "key": device.key, "busid": busid.as_str(), "enabled": on}))
    }
}

/// Runs until `stop` is set, then detaches what it attached.
pub fn run(
    store: Arc<Store>,
    driver: Box<dyn Driver>,
    options: Options,
    stop: Arc<AtomicBool>,
    log: Log,
) -> Result<(), RunError> {
    let config = store.load()?;
    let Some(mut paired) = config.paired_tv.clone() else { return Err(RunError::NotPaired) };
    let snapshot = Snapshot::new(paired.name.clone(), config.settings.auto_attach_new);
    let identity = store.identity()?;
    let (events, incoming) = channel();
    let (outgoing, answers) = channel();
    let wanted_store = store.clone();
    let mut last = config;
    let attacher = Attacher::new(
        driver,
        options.mode,
        Box::new(move |key| auto_attach(&wanted_store, key, &mut last)),
        log.clone(),
    );
    let board = Arc::new(Board::new(snapshot, options.report));
    let shown = board.clone();
    let worker = thread::spawn(move || worker(attacher, incoming, outgoing, shown));
    let mut switches = Switches {
        store: &store,
        board: &board,
        events: &events,
        log: &log,
        commands: options.commands,
        limit: options.request_limit,
        pending: BTreeMap::new(),
        later: BTreeSet::new(),
        next_id: 0,
        notices: 0,
    };

    let mut connection = 0;
    let mut failures = 0;
    let mut said = String::new();
    let result = loop {
        if stop.load(Ordering::SeqCst) {
            break Ok(());
        }
        match store.load() {
            Ok(config) => match config.paired_tv {
                Some(now) => paired = now,
                None => break Err(RunError::NotPaired),
            },
            // Locked for a moment: ending here would detach everything, so go on as before.
            Err(ConfigError::Io(e)) => log(&format!("{}; keeping what was loaded", ConfigError::Io(e))),
            Err(e) => break Err(e.into()),
        }
        let (problem, state) = match find(&paired, &identity, &options.discover) {
            Ok(link) => {
                connection += 1;
                let mut connected = false;
                let session = Session { store: &store, identity: &identity, events: &events, answers: &answers, log: &log };
                let ended = session.serve(link, connection, &stop, &mut connected, &mut switches);
                let _ = events.send(Event::Disconnected);
                if connected {
                    failures = 0;
                    said.clear();
                }
                ended
            }
            Err(problem) => problem,
        };
        if stop.load(Ordering::SeqCst) {
            break Ok(());
        }
        board.change(|s| s.connection = state);
        switches.lost();
        switches.refresh();
        // Said once, not at every attempt.
        if problem != said {
            log(&format!("{problem}; still trying"));
            said = problem;
        }
        let wait = [1, 2, 5, 10][failures.min(3)];
        failures += 1;
        let until = Instant::now() + Duration::from_secs(wait);
        while Instant::now() < until && !stop.load(Ordering::SeqCst) {
            switches.take(false);
            thread::sleep(Duration::from_millis(50));
        }
    };
    let _ = events.send(Event::Quit);
    let _ = worker.join();
    result
}

/// The last address first, then wherever discovery sees the paired TV's id.
fn find(
    paired: &PairedTv,
    identity: &Identity,
    discover: &(dyn Fn() -> Vec<Found> + Send),
) -> Result<Link, (String, Connection)> {
    let pin = wire::hex32(&paired.cert_sha256)
        .ok_or_else(|| ("the stored TV certificate is damaged".to_string(), Connection::WrongTv))?;
    let connect =
        |address: SocketAddrV4| Link::connect(address, &identity.certificate, &identity.key, Some(pin));
    let last: Option<SocketAddrV4> = paired.last_address.parse().ok();
    let first = match last.map(connect) {
        Some(Ok(link)) => return Ok(link),
        Some(Err(e)) => Some(e),
        None => None,
    };
    let mut reinstalled = None;
    for found in discover() {
        if found.id != paired.tv_id || Some(found.address) == last {
            continue;
        }
        match connect(found.address) {
            Ok(link) => return Ok(link),
            Err(ConnectError::WrongTv) => reinstalled = Some(found.address),
            Err(_) => {}
        }
    }
    let again = "If the TV app was reinstalled, run `wireless unpair` and then `wireless pair`";
    Err(match (first, reinstalled) {
        (_, Some(address)) => (format!("this is not the paired TV (at {address}). {again}"), Connection::WrongTv),
        (Some(ConnectError::WrongTv), None) => (format!("this is not the paired TV. {again}"), Connection::WrongTv),
        (Some(e @ ConnectError::Tls(_)), None) => (e.to_string(), Connection::Offline),
        _ => ("TV offline".into(), Connection::Offline),
    })
}

struct Session<'a> {
    store: &'a Store,
    identity: &'a Identity,
    events: &'a Sender<Event>,
    answers: &'a Receiver<(u64, Value)>,
    log: &'a Log,
}

impl Session<'_> {
    /// Returns why the connection ended.
    fn serve(
        &self,
        mut link: Link,
        connection: u64,
        stop: &AtomicBool,
        connected: &mut bool,
        switches: &mut Switches,
    ) -> (String, Connection) {
        let lost = || ("connection to the TV lost".to_string(), Connection::Offline);
        let hello = match greet(&mut link, self.identity) {
            Ok(hello) => hello,
            Err(e @ PairError::Version) => return (e.to_string(), Connection::Version),
            Err(e) => return (e.to_string(), Connection::Offline),
        };
        if hello.get("paired").and_then(Value::as_bool) != Some(true) {
            let problem = "the TV does not know this PC any more. Run `wireless unpair` and then `wireless pair`";
            return (problem.into(), Connection::Forgotten);
        }
        let address = link.address;
        if let Err(e) = self.store.update(|c| {
            if let Some(paired) = c.paired_tv.as_mut() {
                paired.last_address = address.to_string();
            }
        }) {
            (self.log)(&e.to_string());
        }
        let name = wire::clean(wire::text(&hello, "name").unwrap_or("TV"));
        (self.log)(&format!("connected to {name} at {}", address.ip()));
        *connected = true;
        switches.board.change(|s| s.tv_name = name);

        let mut listed = false;
        let mut rev = None;
        while !stop.load(Ordering::SeqCst) {
            let message = match link.receive() {
                Ok(message) => message,
                Err(e) => return (format!("connection to the TV lost ({e})"), Connection::Offline),
            };
            if let Some(message) = message {
                let number = message.get("rev").and_then(Value::as_i64);
                match wire::text(&message, "type") {
                    Some("device_list") => {
                        let (Some(number), Some(list)) = (number, message.get("devices").and_then(Value::as_array))
                        else {
                            return ("the TV sent a damaged device list".into(), Connection::Offline);
                        };
                        rev = Some(number);
                        let list: Vec<Device> = list.iter().filter_map(Device::parse).collect();
                        // One snapshot for the whole replacement, with the old requests gone.
                        listed = true;
                        switches.lost();
                        switches.board.change(|s| {
                            s.devices.retain(|d| list.iter().any(|new| new.busid == d.busid));
                        });
                        for device in &list {
                            switches.upsert(device);
                        }
                        switches.board.change(|s| s.connection = Connection::Connected);
                        switches.refresh();
                        let _ = self.events.send(Event::Connected(connection, *address.ip(), list));
                    }
                    Some("device_changed") => {
                        if number.is_none() || rev.and_then(|r: i64| r.checked_add(1)) != number {
                            return ("a change from the TV was missed".into(), Connection::Offline);
                        }
                        rev = number;
                        let change = wire::clean(wire::text(&message, "change").unwrap_or("state"));
                        if let Some(device) = message.get("device").and_then(Device::parse) {
                            if change == "unplugged" {
                                switches.remove(&device.busid);
                            } else {
                                switches.upsert(&device);
                            }
                            let _ = self.events.send(Event::Changed(change, device));
                        }
                        if let Some(id) = message.get("re").and_then(Value::as_i64) {
                            switches.answered(id, None);
                        }
                        switches.refresh();
                    }
                    Some("detach_request") => {
                        if let Some(id) = message.get("id").and_then(Value::as_i64) {
                            let busid = wire::text(&message, "busid").and_then(BusId::parse);
                            let _ = self.events.send(Event::Detach(id, busid));
                        }
                    }
                    Some("error") => {
                        let code = wire::clean(wire::text(&message, "code").unwrap_or("unknown"));
                        (self.log)(&format!("the TV reports: {code}"));
                        if let Some(id) = message.get("re").and_then(Value::as_i64) {
                            switches.answered(id, Some(&code));
                            switches.refresh();
                        }
                    }
                    Some("hello") => {}
                    _ => {
                        let answer = json!({
                            "type": "error", "re": message.get("id"),
                            "code": "unknown_type", "message": "unknown message",
                        });
                        if link.send(&answer).is_err() {
                            return lost();
                        }
                    }
                }
            }
            // Answers meant for an earlier connection are dropped.
            while let Ok((n, answer)) = self.answers.try_recv() {
                if n == connection && link.send(&answer).is_err() {
                    return lost();
                }
            }
            for request in switches.take(listed) {
                if link.send(&request).is_err() {
                    return lost();
                }
            }
        }
        ("stopping".into(), Connection::Offline)
    }
}

#[cfg(test)]
mod tests {
    use std::os::windows::fs::OpenOptionsExt;

    use super::*;

    #[test]
    fn an_unreadable_settings_file_keeps_the_last_loaded_value() {
        let dir = std::env::temp_dir().join(format!("wireless-test-locked-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let store = Store::new(&dir);
        store
            .update(|c| {
                c.settings.auto_attach_new = false;
                c.devices.push(DeviceSetting { key: "a:b:on".into(), auto_attach: true });
            })
            .unwrap();
        let mut last = store.load().unwrap();
        assert!(auto_attach(&store, "a:b:on", &mut last));
        assert!(!auto_attach(&store, "a:b:new", &mut last));

        // Held without sharing, as a scanner may do.
        let held = std::fs::OpenOptions::new().read(true).share_mode(0).open(dir.join("config.json")).unwrap();
        assert!(store.load().is_err());
        assert!(auto_attach(&store, "a:b:on", &mut last), "still wanted");
        assert!(!auto_attach(&store, "a:b:new", &mut last));
        assert!(!auto_attach(&store, "a:b:other", &mut last));
        drop(held);
        std::fs::remove_dir_all(dir).unwrap();
    }
}
