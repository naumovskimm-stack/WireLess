//! What the window shows. Everything here may be seen by the web side, so it holds no keys,
//! serial numbers, certificates or codes.

use serde::Serialize;

use wireless_core::driver::DriverError;
use wireless_core::state::{Connection, Failure, Snapshot};

#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct View {
    /// `not_paired`, `searching`, `connected`, `offline`, `wrong_tv`, `forgotten`, `version`,
    /// `settings_damaged` or `cli_running`.
    pub connection: &'static str,
    /// `missing`, `version`, `restart` or `error` while the USB driver cannot be used.
    pub driver: Option<&'static str>,
    /// The other version that was found.
    pub driver_found: String,
    /// This copy is installed and ships the driver's installer.
    pub can_install: bool,
    pub installing: bool,
    /// Where the driver installer wrote its log, after it failed.
    pub install_failed: Option<String>,
    pub tv_name: String,
    /// Where the paired TV was last reached, without the port.
    pub tv_address: String,
    pub version: &'static str,
    pub auto_attach_new: bool,
    pub start_at_login: bool,
    pub mouse_mode: bool,
    /// The command-line version still starts at sign-in.
    pub cli_starts_at_login: bool,
    pub devices: Vec<DeviceRow>,
    pub notice: Option<Notice>,
    pub pairing: Option<Pairing>,
}

#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct DeviceRow {
    pub busid: String,
    pub name: String,
    /// The maker's name, only while the device can be renamed.
    pub original_name: Option<String>,
    /// Set while vibration can be switched: whether it is on.
    pub rumble: Option<bool>,
    pub vid: String,
    pub pid: String,
    pub state: String,
    pub reason: Option<String>,
    pub wanted: bool,
    pub busy: bool,
    /// Only picks the icon.
    pub kind: String,
}

#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Notice {
    pub number: u64,
    pub name: String,
    /// `no_answer`, `unknown_device`, `connection_lost`, `cannot_rename`, `cannot_rumble` or `save_failed`.
    pub failure: &'static str,
}

#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct FoundTv {
    pub name: String,
    pub address: String,
}

#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Pairing {
    /// `searching`, `choose`, `connecting`, `code`, `confirm`, `done` or `failed`.
    pub step: &'static str,
    pub tvs: Vec<FoundTv>,
    pub tv_name: String,
    pub error: Option<String>,
}

impl Pairing {
    pub(crate) fn step(step: &'static str) -> Pairing {
        Pairing { step, tvs: Vec::new(), tv_name: String::new(), error: None }
    }
}

pub(crate) fn driver_code(problem: &DriverError) -> &'static str {
    match problem {
        DriverError::Missing => "missing",
        DriverError::Version(_) => "version",
        DriverError::RestartNeeded => "restart",
        _ => "error",
    }
}

impl View {
    pub(crate) fn set_driver(&mut self, problem: Option<&DriverError>) {
        self.driver = problem.map(driver_code);
        self.driver_found = match problem {
            Some(DriverError::Version(found)) => found.clone(),
            _ => String::new(),
        };
    }

    /// Takes over what the connection to the TV reports, except the notice, which the
    /// controller numbers itself.
    pub(crate) fn take(&mut self, snapshot: &Snapshot) {
        self.connection = match snapshot.connection {
            Connection::Searching => "searching",
            Connection::Connected => "connected",
            Connection::Offline => "offline",
            Connection::WrongTv => "wrong_tv",
            Connection::Forgotten => "forgotten",
            Connection::Version => "version",
        };
        self.set_driver(snapshot.driver.as_ref());
        self.tv_name = snapshot.tv_name.clone();
        self.auto_attach_new = snapshot.auto_attach_new;
        self.devices = snapshot
            .devices
            .iter()
            .map(|d| DeviceRow {
                busid: d.busid.to_string(),
                name: d.name.clone(),
                original_name: d.original_name.clone(),
                rumble: d.rumble,
                vid: d.vid.clone(),
                pid: d.pid.clone(),
                state: d.state.clone(),
                reason: d.reason.clone(),
                wanted: d.wanted,
                busy: d.busy,
                kind: d.kind.clone(),
            })
            .collect();
    }
}

pub(crate) fn failure_code(failure: Failure) -> &'static str {
    match failure {
        Failure::NoAnswer => "no_answer",
        Failure::UnknownDevice => "unknown_device",
        Failure::ConnectionLost => "connection_lost",
        Failure::CannotRename => "cannot_rename",
        Failure::CannotRumble => "cannot_rumble",
    }
}
