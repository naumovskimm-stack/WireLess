//! The few Windows calls: key protection, one instance, autostart and Ctrl+C.

use std::io;
use std::os::windows::ffi::OsStrExt;
use std::os::windows::process::CommandExt;
use std::path::Path;
use std::process::Command;
use std::ptr::{null, null_mut};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, OnceLock};
use std::thread;
use std::time::{Duration, Instant};

use windows_sys::Win32::Foundation::{
    CloseHandle, GetLastError, LocalFree, ERROR_ALREADY_EXISTS, ERROR_CANCELLED, ERROR_FILE_NOT_FOUND, ERROR_SUCCESS,
    HANDLE,
};
use windows_sys::Win32::Networking::WinHttp::{
    WinHttpCloseHandle, WinHttpConnect, WinHttpOpen, WinHttpOpenRequest, WinHttpReadData, WinHttpReceiveResponse,
    WinHttpSendRequest, WinHttpSetTimeouts, WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY, WINHTTP_FLAG_SECURE,
};
use windows_sys::Win32::Security::Cryptography::{
    CryptProtectData, CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
};
use windows_sys::Win32::System::Console::{FreeConsole, SetConsoleCtrlHandler};
use windows_sys::Win32::System::Registry::{
    RegCloseKey, RegCreateKeyExW, RegDeleteKeyValueW, RegDeleteKeyW, RegGetValueW, RegOpenKeyExW, RegSetKeyValueW,
    HKEY, HKEY_CURRENT_USER, HKEY_LOCAL_MACHINE, KEY_QUERY_VALUE, KEY_WOW64_64KEY, KEY_WRITE, REG_OPTION_VOLATILE,
    REG_SZ, RRF_RT_REG_SZ,
};
use windows_sys::Win32::System::SystemInformation::GetLocalTime;
use windows_sys::Win32::System::Threading::{
    CreateEventW, CreateMutexW, GetExitCodeProcess, OpenEventW, OpenMutexW, SetEvent, WaitForSingleObject,
    EVENT_MODIFY_STATE, INFINITE,
};
use windows_sys::Win32::UI::Shell::{ShellExecuteExW, SEE_MASK_NOASYNC, SEE_MASK_NOCLOSEPROCESS, SHELLEXECUTEINFOW};

pub(crate) fn wide(text: &str) -> Vec<u16> {
    text.encode_utf16().chain([0]).collect()
}

pub fn computer_name() -> String {
    std::env::var("COMPUTERNAME").ok().filter(|n| !n.is_empty()).unwrap_or_else(|| "Windows PC".into())
}

/// `YYYY-MM-DD HH:MM:SS` on this PC's clock.
pub fn local_time() -> String {
    // SAFETY: a plain structure that the call fills.
    let t = unsafe {
        let mut t = std::mem::zeroed();
        GetLocalTime(&mut t);
        t
    };
    format!("{:04}-{:02}-{:02} {:02}:{:02}:{:02}", t.wYear, t.wMonth, t.wDay, t.wHour, t.wMinute, t.wSecond)
}

