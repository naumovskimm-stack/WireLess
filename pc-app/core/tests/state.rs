//! What `run` reports to a user interface and how it handles requests, against a fake TV.

mod common;

use std::net::TcpListener;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::Duration;

use common::*;
use rustls::ServerConfig;
use serde_json::{json, Value};
use wireless_core::config::{DeviceSetting, PairedTv, Store};
use wireless_core::driver::{DriverError, ReceiveMode};
use wireless_core::session::{self, Options};
use wireless_core::state::{Command, Connection, Failure, Snapshot};
use wireless_core::wire::{self, BusId};

const KEY: &str = "2dc8:310a:-";

struct Client {
    store: Arc<Store>,
    driver: FakeDriver,
    listener: TcpListener,
    config: Arc<ServerConfig>,
    commands: Sender<Command>,
    snapshots: Receiver<Snapshot>,
    stop: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}

impl Client {
    fn start(name: &str, limit: Duration, prepare: impl FnOnce(&Store, &FakeDriver)) -> Client {
        let dir = std::env::temp_dir().join(format!("wireless-test-state-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let store = Arc::new(Store::new(&dir));
        let keys = Keys::new();
        let (listener, address) = listen();
        let pinned = wire::to_hex(&keys.fingerprint());
        store
            .update(|c| {
                c.paired_tv = Some(PairedTv {
                    tv_id: "tv-1".into(),
                    name: "Test TV".into(),
                    cert_sha256: pinned,
                    last_address: address.to_string(),
                })
            })
            .unwrap();
        let driver = FakeDriver::default();
        prepare(&store, &driver);
        let stop = Arc::new(AtomicBool::new(false));
        let (commands, incoming) = channel();
        let (report, snapshots) = channel();
        let options = Options {
            mode: ReceiveMode::Default,
            discover: Box::new(Vec::new),
            report: Box::new(move |s: &Snapshot| {
                let _ = report.send(s.clone());
            }),
            commands: incoming,
            request_limit: limit,
        };
        let thread = {
            let (store, driver, stop) = (store.clone(), driver.clone(), stop.clone());
            thread::spawn(move || {
                session::run(store, Box::new(driver), options, stop, Arc::new(|line: &str| println!("{line}")))
                    .unwrap();
            })
        };
        let config = server_config(&keys, &keys, &rustls::version::TLS13);
        Client { store, driver, listener, config, commands, snapshots, stop, thread: Some(thread) }
    }

    /// Accepts the PC and sends its device list.
    fn tv(&self, devices: Value) -> Tv {
        let mut tv = Tv::accept(&self.listener, &self.config);
        tv.greet(true);
        tv.send(json!({"type": "device_list", "rev": 1, "devices": devices}));
        tv
    }

    fn until(&self, what: &str, matches: impl Fn(&Snapshot) -> bool) -> Snapshot {
        let mut last = None;
        while let Ok(snapshot) = self.snapshots.recv_timeout(Duration::from_secs(8)) {
            if matches(&snapshot) {
                return snapshot;
            }
            last = Some(snapshot);
        }
        panic!("no snapshot with {what}; last: {last:?}");
    }

    fn switch(&self, on: bool) {
        self.commands.send(Command::Switch { busid: BusId::parse("1-4").unwrap(), on }).unwrap();
    }

    fn auto_attach(&self) -> Option<bool> {
        self.store.load().unwrap().devices.iter().find(|d| d.key == KEY).map(|d| d.auto_attach)
    }
}

impl Drop for Client {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        let thread = self.thread.take().unwrap();
        if !thread::panicking() {
            thread.join().unwrap();
            std::fs::remove_dir_all(self.store.dir()).unwrap();
        }
    }
}

fn changed(tv: &mut Tv, rev: i64, re: Option<&Value>, change: &str, device: Value) {
    let mut message = json!({"type": "device_changed", "rev": rev, "change": change, "device": device});
    if let Some(re) = re {
        message["re"] = re.clone();
    }
    tv.send(message);
}

fn state_is(state: &'static str) -> impl Fn(&Snapshot) -> bool {
    move |s| s.devices.first().is_some_and(|d| d.state == state)
}

#[test]
fn list_change_loss_and_reconnect_are_reported() {
    let client = Client::start("list", Duration::from_secs(10), |_, _| {});
    let first = client.until("anything", |_| true);
    assert_eq!((first.connection, first.tv_name.as_str()), (Connection::Searching, "Test TV"));
    assert!(first.auto_attach_new && first.devices.is_empty());

    let mut tv = client.tv(json!([device("1-4", "available")]));
    let listed = client.until("the list", |s| s.connection == Connection::Connected);
    assert_eq!(listed.devices.len(), 1);
    assert!(listed.devices[0].wanted && !listed.devices[0].busy);
    assert!(client.auto_attach().is_none(), "listing alone remembers nothing");

    changed(&mut tv, 2, None, "enabled", device("1-4", "enabled"));
    client.until("enabled", state_is("enabled"));
    assert_eq!(tv.expect("attach_result")["ok"], true);

    drop(tv);
    let lost = client.until("offline", |s| s.connection == Connection::Offline);
    assert_eq!(lost.devices.len(), 1, "devices stay listed");

    let mut tv = client.tv(json!([device("1-7", "available")]));
    let back = client.until("connected again", |s| s.connection == Connection::Connected);
    assert_eq!(back.devices.len(), 1);
    assert_eq!(back.devices[0].busid.as_str(), "1-7");

    changed(&mut tv, 2, None, "unplugged", device("1-7", "available"));
    client.until("no devices", |s| s.devices.is_empty());
}

#[test]
fn a_forgotten_pc_and_a_missing_driver_are_reported() {
    let client = Client::start("forgotten", Duration::from_secs(10), |_, driver| {
        driver.state().broken = Some(DriverError::Missing);
    });
    let mut tv = Tv::accept(&client.listener, &client.config);
    tv.greet(false);
    // The two are found by different threads, in either order.
    client.until("forgotten, without a driver", |s| {
        s.connection == Connection::Forgotten && s.driver == Some(DriverError::Missing)
    });
    client.driver.state().broken = None;
    client.until("a working driver", |s| s.driver.is_none());
}

#[test]
fn a_switch_is_busy_until_the_tv_answers() {
    let client = Client::start("answer", Duration::from_secs(10), |_, _| {});
    let mut tv = client.tv(json!([device("1-4", "available")]));
    client.until("the list", |s| s.connection == Connection::Connected);

    client.switch(true);
    let request = tv.expect("set_enabled");
    assert_eq!(
        (request["key"].as_str(), request["busid"].as_str(), request["enabled"].as_bool()),
        (Some(KEY), Some("1-4"), Some(true))
    );
    assert!(client.until("busy", |s| s.devices[0].busy).notice.is_none());
    assert_eq!(client.auto_attach(), Some(true));

    changed(&mut tv, 2, Some(&request["id"]), "enabled", device("1-4", "enabled"));
    let answered = client.until("the answer", |s| !s.devices[0].busy);
    assert_eq!((answered.devices[0].state.as_str(), answered.notice), ("enabled", None));
    assert_eq!(tv.expect("attach_result")["ok"], true);

    // Off: the request goes to the TV, the setting stays.
    client.switch(false);
    let request = tv.expect("set_enabled");
    assert_eq!(request["enabled"], false);
    changed(&mut tv, 3, Some(&request["id"]), "disabled", device("1-4", "available"));
    client.until("off", state_is("available"));
    assert_eq!(client.auto_attach(), Some(true));
}

fn named(name: &str) -> Value {
    let mut value = device("1-4", "available");
    value["name"] = json!(name);
    value["original_name"] = json!("Test controller");
    value
}

impl Client {
    fn rename(&self, name: Option<&str>) {
        let busid = BusId::parse("1-4").unwrap();
        self.commands.send(Command::Rename { busid, name: name.map(String::from) }).unwrap();
    }
}

#[test]
fn a_rename_is_busy_until_the_tv_answers() {
    let client = Client::start("rename", Duration::from_secs(10), |_, _| {});
    let mut tv = client.tv(json!([named("Test controller")]));
    let listed = client.until("the list", |s| s.connection == Connection::Connected);
    assert_eq!(listed.devices[0].original_name.as_deref(), Some("Test controller"));

    client.rename(Some("Blue"));
    let request = tv.expect("set_name");
    assert_eq!(
        (request["key"].as_str(), request["busid"].as_str(), request["name"].as_str()),
        (Some(KEY), Some("1-4"), Some("Blue"))
    );
    let busy = client.until("busy", |s| s.devices[0].busy);
    assert_eq!(busy.devices[0].name, "Test controller", "only the TV changes the name");
    changed(&mut tv, 2, Some(&request["id"]), "state", named("Blue"));
    let answered = client.until("the answer", |s| !s.devices[0].busy);
    assert_eq!((answered.devices[0].name.as_str(), answered.notice), ("Blue", None));

    client.rename(None);
    let request = tv.expect("set_name");
    assert!(request.as_object().unwrap().contains_key("name") && request["name"].is_null());
    changed(&mut tv, 3, Some(&request["id"]), "state", named("Test controller"));
    client.until("the maker's name", |s| !s.devices[0].busy && s.devices[0].name == "Test controller");
    assert_eq!(client.auto_attach(), None, "renaming does not switch anything");
}

#[test]
fn a_rename_that_fails_is_noticed() {
    let client = Client::start("rename-fails", Duration::from_secs(1), |_, _| {});
    let mut tv = client.tv(json!([named("Blue")]));
    client.until("the list", |s| s.connection == Connection::Connected);
    let notice = |number: u64| {
        let found = client.until("a notice", |s| s.notice.as_ref().is_some_and(|n| n.number == number));
        let notice = found.notice.unwrap();
        assert_eq!(notice.name, "Blue");
        client.until("not busy", |s| !s.devices[0].busy);
        notice.failure
    };

    let codes = [
        ("cannot_rename", Failure::CannotRename),
        ("bad_name", Failure::CannotRename),
        ("unknown_device", Failure::UnknownDevice),
        ("unknown_type", Failure::NoAnswer),
    ];
    for (number, (code, failure)) in (1..).zip(codes) {
        client.rename(Some("Red"));
        let request = tv.expect("set_name");
        tv.send(json!({"type": "error", "re": request["id"], "code": code}));
        assert_eq!(notice(number), failure, "{code}");
    }
    client.rename(Some("Red"));
    tv.expect("set_name");
    assert_eq!(notice(5), Failure::NoAnswer);
    client.rename(Some("Red"));
    tv.expect("set_name");
    drop(tv);
    assert_eq!(notice(6), Failure::ConnectionLost);
}

#[test]
fn an_older_tv_is_never_asked_to_rename() {
    let client = Client::start("rename-old", Duration::from_secs(10), |_, _| {});
    let mut tv = client.tv(json!([device("1-4", "available")]));
    let listed = client.until("the list", |s| s.connection == Connection::Connected);
    assert_eq!(listed.devices[0].original_name, None);
    client.rename(Some("Blue"));
    client.switch(true);
    // The first thing that arrives is the switch.
    tv.expect("set_enabled");
}

#[test]
fn unknown_device_no_answer_and_loss_are_noticed() {
    let client = Client::start("failures", Duration::from_secs(1), |_, _| {});
    let mut tv = client.tv(json!([device("1-4", "available")]));
    client.until("the list", |s| s.connection == Connection::Connected);

    client.switch(true);
    let request = tv.expect("set_enabled");
    tv.send(json!({"type": "error", "re": request["id"], "code": "unknown_device", "message": "gone"}));
    let refused = client.until("a notice", |s| s.notice.is_some()).notice.unwrap();
    assert_eq!((refused.failure, refused.name.as_str()), (Failure::UnknownDevice, "Test controller"));
    client.until("not busy", |s| !s.devices[0].busy);

    client.switch(true);
    tv.expect("set_enabled");
    let late = client.until("a timeout", |s| s.notice.as_ref().is_some_and(|n| n.number == 2));
    assert_eq!(late.notice.unwrap().failure, Failure::NoAnswer);
    let after = client.until("not busy", |s| !s.devices[0].busy);
    assert_eq!(after.devices[0].state, "available", "back to what the TV said");

    client.switch(true);
    tv.expect("set_enabled");
    drop(tv);
    let lost = client.until("a loss", |s| s.notice.as_ref().is_some_and(|n| n.number == 3));
    assert_eq!(lost.notice.unwrap().failure, Failure::ConnectionLost);
    client.until("not busy and offline", |s| s.connection == Connection::Offline && !s.devices[0].busy);

    // Without a connection a request fails at once.
    client.switch(true);
    client.until("another notice", |s| s.notice.as_ref().is_some_and(|n| n.number == 4));
}

#[test]
fn switching_on_what_the_tv_already_offers_attaches_at_once() {
    let client = Client::start("wanted", Duration::from_secs(10), |store, _| {
        store.update(|c| c.devices.push(DeviceSetting { key: KEY.into(), auto_attach: false })).unwrap();
    });
    let mut tv = client.tv(json!([device("1-4", "enabled")]));
    let listed = client.until("the list", |s| s.connection == Connection::Connected);
    assert!(!listed.devices[0].wanted);
    thread::sleep(Duration::from_millis(500));
    assert_eq!(client.driver.state().count("attach 1-4"), 0);

    client.switch(true);
    // Well before the 10 s recheck; and the TV is already on, so it is not asked.
    assert_eq!(tv.expect("attach_result")["ok"], true);
    client.until("wanted", |s| s.devices[0].wanted && !s.devices[0].busy);
}

#[test]
fn a_new_key_is_remembered_once_it_is_final() {
    let client = Client::start("provisional", Duration::from_secs(10), |_, _| {});
    client.commands.send(Command::AutoAttachNew(false)).unwrap();
    let mut provisional = device("1-4", "available");
    provisional["key"] = json!("2dc8:310a:?");
    let mut tv = client.tv(json!([provisional]));
    client.until("the list", |s| s.connection == Connection::Connected && !s.auto_attach_new);

    client.switch(true);
    let request = tv.expect("set_enabled");
    changed(&mut tv, 2, Some(&request["id"]), "enabled", device("1-4", "needs_permission"));
    client.until("the answer", state_is("needs_permission"));
    assert_eq!(client.auto_attach(), Some(true));
    changed(&mut tv, 3, None, "state", device("1-4", "enabled"));
    assert_eq!(tv.expect("attach_result")["ok"], true);
}

#[test]
fn vibration_is_switched_only_when_the_tv_offers_it() {
    let client = Client::start("rumble", Duration::from_secs(10), |_, _| {});
    let mut value = named("Blue");
    value["rumble"] = json!(true);
    let mut tv = client.tv(json!([value.clone()]));
    let listed = client.until("the list", |s| s.connection == Connection::Connected);
    assert_eq!(listed.devices[0].rumble, Some(true));

    let busid = BusId::parse("1-4").unwrap();
    client.commands.send(Command::Rumble { busid: busid.clone(), on: false }).unwrap();
    let request = tv.expect("set_rumble");
    assert_eq!((request["busid"].as_str(), request["on"].as_bool()), (Some("1-4"), Some(false)));
    value["rumble"] = json!(false);
    changed(&mut tv, 2, Some(&request["id"]), "state", value);
    client.until("off", |s| !s.devices[0].busy && s.devices[0].rumble == Some(false));

    client.commands.send(Command::Rumble { busid, on: true }).unwrap();
    let request = tv.expect("set_rumble");
    tv.send(json!({"type": "error", "re": request["id"], "code": "cannot_rumble"}));
    client.until("a notice", |s| s.notice.as_ref().is_some_and(|n| n.failure == Failure::CannotRumble));
}
