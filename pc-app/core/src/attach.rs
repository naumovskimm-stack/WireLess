//! What should be attached, and keeping it so (protocol.md section 5). WireLess owns the
//! retries; the driver's own are stopped. Only the paired TV's connections are touched.

use std::collections::{BTreeMap, BTreeSet};
use std::net::Ipv4Addr;
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use crate::driver::{is_ours, Driver, DriverError, Port, ReceiveMode};
use crate::wire::{BusId, Device};
use crate::Log;

/// How often the driver's port list is compared while something is attached: often for a while
/// after a change, seldom when all is quiet. Both well under the driver's own retry after 30 s.
const POLL_FAST: Duration = Duration::from_secs(2);
const POLL_STABLE: Duration = Duration::from_secs(10);
const FAST_FOR: Duration = Duration::from_secs(10);
/// How often a device with auto-attach off is asked about again.
const RECHECK: Duration = Duration::from_secs(10);

fn backoff(failures: u32) -> Duration {
    Duration::from_secs(match failures {
        0 => 1,
        1 => 2,
        2 => 5,
        3 => 10,
        _ => 30,
    })
}

struct Entry {
    device: Device,
    attached: bool,
    /// The TV asked for a detach; wait for the device to stop being importable.
    held: bool,
    failures: u32,
    next: Instant,
}

impl Entry {
    fn new(device: Device, now: Instant) -> Entry {
        Entry { device, attached: false, held: false, failures: 0, next: now }
    }
}

pub struct Attacher {
    driver: Box<dyn Driver>,
    mode: ReceiveMode,
    /// Whether a device with this key is attached without being asked.
    wanted: Box<dyn FnMut(&str) -> bool + Send>,
    log: Log,
    tv: Option<Ipv4Addr>,
    connected: bool,
    devices: BTreeMap<BusId, Entry>,
    /// Ports that could not be detached. They are dead, not attached.
    dead: BTreeSet<(Ipv4Addr, BusId)>,
    next_poll: Instant,
    fast_until: Instant,
    out: Vec<Value>,
    last_problem: String,
}

impl Attacher {
    pub fn new(
        driver: Box<dyn Driver>,
        mode: ReceiveMode,
        wanted: Box<dyn FnMut(&str) -> bool + Send>,
        log: Log,
    ) -> Attacher {
        Attacher {
            driver,
            mode,
            wanted,
            log,
            tv: None,
            connected: false,
            devices: BTreeMap::new(),
            dead: BTreeSet::new(),
            next_poll: Instant::now(),
            fast_until: Instant::now(),
            out: Vec::new(),
            last_problem: String::new(),
        }
    }

    /// Messages for the TV produced since the last call.
    pub fn take(&mut self) -> Vec<Value> {
        std::mem::take(&mut self.out)
    }

    /// A new control connection with its `device_list`.
    pub fn connected(&mut self, tv: Ipv4Addr, list: Vec<Device>, now: Instant) {
        let old = std::mem::take(&mut self.devices);
        let old_tv = self.tv.replace(tv);
        self.connected = true;
        for device in list {
            self.devices.insert(device.busid.clone(), Entry::new(device, now));
        }
        if let Some(old_tv) = old_tv {
            for (busid, entry) in &old {
                let same = old_tv == tv
                    && self.devices.get(busid).is_some_and(|d| d.device.vid == entry.device.vid && d.device.pid == entry.device.pid);
                if !same {
                    // Also for an old address of this TV: only what we attached there ourselves.
                    if entry.attached {
                        self.detach_port(old_tv, busid);
                    }
                    self.stop(old_tv, busid);
                }
            }
        }
        // Compare with the driver: keep what belongs, detach leftovers.
        let mut taken = BTreeSet::new();
        for port in self.ports() {
            if !is_ours(&port, tv) {
                continue;
            }
            let keep = match self.devices.get(&port.busid) {
                Some(entry) => {
                    let id = format!("{}:{}", entry.device.vid, entry.device.pid);
                    // Merely importable means the TV has no session: the port is dead.
                    entry.device.state == "attached"
                        && port.vid_pid.as_ref().is_none_or(|p| *p == id)
                        && (self.wanted)(&entry.device.key)
                }
                None => false,
            };
            if keep && taken.insert(port.busid.clone()) {
                self.mark_attached(&port.busid, now);
            } else {
                (self.log)(&format!("detaching a leftover on bus {}", port.busid));
                if !self.close_port(port.port) {
                    self.dead.insert((tv, port.busid.clone()));
                }
                self.stop(tv, &port.busid);
            }
        }
        self.tick(now);
    }

