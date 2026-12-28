//! Protocol section 5 with a fake driver and time passed in.

mod common;

use std::net::Ipv4Addr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use common::*;
use serde_json::{json, Value};
use wireless_core::attach::Attacher;
use wireless_core::driver::{DriverError, ReceiveMode};
use wireless_core::wire::{BusId, Device};

const TV: Ipv4Addr = Ipv4Addr::new(192, 0, 2, 10);
const OTHER: Ipv4Addr = Ipv4Addr::new(192, 0, 2, 99);

fn parsed(busid: &str, state: &str) -> Device {
    Device::parse(&device(busid, state)).unwrap()
}

fn setup() -> (Attacher, FakeDriver, Arc<Mutex<Vec<String>>>) {
    let driver = FakeDriver::default();
    let lines = Arc::new(Mutex::new(Vec::new()));
    let log = lines.clone();
    let attacher = Attacher::new(
        Box::new(driver.clone()),
        ReceiveMode::Default,
        Box::new(|_| true),
        Arc::new(move |line: &str| log.lock().unwrap().push(line.to_string())),
    );
    (attacher, driver, lines)
}

fn result(busid: &str, ok: bool) -> Value {
    json!({"type": "attach_result", "key": "2dc8:310a:-", "busid": busid, "ok": ok})
}

fn after(now: Instant, seconds: u64) -> Instant {
    now + Duration::from_secs(seconds)
}

#[test]
fn an_enabled_device_is_attached_and_reported() {
    let (mut attacher, driver, _) = setup();
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled"), parsed("1-5", "available")], now);
    assert_eq!(driver.state().busids(), ["1-4"]);
    assert_eq!(attacher.take(), [result("1-4", true)]);
    attacher.tick(after(now, 5));
    assert_eq!(driver.state().count("attach 1-4"), 1);
}

#[test]
fn replug_with_a_new_bus_id_stops_the_old_one_first() {
    let (mut attacher, driver, _) = setup();
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    driver.state().calls.clear();
    attacher.changed("unplugged", parsed("1-4", "enabled"), now);
    assert!(driver.state().ports.is_empty());
    attacher.changed("plugged", parsed("1-5", "needs_permission"), now);
    attacher.changed("state", parsed("1-5", "enabled"), now);
    let state = driver.state();
    assert_eq!(state.busids(), ["1-5"]);
    let stopped = state.calls.iter().position(|c| c == "stop 1-4").unwrap();
    let attached = state.calls.iter().position(|c| c == "attach 1-5").unwrap();
    assert!(stopped < attached, "{:?}", state.calls);
}

#[test]
fn a_refused_import_is_reported_and_retried_with_backoff() {
    let (mut attacher, driver, _) = setup();
    driver.state().failures = vec![DriverError::Refused; 6];
    let start = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], start);
    let mut failed = result("1-4", false);
    failed["reason"] = json!("refused");
    assert_eq!(attacher.take(), [failed]);
    // The TV then shows the device in error, still importable.
    let mut error = device("1-4", "error");
    error["reason"] = json!("refused");
    attacher.changed("state", Device::parse(&error).unwrap(), start);
    // Delays of 1, 2, 5, 10, then 30 seconds.
    let mut time = start;
    for (number, delay) in [1, 2, 5, 10, 30, 30].into_iter().enumerate() {
        attacher.tick(after(time, delay) - Duration::from_millis(1));
        assert_eq!(driver.state().count("attach 1-4"), number + 1, "too early at step {number}");
        time = after(time, delay);
        attacher.tick(time);
        assert_eq!(driver.state().count("attach 1-4"), number + 2, "late at step {number}");
    }
    assert_eq!(attacher.take().last(), Some(&result("1-4", true)));
}

#[test]
fn an_error_the_pc_cannot_fix_is_not_tried() {
    let (mut attacher, driver, _) = setup();
    let mut mounted = device("1-4", "error");
    mounted["reason"] = json!("storage_mounted");
    attacher.connected(TV, vec![Device::parse(&mounted).unwrap(), parsed("1-6", "unsupported")], Instant::now());
    assert!(!driver.state().calls.iter().any(|c| c.starts_with("attach")));
}

