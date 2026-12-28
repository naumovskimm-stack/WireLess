//! The controller against a fake TV and a fake driver. Its own settings folder, instance name
//! and start-at-sign-in value; the real ones are never used.

#[path = "../../core/tests/common/mod.rs"]
mod common;

use std::sync::mpsc::{channel, Receiver};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use common::*;
use serde_json::json;
use wireless_controller::{names, Controller, Setup, View};
use wireless_core::config::{PairedTv, Store};
use wireless_core::discovery::Found;
use wireless_core::driver::{DriverError, Installed};
use wireless_core::{pairing, win, wire, Log};

const NONCE: [u8; 32] = [7; 32];
const OURS: &str = "\"C:\\x\\wireless-app.exe\" --background";

struct App {
    controller: Controller,
    views: Receiver<View>,
    store: Arc<Store>,
    instance: String,
    autostart: String,
}

impl App {
    fn start(name: &str, found: Vec<Found>, prepare: impl FnOnce(&Store, &str)) -> App {
        let log: Log = Arc::new(|line: &str| println!("{line}"));
        App::start_with(name, found, FakeDriver::default(), None, log, prepare)
    }

    fn start_with(
        name: &str,
        found: Vec<Found>,
        driver: FakeDriver,
        install: Option<Arc<dyn Fn() -> Installed + Send + Sync>>,
        log: Log,
        prepare: impl FnOnce(&Store, &str),
    ) -> App {
        App::start_as(name, found, driver, install, log, true, |store, instance, _| prepare(store, instance))
    }