    pub fn changed(&mut self, change: &str, device: Device, now: Instant) {
        let busid = device.busid.clone();
        let replaced = self
            .devices
            .get(&busid)
            .is_some_and(|e| e.device.vid != device.vid || e.device.pid != device.pid);
        if change == "unplugged" || replaced {
            if let Some(entry) = self.devices.remove(&busid) {
                (self.log)(&format!("unplugged: {}", entry.device.label()));
                self.release(&busid, entry.attached);
            }
            if change == "unplugged" {
                return;
            }
        }
        match self.devices.get_mut(&busid) {
            None => {
                self.devices.insert(busid, Entry::new(device, now));
            }
            Some(entry) => {
                let was = entry.device.importable();
                if entry.device.state == "attached" && device.state == "enabled" {
                    // The data session ended.
                    self.fast_until = now + FAST_FOR;
                    self.next_poll = now;
                }
                let is = device.importable();
                entry.device = device;
                if !is {
                    entry.held = false;
                    let attached = std::mem::take(&mut entry.attached);
                    if was || attached {
                        self.release(&busid, attached);
                    }
                } else if !was {
                    entry.failures = 0;
                    entry.next = now;
                }
            }
        }
        self.tick(now);
    }

    /// `detach_request`: detach, then say so.
    pub fn detach_requested(&mut self, id: i64, busid: Option<BusId>) {
        let mut ok = false;
        if let Some(busid) = busid {
            ok = match self.tv {
                Some(tv) => {
                    let detached = self.detach_port(tv, &busid);
                    self.stop(tv, &busid);
                    detached
                }
                None => true,
            };
            if let Some(entry) = self.devices.get_mut(&busid) {
                entry.held = true;
                entry.attached = !ok && entry.attached;
                (self.log)(&format!("switched off: {}", entry.device.label()));
            }
        }
        let mut answer = json!({"type": "detach_result", "re": id, "ok": ok});
        if !ok {
            answer["reason"] = json!("driver_error");
        }
        self.out.push(answer);
    }

    /// The control connection is gone. Live sessions stay; the driver must not retry on its own.
    pub fn disconnected(&mut self, now: Instant) {
        self.connected = false;
        self.fast_until = now + FAST_FOR;
        self.next_poll = now;
        let Some(tv) = self.tv else { return };
        let attached: Vec<BusId> = self.devices.iter().filter(|(_, e)| e.attached).map(|(b, _)| b.clone()).collect();
        for busid in attached {
            self.stop(tv, &busid);
        }
    }

    /// Detaches everything of ours; used when the program ends.
    pub fn shutdown(&mut self) {
        let Some(tv) = self.tv else { return };
        for (busid, entry) in std::mem::take(&mut self.devices) {
            if entry.attached && self.detach_port(tv, &busid) {
                (self.log)(&format!("released on exit: {}", entry.device.label()));
            }
            self.stop(tv, &busid);
        }
        self.connected = false;
    }

    /// Notices lost devices and attaches what is due.
    pub fn tick(&mut self, now: Instant) {
        let Some(tv) = self.tv else { return };
        if now >= self.next_poll && self.devices.values().any(|e| e.attached) {
            self.next_poll = now + if now < self.fast_until { POLL_FAST } else { POLL_STABLE };
            if let Ok(ports) = self.driver.ports() {
                let lost: Vec<BusId> = self
                    .devices
                    .iter()
                    .filter(|(b, e)| e.attached && !ports.iter().any(|p| is_ours(p, tv) && p.busid == **b))
                    .map(|(b, _)| b.clone())
                    .collect();
                for busid in lost {
                    // Before the driver's own retry with the old bus ID, 30 s from now.
                    self.stop(tv, &busid);
                    if let Some(entry) = self.devices.get_mut(&busid) {
                        entry.attached = false;
                        entry.next = now + backoff(0);
                        (self.log)(&format!("connection lost: {}", entry.device.label()));
                    }
                }
            }
        }
        if !self.connected {
            return;
        }
        let due: Vec<BusId> = self
            .devices
            .iter()
            .filter(|(_, e)| !e.attached && !e.held && e.next <= now && e.device.importable())
            .map(|(b, _)| b.clone())
            .collect();
        for busid in due {
            self.attach(tv, &busid, now);
        }
    }

