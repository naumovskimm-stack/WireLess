//! The real Kotlin control and data servers (fake USB devices) against the real Rust client.
//!
//! First build the Kotlin side: `gradlew :control:testDebugUnitTest` in tv-app. Then, with
//! JAVA_HOME set: `cargo test -p wireless-cli -- --ignored --nocapture`.
//! The driver is fake: it sends a real USB/IP import and holds the connection.

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{Ipv4Addr, SocketAddrV4, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Receiver};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use wireless_core::config::Store;
use wireless_core::driver::{Driver, DriverError, Port, ReceiveMode};
use wireless_core::link::Link;
use wireless_core::session::{self, Options};
use wireless_core::state::Snapshot;
use wireless_core::wire::BusId;

const BIN: &str = env!("CARGO_BIN_EXE_wireless");

struct Tv {
    child: Child,
    input: ChildStdin,
    answers: Receiver<String>,
    control: SocketAddrV4,
    data: u16,
}

impl Drop for Tv {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

impl Tv {
    fn start() -> Tv {
        let list = std::env::var("WIRELESS_INTEROP_CLASSPATH").unwrap_or_else(|_| {
            concat!(env!("CARGO_MANIFEST_DIR"), "/../../tv-app/control/build/testDebugUnitTest.classpath").into()
        });
        let classpath = std::fs::read_to_string(list).expect("build the Kotlin tests first");
        let java = PathBuf::from(std::env::var_os("JAVA_HOME").expect("set JAVA_HOME")).join("bin/java.exe");
        let mut child = Command::new(java)
            .arg("-cp")
            .arg(classpath)
            .arg("wireless.control.InteropServerKt")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let (send, answers) = channel();
        let output = BufReader::new(child.stdout.take().unwrap());
        thread::spawn(move || {
            for line in output.lines().map_while(Result::ok) {
                if let Some(answer) = line.strip_prefix("> ") {
                    let _ = send.send(answer.to_string());
                }
            }
        });
        let input = child.stdin.take().unwrap();
        let ready = answers.recv_timeout(Duration::from_secs(30)).expect("the Kotlin server did not start");
        let words: Vec<&str> = ready.split(' ').collect();
        let control = SocketAddrV4::new(Ipv4Addr::LOCALHOST, words[1].parse().unwrap());
        Tv { child, input, answers, control, data: words[2].parse().unwrap() }
    }

    fn ask(&mut self, command: &str) -> String {
        writeln!(self.input, "{command}").unwrap();
        self.answers.recv_timeout(Duration::from_secs(10)).expect(command)
    }

    fn wait(&mut self, command: &str, expected: impl Fn(&str) -> bool) -> String {
        let started = Instant::now();
        loop {
            let answer = self.ask(command);
            if expected(&answer) {
                return answer;
            }
            assert!(started.elapsed() < Duration::from_secs(20), "{command}: still {answer}");
            thread::sleep(Duration::from_millis(50));
        }
    }
}

fn import(tv: Ipv4Addr, port: u16, busid: &str) -> Result<TcpStream, DriverError> {
    let mut socket = TcpStream::connect((tv, port)).map_err(|_| DriverError::Network)?;
    socket.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    let mut request = vec![0x01, 0x11, 0x80, 0x03, 0, 0, 0, 0];
    request.extend(busid.bytes());
    request.resize(40, 0);
    let mut reply = [0; 320];
    socket.write_all(&request).map_err(|_| DriverError::Refused)?;
    socket.read_exact(&mut reply).map_err(|_| DriverError::Refused)?;
    if reply[..8] != [0x01, 0x11, 0x00, 0x03, 0, 0, 0, 0] {
        return Err(DriverError::Refused);
    }
    Ok(socket)
}

struct Attached {
    port: Port,
    socket: TcpStream,
}

#[derive(Clone)]
struct FakeDriver {
    data: u16,
    attached: Arc<Mutex<Vec<Attached>>>,
    next: Arc<Mutex<u8>>,
}

impl FakeDriver {
    fn count(&self) -> usize {
        self.attached.lock().unwrap().len()
    }
}

impl Driver for FakeDriver {
    fn check(&mut self) -> Result<(), DriverError> {
        Ok(())
    }

    fn attach(&mut self, tv: Ipv4Addr, busid: &BusId, _mode: ReceiveMode) -> Result<(), DriverError> {
        let socket = import(tv, self.data, busid.as_str())?;
        let mut next = self.next.lock().unwrap();
        *next += 1;
        let port = Port { port: *next, host: tv.to_string(), service: "3240".into(), busid: busid.clone(), vid_pid: None };
        self.attached.lock().unwrap().push(Attached { port, socket });
        Ok(())
    }

