//! The PC side of WireLess: pairing, the control connection and the USB/IP driver.

pub mod attach;
pub mod config;
pub mod discovery;
pub mod driver;
pub mod link;
pub mod mouse;
pub mod pairing;
pub mod session;
pub mod state;
pub mod update;
pub mod win;
pub mod wire;

use std::sync::Arc;

/// Where status lines go. Never pass USB data, keys or full serial numbers to it.
pub type Log = Arc<dyn Fn(&str) + Send + Sync>;
