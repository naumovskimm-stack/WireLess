//! The usbip-win2 driver, reached only through `usbip.exe` with an argument list.

use std::io::Read;
use std::net::Ipv4Addr;
use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

use crate::win;
use crate::wire::{BusId, DATA_PORT};

/// The only driver version WireLess is tested with.
pub const REQUIRED_VERSION: &str = "0.9.8.1";

/// The driver's official installer, shipped in the `driver` folder next to our program.
pub const INSTALLER: &str = "USBip-0.9.8.1-x64.exe";
/// Mark under `Software` for "installed, not yet restarted"; our installer sets it too.
pub const RESTART_MARK: &str = "WireLess-RestartNeeded";

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Installed {
    Done,
    /// The user said no to the Windows question.
    Refused,
    Failed,
}

/// The driver installer's arguments. Compact leaves out its own window program and developer
/// files; `vcredist` is the Microsoft runtime that `usbip.exe` needs.
pub fn installer_arguments(setup_log: &Path) -> String {
    format!(
        "/SILENT /SUPPRESSMSGBOXES /NORESTART /TYPE=compact /TASKS=vcredist /LOG=\"{}\"",
        setup_log.display()
    )
}

/// Runs the installer as administrator. Done means exit code 0 and the right version after it.
pub fn install(installer: &Path, setup_log: &Path) -> Installed {
    if !installer.is_absolute() || !installer.is_file() {
        return Installed::Failed;
    }
    let outcome = match win::run_elevated(installer, &installer_arguments(setup_log)) {
        Ok(None) => Installed::Refused,
        Ok(Some(0)) if UsbipExe::installed().version().as_deref() == Ok(REQUIRED_VERSION) => Installed::Done,
        _ => Installed::Failed,
    };
    if outcome == Installed::Done {
        let _ = win::mark_until_restart(RESTART_MARK);
    }
    outcome
}

#[derive(Debug, Clone, PartialEq)]
pub enum DriverError {
    Missing,
    Version(String),
    /// Installed just now; Windows has to restart first.
    RestartNeeded,
    Timeout,
    Refused,
    Network,
    Failed,
}

impl DriverError {
    /// The `attach_result` reason.
    pub fn reason(&self) -> &'static str {
        match self {
            DriverError::Missing | DriverError::Version(_) | DriverError::RestartNeeded => "driver_missing",
            DriverError::Timeout => "timeout",
            DriverError::Refused => "refused",
            DriverError::Network => "network",
            DriverError::Failed => "driver_error",
        }
    }
}

impl std::fmt::Display for DriverError {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        let setup = format!("Setup step: install usbip-win2 {REQUIRED_VERSION}, then start WireLess again.");
        match self {
            DriverError::Missing => write!(f, "The USB/IP driver is not installed. {setup}"),
            DriverError::Version(found) => write!(f, "USB/IP driver version {found} is installed. {setup}"),
            DriverError::RestartNeeded => write!(f, "Restart the PC to finish installing the USB driver."),
            DriverError::Timeout => write!(f, "the driver did not answer in time"),
            DriverError::Refused => write!(f, "the TV refused the device"),
            DriverError::Network => write!(f, "the driver could not reach the TV"),
            DriverError::Failed => write!(f, "the driver reported an error"),
        }
    }
}

/// `--receive-mode` of `usbip.exe attach`; `Default` passes nothing.
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub enum ReceiveMode {
    #[default]
    Default,
    LowLatency,
}

/// One row of `usbip port`.
#[derive(Debug, Clone, PartialEq)]
pub struct Port {
    pub port: u8,
    pub host: String,
    pub service: String,
    pub busid: BusId,
    /// `vvvv:pppp`, when the driver prints it.
    pub vid_pid: Option<String>,
}

pub trait Driver: Send {
    fn check(&mut self) -> Result<(), DriverError>;
    fn attach(&mut self, tv: Ipv4Addr, busid: &BusId, mode: ReceiveMode) -> Result<(), DriverError>;
    /// Stops the driver's own attempts to attach this remote device again.
    fn stop(&mut self, tv: Ipv4Addr, busid: &BusId) -> Result<(), DriverError>;
    fn detach(&mut self, port: u8) -> Result<(), DriverError>;
    fn ports(&mut self) -> Result<Vec<Port>, DriverError>;
}

pub fn attach_arguments(tv: Ipv4Addr, busid: &BusId, mode: ReceiveMode) -> Vec<String> {
    let mut args: Vec<String> =
        ["attach", "-r", &tv.to_string(), "-b", busid.as_str(), "--once"].map(String::from).to_vec();
    if mode == ReceiveMode::LowLatency {
        args.extend(["--receive-mode", "low-latency"].map(String::from));
    }
    args
}

pub fn stop_arguments(tv: Ipv4Addr, busid: &BusId) -> Vec<String> {
    ["attach", "-r", &tv.to_string(), "-b", busid.as_str(), "--stop"].map(String::from).to_vec()
}