#[test]
fn a_dropped_device_is_stopped_at_once_and_attached_again() {
    let (mut attacher, driver, _) = setup();
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    attacher.changed("state", parsed("1-4", "attached"), now);
    driver.state().ports.clear();
    driver.state().calls.clear();
    attacher.changed("state", parsed("1-4", "enabled"), now);
    assert_eq!(driver.state().calls, ["stop 1-4"]);
    attacher.tick(after(now, 1));
    assert_eq!(driver.state().busids(), ["1-4"]);
}

#[test]
fn a_new_name_alone_changes_nothing_for_the_driver() {
    let (mut attacher, driver, _) = setup();
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    attacher.changed("state", parsed("1-4", "attached"), now);
    attacher.take();
    let calls = driver.state().calls.len();
    let mut renamed = parsed("1-4", "attached");
    renamed.name = "Blue".into();
    attacher.changed("state", renamed, after(now, 61));
    attacher.tick(after(now, 120));
    assert!(attacher.take().is_empty(), "no attach_result");
    assert_eq!(driver.state().calls.len(), calls);
}

#[test]
fn control_loss_keeps_sessions_and_stops_the_drivers_retries() {
    let (mut attacher, driver, _) = setup();
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    attacher.take();
    driver.state().calls.clear();
    attacher.disconnected(now);
    assert_eq!(driver.state().calls, ["stop 1-4"]);
    assert_eq!(driver.state().busids(), ["1-4"]);
    // Back within the TV's 15 s: nothing is attached again, the result is sent again.
    attacher.connected(TV, vec![parsed("1-4", "attached")], after(now, 3));
    assert_eq!(attacher.take(), [result("1-4", true)]);
    assert_eq!(driver.state().count("attach 1-4"), 0);

    // Lost for longer: the TV closes the session; no attach while disconnected.
    attacher.disconnected(after(now, 3));
    driver.state().ports.clear();
    driver.state().calls.clear();
    attacher.tick(after(now, 30));
    attacher.tick(after(now, 60));
    assert_eq!(driver.state().calls, ["stop 1-4"]);
    // The TV restarted: the bus ID changed.
    attacher.connected(TV, vec![parsed("2-2", "enabled")], after(now, 90));
    assert_eq!(driver.state().busids(), ["2-2"]);
}

#[test]
fn leftovers_at_start_are_detached_and_other_links_left_alone() {
    let (mut attacher, driver, _) = setup();
    {
        let mut state = driver.state();
        state.add(OTHER, "1-4"); // port 1, someone else's
        state.add(TV, "1-9"); // port 2, a leftover
        state.add(TV, "1-4"); // port 3, still wanted
        state.ports.push(wireless_core::driver::Port {
            port: 4,
            host: TV.to_string(),
            service: "5000".into(), // another server on the same address
            busid: BusId::parse("1-9").unwrap(),
            vid_pid: None,
        });
    }
    attacher.connected(TV, vec![parsed("1-4", "attached")], Instant::now());
    let state = driver.state();
    assert_eq!(state.ports.iter().map(|p| p.port).collect::<Vec<_>>(), [1, 3, 4]);
    assert_eq!(state.count("attach 1-4"), 0);
    assert_eq!(attacher.take(), [result("1-4", true)]);
}

#[test]
fn a_port_is_kept_only_when_the_tv_says_attached() {
    let now = Instant::now();
    let changes = |driver: &FakeDriver| -> Vec<String> {
        let calls = driver.state().calls.clone();
        calls.into_iter().filter(|c| !c.starts_with("stop")).collect()
    };

    // The TV closed the session, but the close never reached the PC.
    let (mut attacher, driver, _) = setup();
    driver.state().add(TV, "1-4");
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    attacher.tick(after(now, 1));
    assert_eq!(changes(&driver), ["detach port 1", "attach 1-4"]);
    assert_eq!(driver.state().calls[..2], ["detach port 1", "stop 1-4"]);
    assert_eq!(attacher.take(), [result("1-4", true)]);

    let (mut attacher, driver, _) = setup();
    driver.state().add(TV, "1-4");
    attacher.connected(TV, vec![parsed("1-4", "attached")], now);
    attacher.tick(after(now, 1));
    assert!(changes(&driver).is_empty(), "{:?}", driver.state().calls);
    assert_eq!(attacher.take(), [result("1-4", true)]);
}

