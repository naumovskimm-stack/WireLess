//! Finds TVs with Windows' own DNS-SD, which needs no firewall prompt. Only a hint:
//! identity always comes from the certificate, and a typed address works without it.

use std::collections::HashMap;
use std::ffi::c_void;
use std::net::{Ipv4Addr, SocketAddrV4};
use std::ptr::null_mut;
use std::sync::{Condvar, Mutex};
use std::time::{Duration, Instant};

use windows_sys::Win32::NetworkManagement::Dns::{
    DnsFree, DnsFreeRecordList, DnsServiceBrowse, DnsServiceBrowseCancel, DnsServiceFreeInstance, DnsServiceResolve,
    DnsServiceResolveCancel, DNS_RECORDW, DNS_SERVICE_BROWSE_REQUEST, DNS_SERVICE_BROWSE_REQUEST_0,
    DNS_SERVICE_CANCEL, DNS_SERVICE_INSTANCE, DNS_SERVICE_RESOLVE_REQUEST, DNS_TYPE_PTR,
};

use crate::win::wide;
use crate::wire::clean;

pub const SERVICE: &str = "_wireless-usb._tcp.local";
/// DNS_REQUEST_PENDING: the request was started.
const PENDING: i32 = 9506;
const VERSION1: u32 = 1;

#[derive(Clone, Debug, PartialEq)]
pub struct Found {
    pub name: String,
    /// The TXT `id`.
    pub id: String,
    pub address: SocketAddrV4,
}

// Callbacks arrive on Windows' threads, possibly after a request was cancelled, so they
// write here and never into a caller's memory.
static NAMES: Mutex<Vec<String>> = Mutex::new(Vec::new());
static RESOLVED: Mutex<Option<HashMap<usize, Option<Found>>>> = Mutex::new(None);
static ARRIVED: Condvar = Condvar::new();
static ONE_AT_A_TIME: Mutex<usize> = Mutex::new(0);

/// A terminated UTF-16 string from Windows, at most 512 units.
unsafe fn string(text: *const u16) -> String {
    if text.is_null() {
        return String::new();
    }
    // SAFETY: the caller passes a terminated string; reading stops at its end.
    let length = (0..512).take_while(|&i| unsafe { *text.add(i) } != 0).count();
    String::from_utf16_lossy(unsafe { std::slice::from_raw_parts(text, length) })
}

unsafe extern "system" fn on_browse(_status: u32, _context: *const c_void, records: *const DNS_RECORDW) {
    if records.is_null() {
        return;
    }
    let mut record = records;
    let mut names = NAMES.lock().unwrap_or_else(|e| e.into_inner());
    // SAFETY: Windows passes a linked list that is ours to read and then free.
    unsafe {
        while !record.is_null() {
            if (*record).wType == DNS_TYPE_PTR {
                let name = string((*record).Data.PTR.pNameHost);
                if !name.is_empty() && !names.contains(&name) && names.len() < 32 {
                    names.push(name);
                }
            }
            record = (*record).pNext;
        }
        DnsFree(records.cast(), DnsFreeRecordList);
    }
}

unsafe extern "system" fn on_resolve(_status: u32, context: *const c_void, instance: *const DNS_SERVICE_INSTANCE) {
    let mut found = None;
    if !instance.is_null() {
        // SAFETY: a valid instance from Windows, read and then freed once.
        unsafe {
            let i = &*instance;
            if !i.ip4Address.is_null() && i.wPort != 0 {
                // The address bytes are in network order in memory.
                let address = Ipv4Addr::from((*i.ip4Address).to_ne_bytes());
                let mut txt = HashMap::new();
                for n in 0..(i.dwPropertyCount as usize).min(32) {
                    if !i.keys.is_null() && !i.values.is_null() {
                        txt.insert(string(*i.keys.add(n)), clean(&string(*i.values.add(n))));
                    }
                }
                let instance_name = string(i.pszInstanceName);
                found = Some(Found {
                    name: txt.remove("name").unwrap_or_else(|| {
                        clean(instance_name.split('.').next().unwrap_or_default())
                    }),
                    id: txt.remove("id").unwrap_or_default(),
                    address: SocketAddrV4::new(address, i.wPort),
                });
            }
            DnsServiceFreeInstance(instance);
        }
    }
    if let Some(slots) = RESOLVED.lock().unwrap_or_else(|e| e.into_inner()).as_mut()
        && let Some(slot) = slots.get_mut(&(context as usize))
    {
        *slot = found;
        ARRIVED.notify_all();
    }
}