    fn stop(&mut self, _tv: Ipv4Addr, _busid: &BusId) -> Result<(), DriverError> {
        Ok(())
    }

    fn detach(&mut self, port: u8) -> Result<(), DriverError> {
        self.attached.lock().unwrap().retain(|a| a.port.port != port);
        Ok(())
    }

    /// A port whose connection the TV closed is gone, as with the real driver.
    fn ports(&mut self) -> Result<Vec<Port>, DriverError> {
        let mut attached = self.attached.lock().unwrap();
        attached.retain(|a| {
            a.socket.set_nonblocking(true).unwrap();
            match a.socket.peek(&mut [0]) {
                Ok(n) => n > 0,
                Err(e) => e.kind() == std::io::ErrorKind::WouldBlock,
            }
        });
        Ok(attached.iter().map(|a| a.port.clone()).collect())
    }
}

fn command(dir: &Path, args: &[&str]) -> Command {
    let mut command = Command::new(BIN);
    command.args(args).env("WIRELESS_CONFIG_DIR", dir);
    command.stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped());
    command
}

/// `wireless pair` with the code typed once the TV shows it; `wrong` types another one.
fn pair(tv: &mut Tv, dir: &Path, wrong: bool) -> (bool, String) {
    tv.ask("open");
    let mut child = command(dir, &["pair", &tv.control.to_string()]).spawn().unwrap();
    let shown = tv.wait("pairing", |v| v.starts_with("Code "));
    let code: u32 = shown[5..].parse().unwrap();
    let typed = if wrong { (code + 1) % 1_000_000 } else { code };
    writeln!(child.stdin.take().unwrap(), "{typed:06}").unwrap();
    if !wrong {
        tv.wait("pairing", |v| v.starts_with("Confirm "));
        let second = command(dir, &["unpair"]).output().unwrap();
        assert!(String::from_utf8_lossy(&second.stderr).contains("is running"));
        tv.ask(&format!("allow {code:06}"));
    }
    let output = child.wait_with_output().unwrap();
    let text = String::from_utf8_lossy(&output.stdout).into_owned() + &String::from_utf8_lossy(&output.stderr);
    (output.status.success(), text)
}

/// A PC that never paired: no device list, `not_paired`, and then nothing.
fn stranger_is_refused(tv: &Tv, dir: &Path) {
    let identity = Store::new(dir).identity().unwrap();
    let mut link = Link::connect(tv.control, &identity.certificate, &identity.key, None).unwrap();
    link.send(&json!({"type": "hello", "v": 1, "device_id": "x", "name": "Stranger"})).unwrap();
    let hello = link.expect(Duration::from_secs(5)).unwrap();
    assert_eq!((hello["type"].as_str(), hello["paired"].as_bool()), (Some("hello"), Some(false)));
    link.send(&json!({"type": "set_enabled", "id": 1, "key": "2dc8:310a:-", "busid": "1-4", "enabled": true}))
        .unwrap();
    let answer: Value = link.expect(Duration::from_secs(5)).unwrap();
    assert_eq!(answer["code"], "not_paired", "{answer}");
    assert!(link.expect(Duration::from_secs(5)).is_err());
}