#[test]
fn a_device_with_auto_attach_off_is_not_asked_about_on_every_tick() {
    let driver = FakeDriver::default();
    let asked = Arc::new(Mutex::new(0));
    let count = asked.clone();
    let mut attacher = Attacher::new(
        Box::new(driver.clone()),
        ReceiveMode::Default,
        Box::new(move |_| {
            *count.lock().unwrap() += 1;
            false
        }),
        Arc::new(|_: &str| {}),
    );
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    // Ten seconds less one tick, at the session's 200 ms.
    for tick in 1..50 {
        attacher.tick(now + Duration::from_millis(200 * tick));
    }
    assert_eq!(*asked.lock().unwrap(), 1);
    attacher.tick(after(now, 10));
    assert_eq!(*asked.lock().unwrap(), 2);
    assert!(driver.state().calls.is_empty());
}

#[test]
fn switching_off_detaches_first_and_does_not_reattach() {
    let (mut attacher, driver, _) = setup();
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    attacher.take();
    attacher.detach_requested(7, BusId::parse("1-4"));
    assert!(driver.state().ports.is_empty());
    assert_eq!(attacher.take(), [json!({"type": "detach_result", "re": 7, "ok": true})]);
    // The TV still says enabled for a moment.
    attacher.tick(after(now, 60));
    assert_eq!(driver.state().count("attach 1-4"), 1);
    attacher.changed("disabled", parsed("1-4", "available"), after(now, 60));
    attacher.changed("enabled", parsed("1-4", "enabled"), after(now, 61));
    assert_eq!(driver.state().count("attach 1-4"), 2);
}

#[test]
fn switching_off_is_logged_without_saying_who_did_it() {
    let (mut attacher, _, lines) = setup();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], Instant::now());
    attacher.detach_requested(7, BusId::parse("1-4"));
    let lines = lines.lock().unwrap();
    let line = lines.iter().find(|l| l.starts_with("switched off: ")).expect("a line for the switch");
    assert!(!line.contains("on the TV"));
}

#[test]
fn two_devices_are_handled_separately() {
    let (mut attacher, driver, _) = setup();
    driver.state().failures = vec![DriverError::Failed];
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled"), parsed("1-5", "enabled")], now);
    assert_eq!(driver.state().busids(), ["1-5"]);
    attacher.tick(after(now, 1));
    assert_eq!(driver.state().busids(), ["1-4", "1-5"]);
    attacher.changed("disabled", parsed("1-4", "available"), after(now, 2));
    assert_eq!(driver.state().busids(), ["1-5"]);
    attacher.shutdown();
    assert!(driver.state().ports.is_empty());
}

#[test]
fn a_missing_driver_is_reported_with_the_setup_step() {
    let (mut attacher, driver, lines) = setup();
    driver.state().broken = Some(DriverError::Version("0.1".into()));
    attacher.connected(TV, vec![parsed("1-4", "enabled")], Instant::now());
    let mut failed = result("1-4", false);
    failed["reason"] = json!("driver_missing");
    assert_eq!(attacher.take(), [failed]);
    assert!(lines.lock().unwrap().iter().any(|l| l.contains("Setup step")));
}

#[test]
fn a_bad_bus_id_never_reaches_the_driver() {
    let mut bad = device("1-4", "enabled");
    for busid in ["1-4 --stop-all", "-X", "1-4\n", ""] {
        bad["busid"] = json!(busid);
        assert!(Device::parse(&bad).is_none(), "{busid:?}");
    }
}

