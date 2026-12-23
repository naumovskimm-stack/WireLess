//! The whole `run` loop against a fake TV: reconnect, a missed change and detach over TLS.

mod common;

use std::os::windows::fs::OpenOptionsExt;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use common::*;
use serde_json::json;
use wireless_core::config::{PairedTv, Store};
use wireless_core::driver::ReceiveMode;
use wireless_core::session::{self, Options};
use wireless_core::wire;

#[test]
fn run_attaches_detaches_and_reconnects() {
    let dir = std::env::temp_dir().join(format!("wireless-test-run-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let store = Arc::new(Store::new(&dir));
    let tv_keys = Keys::new();
    let (listener, address) = listen();
    let pinned = wire::to_hex(&tv_keys.fingerprint());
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
    let stop = Arc::new(AtomicBool::new(false));
    let client = {
        let (store, driver, stop) = (store.clone(), driver.clone(), stop.clone());
        thread::spawn(move || {
            let options = Options {
                mode: ReceiveMode::Default,
                discover: Box::new(Vec::new),
                report: Box::new(|_| {}),
                commands: std::sync::mpsc::channel().1,
                request_limit: session::REQUEST_LIMIT,
            };
            session::run(store, Box::new(driver), options, stop, Arc::new(|line: &str| println!("{line}")))
        })
    };

    let config = server_config(&tv_keys, &tv_keys, &rustls::version::TLS13);
    let list = |devices| json!({"type": "device_list", "rev": 5, "devices": devices});

    let mut tv = Tv::accept(&listener, &config);
    tv.greet(true);
    tv.send(list(json!([device("1-4", "enabled")])));
    assert_eq!(tv.expect("attach_result")["ok"], true);
    tv.send(json!({"type": "something_new", "id": 3}));
    assert_eq!(tv.expect("error")["code"], "unknown_type");
    // A gap in `rev` makes the PC reconnect. The settings file is held by someone else meanwhile.
    let held = std::fs::OpenOptions::new().read(true).share_mode(0).open(dir.join("config.json")).unwrap();
    tv.send(json!({"type": "device_changed", "rev": 9, "change": "state", "device": device("1-4", "attached")}));
    assert!(tv.read().is_none());
    thread::sleep(Duration::from_millis(300));
    assert!(!client.is_finished(), "a settings file that cannot be read for a moment ends nothing");
    assert_eq!(driver.state().busids(), ["1-4"]);
    drop(held);

    let mut tv = Tv::accept(&listener, &config);
    tv.greet(true);
    tv.send(list(json!([device("1-4", "attached")])));
    assert_eq!(tv.expect("attach_result")["ok"], true);
    assert_eq!(driver.state().count("attach 1-4"), 1, "the live attachment was kept");
    tv.send(json!({"type": "detach_request", "id": 11, "key": "2dc8:310a:-", "busid": "1-4"}));
    let answer = tv.expect("detach_result");
    assert_eq!((answer["re"].as_i64(), answer["ok"].as_bool()), (Some(11), Some(true)));
    assert!(driver.state().ports.is_empty());
    tv.send(json!({"type": "device_changed", "rev": 6, "change": "disabled", "device": device("1-4", "available")}));
    tv.send(json!({"type": "device_changed", "rev": 7, "change": "plugged", "device": device("1-7", "enabled")}));
    assert_eq!(tv.expect("attach_result")["busid"], "1-7");

    // Stopping detaches what was attached.
    stop.store(true, Ordering::SeqCst);
    client.join().unwrap().unwrap();
    assert!(driver.state().ports.is_empty());
    let saved = store.load().unwrap();
    assert_eq!(saved.devices.len(), 1);
    assert_eq!(saved.devices[0].key, "2dc8:310a:-");
    std::fs::remove_dir_all(dir).unwrap();
}