    /// `repair_login` is false for a program with a settings folder of its own.
    #[allow(clippy::too_many_arguments)]
    fn start_as(
        name: &str,
        found: Vec<Found>,
        driver: FakeDriver,
        install: Option<Arc<dyn Fn() -> Installed + Send + Sync>>,
        log: Log,
        repair_login: bool,
        prepare: impl FnOnce(&Store, &str, &str),
    ) -> App {
        let dir = std::env::temp_dir().join(format!("wireless-test-app-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let store = Arc::new(Store::new(&dir));
        let (instance, autostart) = names(&dir, true);
        assert!(autostart.starts_with("WireLess-"), "never the real value");
        prepare(&store, &instance, &autostart);
        let (publish, views) = channel();
        let controller = Controller::start(Setup {
            store: store.clone(),
            driver: Box::new(move || Box::new(driver.clone())),
            discover: Arc::new(move || found.clone()),
            instance: instance.clone(),
            autostart_value: autostart.clone(),
            autostart_command: OURS.into(),
            repair_login,
            log,
            install,
            setup_log: r"C:\x\driver-setup.log".into(),
            publish: Box::new(move |view| {
                let _ = publish.send(view.clone());
            }),
        });
        App { controller, views, store, instance, autostart }
    }

    fn until(&self, what: &str, matches: impl Fn(&View) -> bool) -> View {
        let mut last = None;
        while let Ok(view) = self.views.recv_timeout(Duration::from_secs(8)) {
            if matches(&view) {
                return view;
            }
            last = Some(view);
        }
        panic!("no view with {what}; last: {last:?}");
    }

    fn step(&self, step: &'static str) -> View {
        self.until(step, move |v| v.pairing.as_ref().is_some_and(|p| p.step == step))
    }
}

impl Drop for App {
    fn drop(&mut self) {
        self.controller.quit(Duration::from_secs(10));
        let _ = win::set_autostart(&self.autostart, None);
        let _ = std::fs::remove_dir_all(self.store.dir());
    }
}

#[test]
fn pairing_connecting_and_unpairing() {
    let tv_keys = Keys::new();
    let (listener, address) = listen();
    let config = server_config(&tv_keys, &tv_keys, &rustls::version::TLS13);
    let found = vec![Found { name: "Living room".into(), id: "tv-1".into(), address }];
    let app = App::start("pair", found, |_, _| {});
    app.until("not paired", |v| v.connection == "not_paired");

    let (show, shown) = channel::<String>();
    let fingerprint = tv_keys.fingerprint();
    let tv = thread::spawn(move || {
        let mut tv = Tv::accept(&listener, &config);
        tv.greet(false);
        tv.expect("pair_request");
        tv.send(json!({"type": "pair_nonce", "nonce": wire::to_hex(&NONCE)}));
        let reveal = tv.expect("pair_reveal");
        let pc_nonce = wire::hex32(reveal["nonce"].as_str().unwrap()).unwrap();
        show.send(pairing::code(&fingerprint, &tv.client_fingerprint(), &NONCE, &pc_nonce)).unwrap();
        tv.expect("pair_confirm");
        tv.send(json!({"type": "pair_result", "ok": true}));
        // The pairing connection closes; then the lasting one arrives.
        let mut tv = Tv::accept(&listener, &config);
        tv.greet(true);
        tv.send(json!({"type": "device_list", "rev": 1, "devices": [device("1-4", "available")]}));
        while tv.read().is_some() {}
    });

    app.controller.pair_start();
    let choose = app.step("choose").pairing.unwrap();
    assert_eq!((choose.tvs[0].name.as_str(), choose.tvs[0].address.as_str()), ("Living room", "127.0.0.1"));
    app.controller.pair_choose(0);
    app.step("code");
    let code = shown.recv_timeout(Duration::from_secs(5)).unwrap();
    assert!(app.controller.pair_code(&format!("{} {}", &code[..3], &code[3..])));
    app.step("done");
    let connected = app.until("connected", |v| v.connection == "connected" && !v.devices.is_empty());
    assert_eq!((connected.tv_name.as_str(), connected.devices[0].busid.as_str()), ("Test TV", "1-4"));
    let seen = format!("{connected:?}");
    assert!(!seen.contains("2dc8:310a:-") && !seen.contains(&code), "no key or code in the view");

    app.controller.pair_cancel();
    app.until("the screen closed", |v| v.pairing.is_none());
    app.controller.unpair();
    app.until("not paired", |v| v.connection == "not_paired" && v.devices.is_empty());
    assert!(app.store.load().unwrap().paired_tv.is_none());
    tv.join().unwrap();
}

#[test]
fn a_wrong_code_pairs_nothing_and_cancel_ends_the_wait() {
    let tv_keys = Keys::new();
    let (listener, address) = listen();
    let config = server_config(&tv_keys, &tv_keys, &rustls::version::TLS13);
    let app = App::start("wrong", Vec::new(), |_, _| {});
    let fingerprint = tv_keys.fingerprint();
    let (show, shown) = channel::<String>();
    let tv = thread::spawn(move || {
        for _ in 0..2 {
            let mut tv = Tv::accept(&listener, &config);
            tv.greet(false);
            tv.expect("pair_request");
            tv.send(json!({"type": "pair_nonce", "nonce": wire::to_hex(&NONCE)}));
            let reveal = tv.expect("pair_reveal");
            let pc_nonce = wire::hex32(reveal["nonce"].as_str().unwrap()).unwrap();
            show.send(pairing::code(&fingerprint, &tv.client_fingerprint(), &NONCE, &pc_nonce)).unwrap();
            // Never answers; ends when the PC leaves.
            while tv.read().is_some() {}
        }
    });

    app.controller.pair_start();
    app.step("choose");
    assert!(app.controller.pair_address(&address.to_string()));
    app.step("code");
    let code: u32 = shown.recv_timeout(Duration::from_secs(5)).unwrap().parse().unwrap();
    app.controller.pair_code(&format!("{:06}", (code + 1) % 1_000_000));
    let failed = app.step("failed").pairing.unwrap();
    assert!(failed.error.unwrap().contains("not the code"));
    assert!(app.store.load().unwrap().paired_tv.is_none());

    app.controller.pair_start();
    app.step("choose");
    app.controller.pair_address(&address.to_string());
    app.step("code");
    let code = shown.recv_timeout(Duration::from_secs(5)).unwrap();
    app.controller.pair_code(&code);
    app.step("confirm");
    app.controller.pair_cancel();
    app.until("closed", |v| v.pairing.is_none() && v.connection == "not_paired");
    // The connection to the TV closed, so this ends.
    tv.join().unwrap();
}

#[test]
fn the_command_line_keeps_the_tv_while_it_runs() {
    let mut held = None;
    let app = App::start("cli", Vec::new(), |store, instance| {
        let (_, address) = listen();
        store
            .update(|c| {
                c.paired_tv = Some(PairedTv {
                    tv_id: "tv-1".into(),
                    name: "Test TV".into(),
                    cert_sha256: "0".repeat(64),
                    last_address: address.to_string(),
                })
            })
            .unwrap();
        held = win::single_instance(instance);
    });
    assert!(held.is_some() && !app.instance.is_empty());
    let waiting = app.until("cli running", |v| v.connection == "cli_running");
    assert_eq!(waiting.tv_name, "Test TV");
    assert_eq!(waiting.tv_address, "127.0.0.1");
    // The command line writes the settings file too, so these two switches do nothing (M3-L3).
    app.controller.set_auto_attach(false);
    app.controller.set_start_at_login(true);
    let after = app.controller.view().unwrap();
    assert!(after.auto_attach_new && !after.start_at_login);
    assert!(app.store.load().unwrap().settings.auto_attach_new);
    assert_eq!(win::autostart(&app.autostart), None);
    // Pairing is refused as well.
    app.controller.pair_start();
    assert!(app.controller.view().unwrap().pairing.is_none());
    drop(held);
    app.until("taken over", |v| v.connection != "cli_running");
}

#[test]
fn the_mouse_mode_is_on_until_switched_off_and_is_kept() {
    let app = App::start("mouse", Vec::new(), |_, _| {});
    assert!(app.controller.view().unwrap().mouse_mode);
    app.controller.set_mouse_mode(false);
    app.until("off", |v| !v.mouse_mode);
    assert!(!app.store.load().unwrap().settings.mouse_mode);
}

#[test]
fn start_at_sign_in_uses_the_given_value_only() {
    let app = App::start("login", Vec::new(), |_, _| {});
    app.controller.set_start_at_login(true);
    app.until("on", |v| v.start_at_login);
    assert!(win::autostart(&app.autostart).unwrap().ends_with("--background"));
    app.controller.set_start_at_login(false);
    app.until("off", |v| !v.start_at_login);
    assert_eq!(win::autostart(&app.autostart), None);

    // An entry of the command line shows as such and is replaced by ours.
    win::set_autostart(&app.autostart, Some("\"C:\\x\\wireless.exe\" run --background")).unwrap();
    app.controller.set_auto_attach(false);
    app.until("saved", |v| !v.auto_attach_new);
    app.controller.set_start_at_login(true);
    app.until("ours", |v| v.start_at_login && !v.cli_starts_at_login);
}

/// The sign-in entry after a start, given the stored switch and what the entry held before.
fn login_after_start(name: &str, switch: bool, repair: bool, before: &str) -> String {
    let app = App::start_as(name, Vec::new(), FakeDriver::default(), None, Arc::new(|_: &str| {}), repair, |store, _, value| {
        store.update(|c| c.settings.start_at_login = switch).unwrap();
        win::set_autostart(value, Some(before)).unwrap();
    });
    // Answered only after the start-up work is done.
    let view = app.controller.view().unwrap();
    let entry = win::autostart(&app.autostart).unwrap();
    assert_eq!(view.start_at_login, entry == OURS);
    entry
}

const OLD: &str = "\"C:\\old\\m3\\wireless-app.exe\" --background";

#[test]
fn our_own_old_sign_in_entry_is_repaired() {
    assert_eq!(login_after_start("repair-old", true, true, OLD), OURS);
    assert_eq!(login_after_start("repair-same", true, true, OURS), OURS);
}

#[test]
fn a_sign_in_entry_is_left_alone_with_the_switch_off_or_a_custom_folder() {
    assert_eq!(login_after_start("repair-off", false, true, OLD), OLD);
    assert_eq!(login_after_start("repair-custom", true, false, OLD), OLD);
}

#[test]
fn another_programs_sign_in_entry_is_left_alone() {
    for (number, other) in [
        "\"C:\\x\\other.exe\" --background",
        "\"C:\\x\\wireless.exe\" run --background",
        "\"C:\\old\\wireless-app.exe\"",
        "C:\\old\\wireless-app.exe --background",
    ]
    .into_iter()
    .enumerate()
    {
        assert_eq!(login_after_start(&format!("repair-other-{number}"), true, true, other), other);
    }
}

#[test]
fn arguments_from_the_window_are_checked() {
    let app = App::start("args", Vec::new(), |_, _| {});
    for bad in ["", "1-4;calc", "--stop-all", "1-4 "] {
        assert!(!app.controller.switch(bad, true), "{bad}");
    }
    for bad in ["", "1-4;calc", "--stop-all", "1-4 "] {
        assert!(!app.controller.rename(bad, Some("Pad".into())), "{bad}");
    }
    assert!(!app.controller.rename("1-4", Some("x".repeat(257))));
    assert!(app.controller.rename("1-4", Some("x".repeat(256))));
    assert!(app.controller.rename("1-4", None));
    for bad in ["12345", "1234567", "12345a", "١٢٣٤٥٦"] {
        assert!(!app.controller.pair_code(bad), "{bad}");
    }
    for bad in ["", "tv.local", "http://1.2.3.4", "1.2.3"] {
        assert!(!app.controller.pair_address(bad), "{bad}");
    }
    assert_eq!(names(app.store.dir(), false), ("WireLess-run".into(), "WireLess".into()));
}

/// M3-L1: each connection counts its notices from 1, and the window remembers the last number.
#[test]
fn notice_numbers_keep_rising_across_connections() {
    let tv_keys = Keys::new();
    let (listener, address) = listen();
    let config = server_config(&tv_keys, &tv_keys, &rustls::version::TLS13);
    let paired = PairedTv {
        tv_id: "tv-1".into(),
        name: "Test TV".into(),
        cert_sha256: wire::to_hex(&tv_keys.fingerprint()),
        last_address: address.to_string(),
    };
    // Refuses every switch request.
    thread::spawn(move || {
        for _ in 0..2 {
            let mut tv = Tv::accept(&listener, &config);
            tv.greet(true);
            tv.send(json!({"type": "device_list", "rev": 1, "devices": [device("1-4", "available")]}));
            while let Some(message) = tv.read() {
                if message["type"] == "set_enabled" {
                    tv.send(json!({"type": "error", "re": message["id"], "code": "unknown_device"}));
                }
            }
        }
    });
    let first = paired.clone();
    let app = App::start("notices", Vec::new(), move |store, _| {
        store.update(|c| c.paired_tv = Some(first)).unwrap();
    });
    let fail = |after: u64| {
        app.until("connected", |v| v.connection == "connected" && !v.devices.is_empty());
        assert!(app.controller.switch("1-4", true));
        app.until("a new notice", |v| v.notice.as_ref().is_some_and(|n| n.number > after)).notice.unwrap().number
    };
    let number = fail(0);
    app.controller.unpair();
    app.until("not paired", |v| v.connection == "not_paired");
    app.store.update(|c| c.paired_tv = Some(paired.clone())).unwrap();
    assert!(fail(number) > number);
}

/// M3-L2: a file set aside in an earlier run is not reported for ever.
#[test]
fn only_damage_seen_in_this_run_is_reported() {
    let app = App::start("old-damage", Vec::new(), |store, _| {
        std::fs::create_dir_all(store.dir()).unwrap();
        std::fs::write(store.dir().join("config.damaged-1.json"), "{").unwrap();
    });
    assert_eq!(app.controller.view().unwrap().connection, "not_paired");

    let app = App::start("new-damage", Vec::new(), |store, _| {
        std::fs::create_dir_all(store.dir()).unwrap();
        std::fs::write(store.dir().join("config.json"), "{").unwrap();
    });
    app.until("damaged", |v| v.connection == "settings_damaged");
    app.controller.unpair();
    app.until("not paired", |v| v.connection == "not_paired");
}

#[test]
fn the_driver_card_installs_only_after_the_button() {
    let driver = FakeDriver::default();
    driver.state().broken = Some(DriverError::Missing);
    let answers = Arc::new(Mutex::new(vec![Installed::Done, Installed::Failed, Installed::Refused]));
    let asked = answers.clone();
    let install = Arc::new(move || asked.lock().unwrap().pop().unwrap());
    let log: Log = Arc::new(|line: &str| println!("{line}"));
    let app = App::start_with("driver", Vec::new(), driver, Some(install), log, |_, _| {});
    app.until("missing", |v| v.driver == Some("missing") && v.can_install);
    assert_eq!(answers.lock().unwrap().len(), 3, "nothing runs by itself");
    assert!(!app.controller.restart_wanted());

    // Windows was told no: back to the card, with nothing to report.
    app.controller.install_driver();
    app.until("installing", |v| v.installing);
    let view = app.until("refused", |v| !v.installing);
    assert_eq!((view.driver, view.install_failed), (Some("missing"), None));

    app.controller.install_driver();
    app.until("installing", |v| v.installing);
    let view = app.until("failed", |v| !v.installing);
    assert_eq!(view.install_failed.as_deref(), Some(r"C:\x\driver-setup.log"));

    app.controller.install_driver();
    app.until("restart", |v| !v.installing && v.driver == Some("restart"));
}

#[test]
fn asked_to_quit_it_releases_the_device_first() {
    let tv_keys = Keys::new();
    let (listener, address) = listen();
    let config = server_config(&tv_keys, &tv_keys, &rustls::version::TLS13);
    let paired = PairedTv {
        tv_id: "tv-1".into(),
        name: "Test TV".into(),
        cert_sha256: wire::to_hex(&tv_keys.fingerprint()),
        last_address: address.to_string(),
    };
    thread::spawn(move || {
        let mut tv = Tv::accept(&listener, &config);
        tv.greet(true);
        tv.send(json!({"type": "device_list", "rev": 1, "devices": [device("1-4", "enabled")]}));
        while tv.read().is_some() {}
    });
    let driver = FakeDriver::default();
    let lines = Arc::new(Mutex::new(Vec::<String>::new()));
    let kept = lines.clone();
    let log: Log = Arc::new(move |line: &str| kept.lock().unwrap().push(line.to_string()));
    let app = App::start_with("quit", Vec::new(), driver.clone(), None, log, move |store, _| {
        store.update(|c| c.paired_tv = Some(paired)).unwrap();
    });
    let until = Instant::now() + Duration::from_secs(8);
    while driver.state().ports.is_empty() {
        assert!(Instant::now() < until, "never attached");
        thread::sleep(Duration::from_millis(20));
    }

    let name = format!("WireLess-test-app-quit-{}", std::process::id());
    let listening = win::listen_for_quit(&name).unwrap();
    let controller = app.controller.clone();
    let copy = thread::spawn(move || {
        listening.wait();
        controller.quit(Duration::from_secs(15));
    });
    assert!(win::ask_to_quit(&name, Duration::from_secs(20)));
    let lines = lines.lock().unwrap();
    assert!(driver.state().ports.is_empty());
    assert!(lines.iter().any(|l| l.starts_with("released on exit: ")), "{lines:?}");
    assert_eq!(lines.last().map(String::as_str), Some("stopped"));
    copy.join().unwrap();
}