#[test]
fn a_dead_port_that_could_not_be_detached_is_never_reported_as_attached() {
    let (mut attacher, driver, _) = setup();
    let now = Instant::now();
    driver.state().add(TV, "1-4");
    driver.state().detach_fails = true;
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    let mut failed = result("1-4", false);
    failed["reason"] = json!("driver_error");
    assert_eq!(attacher.take(), [failed]);
    assert_eq!(driver.state().count("attach 1-4"), 0);
    // Once the driver can detach again, the next retry replaces the port.
    driver.state().detach_fails = false;
    attacher.tick(after(now, 1));
    assert_eq!(driver.state().count("attach 1-4"), 1);
    assert_eq!(driver.state().busids(), ["1-4"]);
    assert_eq!(attacher.take(), [result("1-4", true)]);
}

#[test]
fn a_port_left_behind_by_a_failed_detach_is_replaced_when_switched_on_again() {
    let (mut attacher, driver, _) = setup();
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    driver.state().detach_fails = true;
    attacher.changed("disabled", parsed("1-4", "available"), now);
    driver.state().detach_fails = false;
    attacher.changed("enabled", parsed("1-4", "enabled"), after(now, 1));
    assert_eq!(driver.state().count("attach 1-4"), 2);
    assert_eq!(driver.state().busids(), ["1-4"]);
}

/// M2-L8: at Windows shutdown the driver can report a failure for a port that is already gone.
#[test]
fn a_port_that_is_gone_after_a_failed_detach_counts_as_detached() {
    let (mut attacher, driver, lines) = setup();
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    attacher.take();
    driver.state().detach_closes_anyway = true;
    attacher.detach_requested(7, BusId::parse("1-4"));
    assert_eq!(attacher.take(), [json!({"type": "detach_result", "re": 7, "ok": true})]);
    assert!(!lines.lock().unwrap().iter().any(|l| l.starts_with("detach failed")));
}

/// Ticks every 200 ms like the program does, and returns how often the port list was read.
fn reads(attacher: &mut Attacher, driver: &FakeDriver, now: Instant, from: u64, to: u64) -> usize {
    let before = driver.state().port_reads;
    for step in from * 5..to * 5 {
        attacher.tick(now + Duration::from_millis(step * 200));
    }
    driver.state().port_reads - before
}

#[test]
fn the_port_list_is_read_often_after_a_change_and_seldom_when_stable() {
    let (mut attacher, driver, _) = setup();
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    attacher.changed("state", parsed("1-4", "attached"), now);
    assert!(reads(&mut attacher, &driver, now, 0, 10) >= 4, "often just after attaching");
    let stable = reads(&mut attacher, &driver, now, 20, 80);
    assert!((5..=7).contains(&stable), "every 10 s, not {stable} times in a minute");

    // A lost control connection: often again for a while.
    attacher.disconnected(after(now, 100));
    let lost = reads(&mut attacher, &driver, now, 100, 110);
    assert!((5..=6).contains(&lost), "{lost}");
}

#[test]
fn a_port_lost_while_stable_is_noticed_well_before_the_drivers_retry() {
    let (mut attacher, driver, _) = setup();
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    attacher.changed("state", parsed("1-4", "attached"), now);
    reads(&mut attacher, &driver, now, 0, 40);
    driver.state().ports.clear();
    reads(&mut attacher, &driver, now, 40, 52);
    assert_eq!(driver.state().count("attach 1-4"), 2);
}

#[test]
fn a_session_that_ended_is_attached_again_as_fast_as_before() {
    let (mut attacher, driver, _) = setup();
    let now = Instant::now();
    attacher.connected(TV, vec![parsed("1-4", "enabled")], now);
    attacher.changed("state", parsed("1-4", "attached"), now);
    reads(&mut attacher, &driver, now, 0, 40);
    // The TV reports the end before the driver has dropped its port.
    attacher.changed("state", parsed("1-4", "enabled"), after(now, 40));
    driver.state().ports.clear();
    reads(&mut attacher, &driver, now, 40, 44);
    assert_eq!(driver.state().count("attach 1-4"), 2);
}