/// Browses for `service` (normally [`SERVICE`]) for `time`, then resolves what answered.
pub fn discover(service: &str, time: Duration) -> Vec<Found> {
    let mut counter = ONE_AT_A_TIME.lock().unwrap_or_else(|e| e.into_inner());
    NAMES.lock().unwrap_or_else(|e| e.into_inner()).clear();
    let query = wide(service);
    let request = DNS_SERVICE_BROWSE_REQUEST {
        Version: VERSION1,
        InterfaceIndex: 0,
        QueryName: query.as_ptr(),
        Anonymous: DNS_SERVICE_BROWSE_REQUEST_0 { pBrowseCallback: Some(on_browse) },
        pQueryContext: null_mut(),
    };
    let mut cancel = DNS_SERVICE_CANCEL { reserved: null_mut() };
    // SAFETY: the request, its name and the cancel handle live until the cancel below.
    if unsafe { DnsServiceBrowse(&request, &mut cancel) } != PENDING {
        return Vec::new();
    }
    std::thread::sleep(time);
    // SAFETY: the handle from the successful call above.
    unsafe { DnsServiceBrowseCancel(&cancel) };

    let names = NAMES.lock().unwrap_or_else(|e| e.into_inner()).clone();
    let mut found: Vec<Found> = Vec::new();
    for name in names {
        *counter += 1;
        if let Some(one) = resolve(&name, *counter)
            && !found.contains(&one)
        {
            found.push(one);
        }
    }
    found
}

fn resolve(name: &str, slot: usize) -> Option<Found> {
    let mut query = wide(name);
    let request = DNS_SERVICE_RESOLVE_REQUEST {
        Version: VERSION1,
        InterfaceIndex: 0,
        QueryName: query.as_mut_ptr(),
        pResolveCompletionCallback: Some(on_resolve),
        // A number, not a pointer: a late callback finds no slot and does nothing.
        pQueryContext: slot as *mut c_void,
    };
    let mut cancel = DNS_SERVICE_CANCEL { reserved: null_mut() };
    RESOLVED.lock().unwrap_or_else(|e| e.into_inner()).get_or_insert_default().insert(slot, None);
    // SAFETY: the request, its name and the cancel handle live until the end of this function.
    let started = unsafe { DnsServiceResolve(&request, &mut cancel) } == PENDING;
    let deadline = Instant::now() + Duration::from_secs(3);
    let mut slots = RESOLVED.lock().unwrap_or_else(|e| e.into_inner());
    while started && slots.as_ref().and_then(|s| s.get(&slot)).is_some_and(Option::is_none) {
        let left = deadline.saturating_duration_since(Instant::now());
        if left.is_zero() {
            break;
        }
        slots = ARRIVED.wait_timeout(slots, left).unwrap_or_else(|e| e.into_inner()).0;
    }
    let found = slots.as_mut().and_then(|s| s.remove(&slot)).flatten();
    drop(slots);
    if started && found.is_none() {
        // SAFETY: the handle of a request that has not completed.
        unsafe { DnsServiceResolveCancel(&cancel) };
    }
    found
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Needs a network: `cargo test -- --ignored --nocapture`. Set WIRELESS_BROWSE to another
    /// service type to check the Windows calls against a device that is on.
    #[test]
    #[ignore]
    fn browse_the_network() {
        let service = std::env::var("WIRELESS_BROWSE").unwrap_or_else(|_| SERVICE.into());
        let found = discover(&service, Duration::from_secs(4));
        println!("{service}: {} found", found.len());
        for one in &found {
            println!("  {} id={:?} at {}", one.name, one.id, one.address);
        }
    }
}