pub fn detach_arguments(port: u8) -> Vec<String> {
    vec!["detach".into(), "-p".into(), port.to_string()]
}

/// Reads the output of `usbip port`. Rows that do not fit the expected shape are skipped.
pub fn parse_ports(output: &str) -> Vec<Port> {
    let mut ports = Vec::new();
    let mut number = None;
    let mut vid_pid = None;
    for line in output.lines().map(str::trim) {
        if let Some(rest) = line.strip_prefix("Port ") {
            number = rest.split_once(':').and_then(|(n, _)| n.parse::<u8>().ok()).filter(|n| *n > 0);
            vid_pid = None;
        } else if let Some(url) = line.strip_prefix("-> usbip://") {
            let parsed = url.rsplit_once('/').and_then(|(address, busid)| {
                let (host, service) = address.rsplit_once(':')?;
                Some((host, service, BusId::parse(busid)?))
            });
            if let (Some(port), Some((host, service, busid))) = (number.take(), parsed) {
                ports.push(Port { port, host: host.into(), service: service.into(), busid, vid_pid: vid_pid.take() });
            }
        } else if let Some(inside) = line.strip_suffix(')').and_then(|l| l.rsplit_once('(')).map(|(_, i)| i)
            && inside.len() == 9
            && inside.as_bytes()[4] == b':'
        {
            vid_pid = Some(inside.to_ascii_lowercase());
        }
    }
    ports
}

/// True for our TV's device server, and only that.
pub fn is_ours(port: &Port, tv: Ipv4Addr) -> bool {
    port.host == tv.to_string() && port.service == DATA_PORT.to_string()
}

fn classify(stderr: &str) -> DriverError {
    let text = stderr.to_ascii_lowercase();
    if ["actively refused", "timed out", "unreachable", "connect"].iter().any(|w| text.contains(w)) {
        DriverError::Network
    } else if ["refused", "not available", "busy", "not found"].iter().any(|w| text.contains(w)) {
        DriverError::Refused
    } else {
        DriverError::Failed
    }
}

pub struct UsbipExe {
    path: PathBuf,
    checked: bool,
    restart_mark: Option<String>,
}

impl UsbipExe {
    /// The installed driver tool, by full path.
    pub fn installed() -> UsbipExe {
        let programs = std::env::var_os("ProgramW6432")
            .or_else(|| std::env::var_os("ProgramFiles"))
            .unwrap_or_else(|| r"C:\Program Files".into());
        let mut driver = UsbipExe::at(PathBuf::from(programs).join("USBip").join("usbip.exe"));
        driver.restart_mark = Some(RESTART_MARK.into());
        driver
    }

    pub fn at(path: PathBuf) -> UsbipExe {
        UsbipExe { path, checked: false, restart_mark: None }
    }

    /// What the tool says about itself.
    pub fn version(&self) -> Result<String, DriverError> {
        self.run(&["--version".into()], SHORT).map(|v| crate::wire::clean(v.trim()))
    }

    fn run(&self, args: &[String], limit: Duration) -> Result<String, DriverError> {
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        if !self.path.is_absolute() || !self.path.is_file() {
            return Err(DriverError::Missing);
        }
        let mut child = Command::new(&self.path)
            .args(args)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .creation_flags(CREATE_NO_WINDOW)
            .spawn()
            .map_err(|_| DriverError::Failed)?;
        let read = |pipe: Option<Box<dyn Read + Send>>| {
            thread::spawn(move || {
                let mut bytes = Vec::new();
                if let Some(pipe) = pipe {
                    let _ = pipe.take(1 << 20).read_to_end(&mut bytes);
                }
                String::from_utf8_lossy(&bytes).into_owned()
            })
        };
        let stdout = read(child.stdout.take().map(|p| Box::new(p) as _));
        let stderr = read(child.stderr.take().map(|p| Box::new(p) as _));
        let started = Instant::now();
        let status = loop {
            match child.try_wait() {
                Ok(Some(status)) => break status,
                Ok(None) if started.elapsed() < limit => thread::sleep(Duration::from_millis(20)),
                _ => {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(DriverError::Timeout);
                }
            }
        };
        let output = stdout.join().unwrap_or_default();
        let errors = stderr.join().unwrap_or_default();
        if status.success() { Ok(output) } else { Err(classify(&errors)) }
    }
}

const SHORT: Duration = Duration::from_secs(10);
const ATTACH: Duration = Duration::from_secs(15);

impl Driver for UsbipExe {
    fn check(&mut self) -> Result<(), DriverError> {
        if self.restart_mark.as_deref().is_some_and(win::marked_until_restart) {
            return Err(DriverError::RestartNeeded);
        }
        if self.checked && self.path.is_file() {
            return Ok(());
        }
        let version = self.version()?;
        if version != REQUIRED_VERSION {
            return Err(DriverError::Version(version));
        }
        self.checked = true;
        Ok(())
    }

