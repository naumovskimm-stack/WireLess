//! `wireless`: the command-line client.

use std::fs;
use std::io::{BufRead, Write};
use std::net::{Ipv4Addr, SocketAddrV4};
use std::path::PathBuf;
use std::process::ExitCode;
use std::sync::atomic::AtomicBool;
use std::sync::mpsc::{channel, Receiver};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use wireless_core::config::Store;
use wireless_core::discovery::{self, Found};
use wireless_core::driver::{is_ours, Driver, ReceiveMode, UsbipExe};
use wireless_core::session::{self, Options};
use wireless_core::wire::{self, CONTROL_PORT};
use wireless_core::{pairing, win, Log};

const HELP: &str = "\
wireless discover            look for TVs on this network
wireless pair [address]      pair with a TV (choose \"Pair a PC\" on the TV first)
wireless run                 keep the TV's devices attached; stop with Ctrl+C
wireless status              show what is paired and attached
wireless unpair              forget the TV
wireless autostart on|off    run when you sign in to Windows (this user only)

`run` options: --background (no window), --low-latency (driver receive mode)

USB data travels over your network without encryption.";

const AUTOSTART: &str = "WireLess";
const BROWSE: Duration = Duration::from_secs(3);

type Result<T = ()> = std::result::Result<T, String>;

fn say(line: &str) {
    // A closed console must not stop the program.
    let _ = writeln!(std::io::stdout(), "{line}");
}

fn data_dir() -> Result<(PathBuf, bool)> {
    if let Some(dir) = std::env::var_os("WIRELESS_CONFIG_DIR") {
        return Ok((dir.into(), true));
    }
    let local = std::env::var_os("LOCALAPPDATA").ok_or("LOCALAPPDATA is not set")?;
    Ok((PathBuf::from(local).join("WireLess"), false))
}

struct App {
    store: Arc<Store>,
    mutex: String,
}

impl App {
    fn new() -> Result<App> {
        let (dir, custom) = data_dir()?;
        let mut mutex = "WireLess-run".to_string();
        if custom {
            let hash = wire::sha256(&[dir.to_string_lossy().as_bytes()]);
            mutex += &wire::to_hex(&hash[..4]);
        }
        Ok(App { store: Arc::new(Store::new(dir)), mutex })
    }

    /// Commands that change the pairing must not race a running client.
    fn exclusive(&self) -> Result<win::Instance> {
        win::single_instance(&self.mutex).ok_or_else(|| "`wireless run` is running. Stop it first.".into())
    }

    fn discover(&self) {
        say("Looking for TVs...");
        let found = discovery::discover(discovery::SERVICE, BROWSE);
        if found.is_empty() {
            say("No TV found. You can still use its IP address: wireless pair 192.168.1.20");
        }
        for tv in found {
            say(&format!("{}  {}", tv.address.ip(), tv.name));
        }
    }

    fn pair(&self, address: Option<&str>) -> Result {
        let _only = self.exclusive()?;
        let config = self.store.load().map_err(|e| e.to_string())?;
        if let Some(old) = &config.paired_tv {
            say(&format!("This replaces the paired TV \"{}\" if pairing succeeds.", old.name));
        }
        let lines = stdin_lines();
        let address = match address {
            Some(text) => parse_address(text)?,
            None => choose(&lines)?,
        };
        let identity = self.store.identity().map_err(|e| e.to_string())?;
        say(&format!("Connecting to {}...", address.ip()));
        let tv = pairing::pair(
            address,
            &identity,
            &lines,
            &AtomicBool::new(false),
            || say("Type the 6-digit code shown on the TV, then press Enter:"),
            || say("The code is right. Now choose Allow on the TV."),
        )
        .map_err(|e| format!("Pairing failed: {e}."))?;
        let name = tv.name.clone();
        self.store.update(|c| c.paired_tv = Some(tv)).map_err(|e| e.to_string())?;
        say(&format!("Paired with \"{name}\". Start it with: wireless run"));
        Ok(())
    }

    fn run(&self, flags: &[String]) -> Result {
        let mut mode = ReceiveMode::Default;
        for flag in flags {
            match flag.as_str() {
                "--background" => win::leave_console(),
                "--low-latency" => mode = ReceiveMode::LowLatency,
                other => return Err(format!("unknown option {other}")),
            }
        }
        let Some(_only) = win::single_instance(&self.mutex) else {
            return Err("WireLess is already running.".into());
        };
        let log = self.log()?;
        log("started. USB data travels over your network without encryption");
        for damaged in self.store.damaged_copies() {
            log(&format!("a damaged settings file was kept at {}", damaged.display()));
        }
        let mut driver = UsbipExe::installed();
        if let Err(e) = driver.check() {
            log(&e.to_string());
        }
        let stop = Arc::new(AtomicBool::new(false));
        win::stop_on_console_events(stop.clone());
        let options = Options {
            mode,
            discover: Box::new(|| discovery::discover(discovery::SERVICE, BROWSE)),
            report: Box::new(|_| {}),
            commands: channel().1,
            request_limit: session::REQUEST_LIMIT,
        };
        let result = session::run(self.store.clone(), Box::new(driver), options, stop, log.clone());
        match result {
            Ok(()) => {
                log("stopped");
                Ok(())
            }
            Err(e) => {
                log(&e.to_string());
                Err(e.to_string())
            }
        }
    }

    /// To the screen and to `wireless.log`, which is replaced once it passes 1 MiB.
    fn log(&self) -> Result<Log> {
        let dir = self.store.dir();
        fs::create_dir_all(dir).map_err(|e| e.to_string())?;
        let path = dir.join("wireless.log");
        if fs::metadata(&path).is_ok_and(|m| m.len() > 1 << 20) {
            let _ = fs::rename(&path, dir.join("wireless.old.log"));
        }
        let file = fs::OpenOptions::new().create(true).append(true).open(path).map_err(|e| e.to_string())?;
        let file = Mutex::new(file);
        Ok(Arc::new(move |line: &str| {
            let line = format!("{}  {line}", win::local_time());
            say(&line);
            let mut file = file.lock().unwrap_or_else(|e| e.into_inner());
            let _ = writeln!(file, "{line}");
        }))
    }

    /// Never connects to the TV: that would replace a running client's connection.
    fn status(&self) -> Result {
        let config = self.store.load().map_err(|e| e.to_string())?;
        match &config.paired_tv {
            Some(tv) => say(&format!("Paired TV: {} (last address {})", tv.name, tv.last_address)),
            None => say("Paired TV: none"),
        }
        let running = win::single_instance(&self.mutex).is_none();
        say(if running { "WireLess is running." } else { "WireLess is not running." });
        let mut driver = UsbipExe::installed();
        match driver.ports() {
            Ok(ports) => {
                let tv: Option<Ipv4Addr> = config
                    .paired_tv
                    .as_ref()
                    .and_then(|t| t.last_address.parse::<SocketAddrV4>().ok())
                    .map(|a| *a.ip());
                let ours: Vec<_> = ports.iter().filter(|p| tv.is_some_and(|tv| is_ours(p, tv))).collect();
                say(&format!("Attached from the TV: {}", ours.len()));
                for p in ours {
                    say(&format!("  port {}: bus {} {}", p.port, p.busid, p.vid_pid.as_deref().unwrap_or("")));
                }
            }
            Err(e) => say(&e.to_string()),
        }
        let autostart = win::autostart(AUTOSTART).is_some();
        say(&format!("Start at sign-in: {}", if autostart { "on" } else { "off" }));
        say(&format!("Log: {}", self.store.dir().join("wireless.log").display()));
        for damaged in self.store.damaged_copies() {
            say(&format!("A damaged settings file was kept at {}", damaged.display()));
        }
        Ok(())
    }

    fn unpair(&self) -> Result {
        let _only = self.exclusive()?;
        let had = self.store.update(|c| c.paired_tv.take()).map_err(|e| e.to_string())?;
        match had {
            Some(tv) => say(&format!("Forgot \"{}\". On the TV you can also choose \"Forget this PC\".", tv.name)),
            None => say("No TV was paired."),
        }
        Ok(())
    }

    fn autostart(&self, on: bool) -> Result {
        let command = if on {
            let exe = std::env::current_exe().map_err(|e| e.to_string())?;
            Some(format!("\"{}\" run --background", exe.display()))
        } else {
            None
        };
        win::set_autostart(AUTOSTART, command.as_deref()).map_err(|e| format!("Windows refused: {e}"))?;
        self.store.update(|c| c.settings.start_at_login = on).map_err(|e| e.to_string())?;
        say(if on { "WireLess now starts when you sign in." } else { "WireLess no longer starts by itself." });
        Ok(())
    }
}

/// Lines typed by the user, read on a thread so the connection can be kept alive meanwhile.
fn stdin_lines() -> Receiver<String> {
    let (send, receive) = channel();
    thread::spawn(move || {
        for line in std::io::stdin().lock().lines() {
            let Ok(line) = line else { break };
            if send.send(line).is_err() {
                break;
            }
        }
    });
    receive
}

/// `a.b.c.d` or `a.b.c.d:port`. Not a host name: the driver gets the same address literal.
fn parse_address(text: &str) -> Result<SocketAddrV4> {
    let text = text.trim();
    text.parse::<SocketAddrV4>()
        .or_else(|_| text.parse::<Ipv4Addr>().map(|ip| SocketAddrV4::new(ip, CONTROL_PORT)))
        .map_err(|_| "Give the TV's IP address, for example 192.168.1.20".into())
}

fn choose(lines: &Receiver<String>) -> Result<SocketAddrV4> {
    say("Looking for TVs...");
    let found: Vec<Found> = discovery::discover(discovery::SERVICE, BROWSE);
    if let [only] = found.as_slice() {
        say(&format!("Found \"{}\".", only.name));
        return Ok(only.address);
    }
    for tv in &found {
        say(&format!("{}  {}", tv.address.ip(), tv.name));
    }
    say("Type the TV's IP address, then press Enter:");
    let typed = lines.recv().map_err(|_| "cancelled")?;
    let address = parse_address(&typed)?;
    Ok(found.iter().find(|f| f.address.ip() == address.ip()).map_or(address, |f| f.address))
}

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let words: Vec<&str> = args.iter().map(String::as_str).collect();
    let result = App::new().and_then(|app| match words.as_slice() {
        ["discover"] => {
            app.discover();
            Ok(())
        }
        ["pair"] => app.pair(None),
        ["pair", address] => app.pair(Some(address)),
        ["run", ..] => app.run(&args[1..]),
        ["status"] => app.status(),
        ["unpair"] => app.unpair(),
        ["autostart", "on"] => app.autostart(true),
        ["autostart", "off"] => app.autostart(false),
        _ => {
            say(HELP);
            Ok(())
        }
    });
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            let _ = writeln!(std::io::stderr(), "{e}");
            ExitCode::FAILURE
        }
    }
}