fn crypt(data: &[u8], protect: bool) -> io::Result<Vec<u8>> {
    let length = u32::try_from(data.len()).map_err(|_| io::Error::other("too much data"))?;
    let input = CRYPT_INTEGER_BLOB { cbData: length, pbData: data.as_ptr().cast_mut() };
    let mut output = CRYPT_INTEGER_BLOB { cbData: 0, pbData: null_mut() };
    // SAFETY: `input` outlives the call, which only reads it, and `output` is filled by Windows.
    let ok = unsafe {
        if protect {
            CryptProtectData(&input, null(), null(), null(), null(), CRYPTPROTECT_UI_FORBIDDEN, &mut output)
        } else {
            CryptUnprotectData(&input, null_mut(), null(), null(), null(), CRYPTPROTECT_UI_FORBIDDEN, &mut output)
        }
    };
    if ok == 0 || output.pbData.is_null() {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: on success Windows returned `cbData` bytes that we must free.
    unsafe {
        let bytes = std::slice::from_raw_parts(output.pbData, output.cbData as usize).to_vec();
        LocalFree(output.pbData.cast());
        Ok(bytes)
    }
}

/// Encrypts for the current Windows user (DPAPI).
pub fn protect(data: &[u8]) -> io::Result<Vec<u8>> {
    crypt(data, true)
}

pub fn unprotect(data: &[u8]) -> io::Result<Vec<u8>> {
    crypt(data, false)
}

/// Held as long as the program is the only one with this name.
pub struct Instance(HANDLE);

impl Drop for Instance {
    fn drop(&mut self) {
        // SAFETY: the handle is ours and closed once.
        unsafe { CloseHandle(self.0) };
    }
}

/// None when another process of this user's session holds the name.
pub fn single_instance(name: &str) -> Option<Instance> {
    let name = wide(&format!(r"Local\{name}"));
    // SAFETY: the name is a terminated string that outlives the call.
    let (handle, error) = unsafe { (CreateMutexW(null(), 0, name.as_ptr()), GetLastError()) };
    if handle.is_null() {
        return None;
    }
    let instance = Instance(handle);
    (error != ERROR_ALREADY_EXISTS).then_some(instance)
}

/// The right to open a mutex only to see whether it exists.
const SYNCHRONIZE: u32 = 0x0010_0000;

/// Held by a running copy so that `--quit` can find it and ask it to stop.
pub struct QuitListener {
    _instance: Instance,
    event: HANDLE,
}

// SAFETY: the handles are only waited on and closed, which any thread may do.
unsafe impl Send for QuitListener {}

impl Drop for QuitListener {
    fn drop(&mut self) {
        // SAFETY: the handle is ours and closed once.
        unsafe { CloseHandle(self.event) };
    }
}

fn quit_event(name: &str) -> Vec<u16> {
    wide(&format!(r"Local\{name}-quit"))
}

/// None when another copy already listens under this name.
pub fn listen_for_quit(name: &str) -> Option<QuitListener> {
    // The event first: whoever sees the name can then always signal it.
    let event_name = quit_event(name);
    // SAFETY: the name is a terminated string that outlives the call.
    let event = unsafe { CreateEventW(null(), 0, 0, event_name.as_ptr()) };
    if event.is_null() {
        return None;
    }
    match single_instance(name) {
        Some(instance) => Some(QuitListener { _instance: instance, event }),
        None => {
            // SAFETY: just created and not used elsewhere.
            unsafe { CloseHandle(event) };
            None
        }
    }
}

impl QuitListener {
    /// Blocks until another process asks this one to stop.
    pub fn wait(&self) {
        // SAFETY: the handle lives as long as `self`.
        unsafe { WaitForSingleObject(self.event, INFINITE) };
    }
}

/// Asks the copy listening under `name` to stop and waits for it to be gone.
/// True when nothing runs under the name any more; false after `limit`.
pub fn ask_to_quit(name: &str, limit: Duration) -> bool {
    let (mutex, event_name) = (wide(&format!(r"Local\{name}")), quit_event(name));
    let until = Instant::now() + limit;
    let mut asked = false;
    loop {
        // SAFETY: terminated strings; every opened handle is closed again.
        unsafe {
            let running = OpenMutexW(SYNCHRONIZE, 0, mutex.as_ptr());
            if running.is_null() {
                return true;
            }
            CloseHandle(running);
            if !asked {
                let event = OpenEventW(EVENT_MODIFY_STATE, 0, event_name.as_ptr());
                if !event.is_null() {
                    asked = SetEvent(event) != 0;
                    CloseHandle(event);
                }
            }
        }
        if Instant::now() >= until {
            return false;
        }
        thread::sleep(Duration::from_millis(100));
    }
}

/// Runs a program as administrator, after Windows has asked the user, and waits for its exit
/// code. None when the user said no.
pub fn run_elevated(program: &Path, parameters: &str) -> io::Result<Option<u32>> {
    let file: Vec<u16> = program.as_os_str().encode_wide().chain([0]).collect();
    let (verb, parameters) = (wide("runas"), wide(parameters));
    // SAFETY: a plain structure; the strings outlive the calls and the process handle is closed.
    unsafe {
        let mut info: SHELLEXECUTEINFOW = std::mem::zeroed();
        info.cbSize = size_of::<SHELLEXECUTEINFOW>() as u32;
        info.fMask = SEE_MASK_NOCLOSEPROCESS | SEE_MASK_NOASYNC;
        info.lpVerb = verb.as_ptr();
        info.lpFile = file.as_ptr();
        info.lpParameters = parameters.as_ptr();
        info.nShow = 1;
        if ShellExecuteExW(&mut info) == 0 {
            let error = GetLastError();
            return if error == ERROR_CANCELLED { Ok(None) } else { Err(io::Error::from_raw_os_error(error as i32)) };
        }
        if info.hProcess.is_null() {
            return Err(io::Error::other("no process was started"));
        }
        WaitForSingleObject(info.hProcess, INFINITE);
        let mut code = 1;
        let ok = GetExitCodeProcess(info.hProcess, &mut code);
        CloseHandle(info.hProcess);
        if ok == 0 { Err(io::Error::last_os_error()) } else { Ok(Some(code)) }
    }
}

/// A key that Windows itself removes at the next restart: it stands for "a restart is needed".
/// Our installer writes the same key under the machine hive.
pub fn mark_until_restart(name: &str) -> io::Result<()> {
    let path = wide(&format!(r"Software\{name}"));
    let mut key: HKEY = null_mut();
    // SAFETY: the path is terminated, and the opened key is closed.
    unsafe {
        registry(RegCreateKeyExW(
            HKEY_CURRENT_USER,
            path.as_ptr(),
            0,
            null(),
            REG_OPTION_VOLATILE,
            KEY_WRITE,
            null(),
            &mut key,
            null_mut(),
        ))?;
        RegCloseKey(key);
    }
    Ok(())
}

pub fn marked_until_restart(name: &str) -> bool {
    let path = wide(&format!(r"Software\{name}"));
    [HKEY_CURRENT_USER, HKEY_LOCAL_MACHINE].into_iter().any(|hive| {
        let mut key: HKEY = null_mut();
        // SAFETY: the path is terminated, and the opened key is closed.
        unsafe {
            let found = RegOpenKeyExW(hive, path.as_ptr(), 0, KEY_QUERY_VALUE | KEY_WOW64_64KEY, &mut key) == ERROR_SUCCESS;
            if found {
                RegCloseKey(key);
            }
            found
        }
    })
}

/// Only for tests: removes a mark of this user.
pub fn unmark(name: &str) {
    let path = wide(&format!(r"Software\{name}"));
    // SAFETY: the path is terminated.
    unsafe { RegDeleteKeyW(HKEY_CURRENT_USER, path.as_ptr()) };
}

/// Restarts Windows in a few seconds. Only ever after the user chose it.
pub fn restart_pc() -> io::Result<()> {
    let windows = std::env::var_os("SystemRoot").unwrap_or_else(|| r"C:\Windows".into());
    Command::new(Path::new(&windows).join("System32").join("shutdown.exe"))
        .args(["/r", "/t", "5"])
        .creation_flags(0x0800_0000)
        .spawn()
        .map(drop)
}

/// Shows a folder in Explorer.
pub fn open_folder(folder: &Path) -> io::Result<()> {
    let windows = std::env::var_os("SystemRoot").unwrap_or_else(|| r"C:\Windows".into());
    Command::new(Path::new(&windows).join("explorer.exe")).arg(folder).spawn().map(drop)
}

/// Opens a web page in the user's browser.
pub fn open_page(address: &str) -> io::Result<()> {
    open_folder(Path::new(address))
}

struct Web(*mut std::ffi::c_void);

impl Web {
    fn new(handle: *mut std::ffi::c_void) -> io::Result<Web> {
        if handle.is_null() { Err(io::Error::last_os_error()) } else { Ok(Web(handle)) }
    }
}

impl Drop for Web {
    fn drop(&mut self) {
        // SAFETY: the handle is ours and closed once.
        unsafe { WinHttpCloseHandle(self.0) };
    }
}

fn done(ok: i32) -> io::Result<()> {
    if ok == 0 { Err(io::Error::last_os_error()) } else { Ok(()) }
}

/// The body of `https://host/path`, read through Windows, which checks the certificate.
pub fn https_get(host: &str, path: &str, limit: usize) -> io::Result<Vec<u8>> {
    let (agent, host, path, verb) = (wide("WireLess"), wide(host), wide(path), wide("GET"));
    // SAFETY: the strings are terminated and outlive the calls, the buffer's length is passed with
    // it, and `Web` closes each handle, the newest first.
    unsafe {
        let session = Web::new(WinHttpOpen(agent.as_ptr(), WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY, null(), null(), 0))?;
        done(WinHttpSetTimeouts(session.0, 10_000, 10_000, 10_000, 10_000))?;
        let server = Web::new(WinHttpConnect(session.0, host.as_ptr(), 443, 0))?;
        let request = Web::new(WinHttpOpenRequest(
            server.0,
            verb.as_ptr(),
            path.as_ptr(),
            null(),
            null(),
            null(),
            WINHTTP_FLAG_SECURE,
        ))?;
        done(WinHttpSendRequest(request.0, null(), 0, null(), 0, 0, 0))?;
        done(WinHttpReceiveResponse(request.0, null_mut()))?;
        let mut body = Vec::new();
        let mut part = [0u8; 4096];
        loop {
            let mut read = 0;
            done(WinHttpReadData(request.0, part.as_mut_ptr().cast(), part.len() as u32, &mut read))?;
            if read == 0 {
                return Ok(body);
            }
            body.extend_from_slice(&part[..read as usize]);
            if body.len() > limit {
                return Err(io::Error::other("the answer is too long"));
            }
        }
    }
}

const RUN_KEY: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";

fn registry(code: u32) -> io::Result<()> {
    if code == ERROR_SUCCESS { Ok(()) } else { Err(io::Error::from_raw_os_error(code as i32)) }
}

/// Starts `command` when the current user signs in; None removes the entry.
pub fn set_autostart(value: &str, command: Option<&str>) -> io::Result<()> {
    let (key, value) = (wide(RUN_KEY), wide(value));
    match command {
        Some(command) => {
            let data = wide(command);
            let bytes = (data.len() * 2) as u32;
            // SAFETY: all pointers are to terminated strings that outlive the call.
            registry(unsafe {
                RegSetKeyValueW(HKEY_CURRENT_USER, key.as_ptr(), value.as_ptr(), REG_SZ, data.as_ptr().cast(), bytes)
            })
        }
        None => {
            // SAFETY: as above.
            let code = unsafe { RegDeleteKeyValueW(HKEY_CURRENT_USER, key.as_ptr(), value.as_ptr()) };
            if code == ERROR_FILE_NOT_FOUND { Ok(()) } else { registry(code) }
        }
    }
}

pub fn autostart(value: &str) -> Option<String> {
    let (key, value) = (wide(RUN_KEY), wide(value));
    let mut data = [0u16; 2048];
    let mut bytes = size_of_val(&data) as u32;
    // SAFETY: `bytes` is the size of `data`, and Windows terminates the string.
    let code = unsafe {
        RegGetValueW(
            HKEY_CURRENT_USER,
            key.as_ptr(),
            value.as_ptr(),
            RRF_RT_REG_SZ,
            null_mut(),
            data.as_mut_ptr().cast(),
            &mut bytes,
        )
    };
    (code == ERROR_SUCCESS).then(|| String::from_utf16_lossy(&data[..(bytes as usize / 2).saturating_sub(1)]))
}

static STOP: OnceLock<Arc<AtomicBool>> = OnceLock::new();

unsafe extern "system" fn on_console_event(event: u32) -> i32 {
    if let Some(stop) = STOP.get() {
        stop.store(true, Ordering::SeqCst);
    }
    // Closing the window or signing out ends the process when this returns: give it time.
    if event >= 2 {
        thread::sleep(Duration::from_secs(5));
    }
    1
}

/// Sets `stop` on Ctrl+C, window close and sign-out instead of ending at once.
pub fn stop_on_console_events(stop: Arc<AtomicBool>) {
    if STOP.set(stop).is_ok() {
        // SAFETY: the handler only touches the static above.
        unsafe { SetConsoleCtrlHandler(Some(on_console_event), 1) };
    }
}

/// Closes the console window of a program started at sign-in.
pub fn leave_console() {
    // SAFETY: no arguments; fails harmlessly without a console.
    unsafe { FreeConsole() };
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn protection_round_trip() {
        let secret = b"a private key";
        let protected = protect(secret).unwrap();
        assert_ne!(protected, secret);
        assert_eq!(unprotect(&protected).unwrap(), secret);
        assert!(unprotect(b"rubbish").is_err());
    }

    #[test]
    fn a_second_instance_is_noticed() {
        let name = format!("WireLess-test-{}", std::process::id());
        let first = single_instance(&name).unwrap();
        assert!(single_instance(&name).is_none());
        drop(first);
        assert!(single_instance(&name).is_some());
    }

    #[test]
    fn a_running_copy_is_asked_to_stop_and_waited_for() {
        let name = format!("WireLess-test-quit-{}", std::process::id());
        // Nothing runs: done at once, and nothing is left behind.
        let started = Instant::now();
        assert!(ask_to_quit(&name, Duration::from_secs(20)));
        assert!(started.elapsed() < Duration::from_secs(1));
        let listener = listen_for_quit(&name).unwrap();
        assert!(listen_for_quit(&name).is_none());
        let stopped = Arc::new(AtomicBool::new(false));
        let flag = stopped.clone();
        let copy = thread::spawn(move || {
            listener.wait();
            thread::sleep(Duration::from_millis(300));
            flag.store(true, Ordering::SeqCst);
        });
        assert!(ask_to_quit(&name, Duration::from_secs(20)));
        assert!(stopped.load(Ordering::SeqCst), "returned before the other copy had finished");
        copy.join().unwrap();
    }

    #[test]
    fn a_copy_that_does_not_stop_is_given_up_on() {
        let name = format!("WireLess-test-stuck-{}", std::process::id());
        let _listener = listen_for_quit(&name).unwrap();
        assert!(!ask_to_quit(&name, Duration::from_millis(300)));
    }

    #[test]
    fn a_restart_mark_is_seen() {
        let name = format!("WireLess-test-mark-{}", std::process::id());
        assert!(!marked_until_restart(&name));
        mark_until_restart(&name).unwrap();
        assert!(marked_until_restart(&name));
        unmark(&name);
        assert!(!marked_until_restart(&name));
    }

    /// Uses its own value name, never "WireLess", and removes it again.
    #[test]
    fn autostart_is_set_and_removed() {
        struct Cleanup(String);
        impl Drop for Cleanup {
            fn drop(&mut self) {
                let _ = set_autostart(&self.0, None);
            }
        }
        let value = Cleanup(format!("WireLess-test-{}", std::process::id()));
        set_autostart(&value.0, Some("\"C:\\x\\wireless.exe\" run")).unwrap();
        assert_eq!(autostart(&value.0).as_deref(), Some("\"C:\\x\\wireless.exe\" run"));
        set_autostart(&value.0, None).unwrap();
        assert_eq!(autostart(&value.0), None);
        set_autostart(&value.0, None).unwrap();
    }
}