    fn attach(&mut self, tv: Ipv4Addr, busid: &BusId, mode: ReceiveMode) -> Result<(), DriverError> {
        self.check()?;
        self.run(&attach_arguments(tv, busid, mode), ATTACH).map(drop)
    }

    fn stop(&mut self, tv: Ipv4Addr, busid: &BusId) -> Result<(), DriverError> {
        self.check()?;
        self.run(&stop_arguments(tv, busid), SHORT).map(drop)
    }

    fn detach(&mut self, port: u8) -> Result<(), DriverError> {
        self.check()?;
        self.run(&detach_arguments(port), SHORT).map(drop)
    }

    fn ports(&mut self) -> Result<Vec<Port>, DriverError> {
        self.check()?;
        self.run(&["port".into()], SHORT).map(|out| parse_ports(&out))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Captured from `usbip.exe` 0.9.8.1 on this PC with the M1 controller attached.
    const ONE: &str = include_str!("../tests/samples/port-one.txt");

    #[test]
    fn real_output_is_read() {
        let ports = parse_ports(ONE);
        assert_eq!(ports.len(), 1);
        let port = &ports[0];
        assert_eq!((port.port, port.host.as_str(), port.service.as_str()), (1, "192.168.1.142", "3240"));
        assert_eq!(port.busid.as_str(), "1-10");
        assert_eq!(port.vid_pid.as_deref(), Some("2dc8:310a"));
        assert!(is_ours(port, Ipv4Addr::new(192, 168, 1, 142)));
        assert!(!is_ours(port, Ipv4Addr::new(192, 168, 1, 14)));
        assert!(parse_ports("").is_empty());
    }

    #[test]
    fn several_rows_and_damaged_rows() {
        // Built by repeating the real row; not captured output.
        let two = format!("{ONE}{}", ONE.replace("Port 01", "Port 02").replace("/1-10", "/2-3").replace(":3240", ":1234"));
        let ports = parse_ports(&two);
        assert_eq!(ports.len(), 2);
        assert!(!is_ours(&ports[1], Ipv4Addr::new(192, 168, 1, 142)), "another port number is another link");
        for bad in [ONE.replace("/1-10", "/-X"), ONE.replace("Port 01", "Port 999"), ONE.replace("usbip://", "")] {
            assert!(parse_ports(&bad).is_empty(), "{bad}");
        }
    }

    #[test]
    fn arguments_never_mean_all_devices() {
        let tv = Ipv4Addr::new(10, 0, 0, 2);
        let busid = BusId::parse("1-4").unwrap();
        assert_eq!(attach_arguments(tv, &busid, ReceiveMode::Default), ["attach", "-r", "10.0.0.2", "-b", "1-4", "--once"]);
        assert_eq!(attach_arguments(tv, &busid, ReceiveMode::LowLatency)[6..], ["--receive-mode", "low-latency"]);
        assert_eq!(stop_arguments(tv, &busid), ["attach", "-r", "10.0.0.2", "-b", "1-4", "--stop"]);
        assert_eq!(detach_arguments(3), ["detach", "-p", "3"]);
    }

    #[test]
    fn a_missing_driver_says_what_to_do() {
        let mut driver = UsbipExe::at(PathBuf::from(r"C:\no\such\usbip.exe"));
        let error = driver.check().unwrap_err();
        assert_eq!(error, DriverError::Missing);
        assert!(error.to_string().contains("Setup step"));
        assert!(DriverError::Version("1.0".into()).to_string().contains(REQUIRED_VERSION));
    }

    #[test]
    fn until_the_restart_nothing_is_tried() {
        let mark = format!("WireLess-test-driver-{}", std::process::id());
        let mut driver = UsbipExe::at(PathBuf::from(r"C:\no\such\usbip.exe"));
        driver.restart_mark = Some(mark.clone());
        assert_eq!(driver.check(), Err(DriverError::Missing));
        win::mark_until_restart(&mark).unwrap();
        let seen = driver.check();
        win::unmark(&mark);
        assert_eq!(seen, Err(DriverError::RestartNeeded));
        assert_eq!(DriverError::RestartNeeded.reason(), "driver_missing");
    }

    #[test]
    fn the_installer_is_never_started_from_elsewhere() {
        assert_eq!(install(Path::new("USBip-0.9.8.1-x64.exe"), Path::new("x.log")), Installed::Failed);
        assert_eq!(install(Path::new(r"C:\no\such\setup.exe"), Path::new("x.log")), Installed::Failed);
        assert_eq!(
            installer_arguments(Path::new(r"C:\a b\s.log")),
            "/SILENT /SUPPRESSMSGBOXES /NORESTART /TYPE=compact /TASKS=vcredist /LOG=\"C:\\a b\\s.log\""
        );
    }

    /// Read-only call of the real tool; run with `cargo test -- --ignored`.
    #[test]
    #[ignore]
    fn the_installed_driver_has_the_required_version() {
        let mut driver = UsbipExe::installed();
        driver.check().unwrap();
        driver.ports().unwrap();
    }
}