    /// This PC now wants the device: try at once instead of at the next recheck.
    pub fn wanted_now(&mut self, busid: &BusId, now: Instant) {
        if let Some(entry) = self.devices.get_mut(busid) {
            entry.failures = 0;
            entry.next = now;
        }
        self.tick(now);
    }

    /// Whether the driver can be used at all.
    pub fn check_driver(&mut self) -> Option<DriverError> {
        self.driver.check().err()
    }

    fn attach(&mut self, tv: Ipv4Addr, busid: &BusId, now: Instant) {
        let Some(entry) = self.devices.get(busid) else { return };
        let (key, label) = (entry.device.key.clone(), entry.device.label());
        if !(self.wanted)(&key) {
            if let Some(entry) = self.devices.get_mut(busid) {
                entry.next = now + RECHECK;
            }
            return;
        }
        let result = self.driver.check().and_then(|()| {
            // A dead port must be gone first, or it would pass for an attached one below.
            if self.dead.contains(&(tv, busid.clone())) && !self.detach_port(tv, busid) {
                return Err(DriverError::Failed);
            }
            // A retry the driver still has for this address would race with ours.
            let _ = self.driver.stop(tv, busid);
            if self.driver.ports()?.iter().any(|p| is_ours(p, tv) && p.busid == *busid) {
                return Ok(());
            }
            self.driver.attach(tv, busid, self.mode)
        });
        match result {
            Ok(()) => {
                (self.log)(&format!("attached: {label}"));
                self.last_problem.clear();
                self.mark_attached(busid, now);
            }
            Err(error) => {
                let problem = format!("could not attach {label}: {error}");
                // Retries go on; the same line is not logged every time.
                if problem != self.last_problem {
                    (self.log)(&problem);
                    self.last_problem = problem;
                }
                self.stop(tv, busid);
                if let Some(entry) = self.devices.get_mut(busid) {
                    entry.next = now + backoff(entry.failures);
                    entry.failures = entry.failures.saturating_add(1);
                    self.out.push(json!({
                        "type": "attach_result", "key": entry.device.key, "busid": busid.as_str(),
                        "ok": false, "reason": error.reason(),
                    }));
                }
            }
        }
    }

    fn mark_attached(&mut self, busid: &BusId, now: Instant) {
        if let Some(entry) = self.devices.get_mut(busid) {
            entry.attached = true;
            entry.failures = 0;
            self.fast_until = now + FAST_FOR;
            self.next_poll = now + POLL_FAST;
            self.out.push(json!({"type": "attach_result", "key": entry.device.key, "busid": busid.as_str(), "ok": true}));
        }
    }

    fn release(&mut self, busid: &BusId, attached: bool) {
        let Some(tv) = self.tv else { return };
        if attached {
            self.detach_port(tv, busid);
        }
        self.stop(tv, busid);
    }

    fn ports(&mut self) -> Vec<Port> {
        match self.driver.ports() {
            Ok(ports) => ports,
            Err(e) => {
                (self.log)(&e.to_string());
                Vec::new()
            }
        }
    }

    /// True when nothing of this remote device is attached afterwards.
    fn detach_port(&mut self, tv: Ipv4Addr, busid: &BusId) -> bool {
        let ports = match self.driver.ports() {
            Ok(ports) => ports,
            Err(e) => {
                (self.log)(&format!("detach failed: {e}"));
                return false;
            }
        };
        let mut ok = true;
        for port in ports.iter().filter(|p| is_ours(p, tv) && p.busid == *busid) {
            ok &= self.close_port(port.port);
        }
        if ok {
            self.dead.remove(&(tv, busid.clone()));
        } else {
            self.dead.insert((tv, busid.clone()));
        }
        ok
    }

    /// True when the port is closed afterwards, also if it closed by itself meanwhile.
    fn close_port(&mut self, port: u8) -> bool {
        let Err(e) = self.driver.detach(port) else { return true };
        if self.driver.ports().is_ok_and(|ports| ports.iter().all(|p| p.port != port)) {
            return true;
        }
        (self.log)(&format!("detach failed: {e}"));
        false
    }

    fn stop(&mut self, tv: Ipv4Addr, busid: &BusId) {
        // Nothing to stop is not a problem worth reporting.
        let _ = self.driver.stop(tv, busid);
    }
}