#[test]
#[ignore]
fn rust_client_against_the_kotlin_server() {
    let root = std::env::temp_dir().join(format!("wireless-interop-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    let (dir, stranger) = (root.join("pc"), root.join("stranger"));
    let mut tv = Tv::start();

    stranger_is_refused(&tv, &stranger);
    tv.ask("plug 1 4");
    tv.ask("on 1 4");
    assert!(import(Ipv4Addr::LOCALHOST, tv.data, "1-4").is_err(), "a device left the TV with no paired PC");
    tv.ask("off 1 4");
    tv.ask("unplug 1 4");
    println!("nothing paired: no control, no device data");

    let (ok, text) = pair(&mut tv, &dir, true);
    assert!(!ok && text.contains("not the code"), "{text}");
    assert_eq!(tv.ask("paired"), "-");
    assert!(Store::new(&dir).load().unwrap().paired_tv.is_none());
    println!("wrong code: refused, nothing pinned");

    let (ok, text) = pair(&mut tv, &dir, false);
    assert!(ok, "{text}");
    assert_ne!(tv.ask("paired"), "-");
    let store = Arc::new(Store::new(&dir));
    assert_eq!(store.load().unwrap().paired_tv.unwrap().name, "Interop TV");
    println!("pairing: ok");

    let driver = FakeDriver { data: tv.data, attached: Default::default(), next: Default::default() };
    let lines = Arc::new(Mutex::new(Vec::<String>::new()));
    let said = |text: &str| lines.lock().unwrap().iter().filter(|l| l.contains(text)).count();
    let stop = Arc::new(AtomicBool::new(false));
    let (commands, incoming) = std::sync::mpsc::channel();
    let names = Arc::new(Mutex::new(Vec::<String>::new()));
    let client = {
        let (store, driver, stop, lines) = (store.clone(), driver.clone(), stop.clone(), lines.clone());
        let names = names.clone();
        thread::spawn(move || {
            let options = Options {
                mode: ReceiveMode::Default,
                discover: Box::new(Vec::new),
                report: Box::new(move |s: &Snapshot| {
                    *names.lock().unwrap() = s.devices.iter().map(|d| format!("{}={}", d.busid, d.name)).collect();
                }),
                commands: incoming,
                request_limit: session::REQUEST_LIMIT,
            };
            let log = Arc::new(move |line: &str| {
                println!("  pc: {line}");
                lines.lock().unwrap().push(line.to_string());
            });
            session::run(store, Box::new(driver), options, stop, log)
        })
    };

    tv.wait("peer", |p| p != "-");
    tv.ask("plug 1 4");
    tv.ask("on 1 4");
    tv.wait("devices", |d| d == "1-4=attached");
    assert_eq!(driver.count(), 1);
    println!("attach: ok");

    stranger_is_refused(&tv, &stranger);
    assert_eq!(tv.ask("devices"), "1-4=attached");
    println!("unpaired client: refused, the paired PC unaffected");

    tv.ask("restart");
    let started = Instant::now();
    while said("connected to") < 2 {
        assert!(started.elapsed() < Duration::from_secs(20), "no reconnect");
        thread::sleep(Duration::from_millis(50));
    }
    tv.wait("devices", |d| d == "1-4=attached");
    assert_eq!(driver.count(), 1);
    println!("reconnect: ok, the live attachment was kept");

    tv.ask("unplug 1 4");
    tv.ask("plug 1 5");
    tv.wait("devices", |d| d == "1-5=attached");
    assert_eq!(driver.count(), 1);
    println!("replug with a new bus id: ok");

    let started = Instant::now();
    tv.ask("off 1 5");
    tv.wait("devices", |d| d == "1-5=available");
    assert!(started.elapsed() < Duration::from_secs(4), "the TV gave up waiting for detach_result");
    assert_eq!(driver.count(), 0);
    println!("detach: ok in {} ms", started.elapsed().as_millis());
    tv.ask("on 1 5");
    tv.wait("devices", |d| d == "1-5=attached");

    // A second controller, this one with a serial number, is renamed and back again.
    tv.ask("plug 1 6 SERIAL1");
    tv.ask("on 1 6");
    tv.wait("devices", |d| d == "1-5=attached 1-6=attached");
    let mut rename = |name: Option<&str>, shown: &str| {
        let busid = BusId::parse("1-6").unwrap();
        commands.send(wireless_core::state::Command::Rename { busid, name: name.map(String::from) }).unwrap();
        let expected = format!("1-6={shown}");
        let started = Instant::now();
        while !names.lock().unwrap().contains(&expected) {
            assert!(started.elapsed() < Duration::from_secs(10), "the PC never showed {shown}");
            thread::sleep(Duration::from_millis(50));
        }
        tv.wait("names", |n| n == format!("1-5=Test controller|{expected}"));
    };
    rename(Some("  Blue\tpad  "), "Blue pad");
    rename(None, "Test controller");
    assert_eq!(driver.count(), 2, "renaming detached nothing");
    tv.ask("unplug 1 6");
    tv.wait("devices", |d| d == "1-5=attached");
    println!("rename and clear: ok");

    tv.ask("forget");
    let started = Instant::now();
    while said("does not know this PC") == 0 {
        assert!(started.elapsed() < Duration::from_secs(20), "forget went unnoticed");
        thread::sleep(Duration::from_millis(50));
    }
    println!("forgotten by the TV: reported, no new pairing");

    stop.store(true, Ordering::SeqCst);
    client.join().unwrap().unwrap();
    assert_eq!(driver.count(), 0);
    let _ = std::fs::remove_dir_all(root);
}
