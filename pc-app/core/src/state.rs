//! What `session::run` tells a user interface, and what the interface can ask for.

use std::sync::Mutex;

use crate::driver::DriverError;
use crate::wire::BusId;

/// Where the connection to the paired TV stands.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Connection {
    /// First attempt, nothing is known yet.
    Searching,
    Connected,
    /// Devices stay listed as they were last seen.
    Offline,
    /// Something else answers at the TV's address, or the TV app was reinstalled.
    WrongTv,
    /// The TV no longer knows this PC.
    Forgotten,
    /// The TV app and this program speak different protocol versions.
    Version,
}

#[derive(Clone, Debug, PartialEq)]
pub struct DeviceView {
    /// See [`crate::wire::Device`].
    pub kind: String,
    pub busid: BusId,
    /// Holds the serial number. It must not leave the program.
    pub key: String,
    pub name: String,
    /// Set while the device can be renamed.
    pub original_name: Option<String>,
    /// Set while vibration can be switched: whether it is on.
    pub rumble: Option<bool>,
    pub vid: String,
    pub pid: String,
    /// The TV's state and reason, as in the protocol.
    pub state: String,
    pub reason: Option<String>,
    /// Whether this PC attaches the device.
    pub wanted: bool,
    /// A switch request is waiting for the TV.
    pub busy: bool,
}

/// Why the last switch request did not work.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Failure {
    NoAnswer,
    UnknownDevice,
    ConnectionLost,
    /// The TV refused a new name.
    CannotRename,
    /// The TV could not switch vibration.
    CannotRumble,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Notice {
    /// Counts up, so that the same failure twice is noticed twice.
    pub number: u64,
    pub name: String,
    pub failure: Failure,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Snapshot {
    pub connection: Connection,
    pub tv_name: String,
    /// Set while the PC's USB driver cannot be used.
    pub driver: Option<DriverError>,
    pub auto_attach_new: bool,
    /// Ordered by bus ID.
    pub devices: Vec<DeviceView>,
    pub notice: Option<Notice>,
}

impl Snapshot {
    pub fn new(tv_name: String, auto_attach_new: bool) -> Snapshot {
        Snapshot {
            connection: Connection::Searching,
            tv_name,
            driver: None,
            auto_attach_new,
            devices: Vec::new(),
            notice: None,
        }
    }
}

#[derive(Clone, Debug)]
pub enum Command {
    /// The switch of one device.
    Switch { busid: BusId, on: bool },
    /// A new name for one device; None goes back to the maker's.
    Rename { busid: BusId, name: Option<String> },
    /// Vibration of one controller on or off.
    Rumble { busid: BusId, on: bool },
    /// Whether devices not seen before are attached by themselves.
    AutoAttachNew(bool),
}

pub type Report = Box<dyn Fn(&Snapshot) + Send + Sync>;

/// The current snapshot, shared by the connection's thread and the driver's.
pub(crate) struct Board {
    snapshot: Mutex<Snapshot>,
    report: Report,
}

impl Board {
    pub(crate) fn new(snapshot: Snapshot, report: Report) -> Board {
        report(&snapshot);
        Board { snapshot: Mutex::new(snapshot), report }
    }

    pub(crate) fn read<R>(&self, read: impl FnOnce(&Snapshot) -> R) -> R {
        read(&self.snapshot.lock().unwrap_or_else(|e| e.into_inner()))
    }

    /// Reports only real changes, in order.
    pub(crate) fn change(&self, change: impl FnOnce(&mut Snapshot)) {
        let mut snapshot = self.snapshot.lock().unwrap_or_else(|e| e.into_inner());
        let before = snapshot.clone();
        change(&mut snapshot);
        if *snapshot != before {
            (self.report)(&snapshot);
        }
    }
}
