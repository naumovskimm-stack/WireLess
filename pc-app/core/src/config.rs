//! `config.json`: who we are, the one paired TV and the settings. Written atomically; the
//! private key is protected with Windows DPAPI. Live device state is never stored.

use std::fs;
use std::io::{self, Write};
use std::net::SocketAddrV4;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

use ring::rand::{SecureRandom, SystemRandom};
use serde::{Deserialize, Serialize};

use crate::{win, wire};

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct StoredIdentity {
    pub device_id: String,
    pub name: String,
    pub certificate: String,
    pub protected_key: String,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct PairedTv {
    pub tv_id: String,
    pub name: String,
    pub cert_sha256: String,
    pub last_address: String,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct Settings {
    pub auto_attach_new: bool,
    pub start_at_login: bool,
    /// Holding Start turns a controller into a mouse. Absent in files from before 1.0.4.
    #[serde(default = "yes")]
    pub mouse_mode: bool,
}

fn yes() -> bool {
    true
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct DeviceSetting {
    pub key: String,
    pub auto_attach: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct Config {
    pub identity: Option<StoredIdentity>,
    pub paired_tv: Option<PairedTv>,
    pub settings: Settings,
    pub devices: Vec<DeviceSetting>,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            identity: None,
            paired_tv: None,
            settings: Settings { auto_attach_new: true, start_at_login: false, mouse_mode: true },
            devices: Vec::new(),
        }
    }
}

impl Config {
    fn valid(&self) -> bool {
        let identity = self.identity.as_ref().is_none_or(|i| {
            wire::from_hex(&i.certificate).is_some_and(|c| !c.is_empty())
                && wire::from_hex(&i.protected_key).is_some_and(|k| !k.is_empty())
        });
        let paired = self.paired_tv.as_ref().is_none_or(|p| {
            wire::hex32(&p.cert_sha256).is_some() && p.last_address.parse::<SocketAddrV4>().is_ok()
        });
        identity && paired
    }
}

/// This PC's certificate and private key, unprotected, in memory.
#[derive(Clone)]
pub struct Identity {
    pub device_id: String,
    pub name: String,
    pub certificate: Vec<u8>,
    pub key: Vec<u8>,
}

#[derive(Debug)]
pub enum ConfigError {
    /// The file could not be understood; it was renamed to this path.
    Damaged(PathBuf),
    Io(io::Error),
    Key(String),
}

impl std::fmt::Display for ConfigError {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        match self {
            ConfigError::Damaged(path) => write!(
                f,
                "the settings file was damaged and was renamed to {}. Nothing is paired now; run `wireless pair`",
                path.display()
            ),
            ConfigError::Io(e) => write!(f, "the settings file could not be read or written: {e}"),
            ConfigError::Key(e) => write!(f, "this PC's key could not be created: {e}"),
        }
    }
}

impl From<io::Error> for ConfigError {
    fn from(e: io::Error) -> Self {
        ConfigError::Io(e)
    }
}

pub struct Store {
    dir: PathBuf,
    lock: Mutex<()>,
}

impl Store {
    pub fn new(dir: impl Into<PathBuf>) -> Store {
        Store { dir: dir.into(), lock: Mutex::new(()) }
    }

    pub fn dir(&self) -> &Path {
        &self.dir
    }

    fn file(&self) -> PathBuf {
        self.dir.join("config.json")
    }

    /// Files set aside as damaged, so that the report is not lost after the first run.
    pub fn damaged_copies(&self) -> Vec<PathBuf> {
        let Ok(entries) = fs::read_dir(&self.dir) else { return Vec::new() };
        entries
            .flatten()
            .filter(|e| e.file_name().to_string_lossy().starts_with("config.damaged-"))
            .map(|e| e.path())
            .collect()
    }

    pub fn load(&self) -> Result<Config, ConfigError> {
        let _guard = self.lock.lock().unwrap_or_else(|e| e.into_inner());
        self.read()
    }

    /// Reads, changes and writes the file as one step within this process.
    pub fn update<R>(&self, change: impl FnOnce(&mut Config) -> R) -> Result<R, ConfigError> {
        let _guard = self.lock.lock().unwrap_or_else(|e| e.into_inner());
        let mut config = self.read()?;
        let before = config.clone();
        let result = change(&mut config);
        if config != before {
            self.write(&config)?;
        }
        Ok(result)
    }

    fn read(&self) -> Result<Config, ConfigError> {
        let bytes = match fs::read(self.file()) {
            Ok(bytes) => bytes,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Config::default()),
            Err(e) => return Err(e.into()),
        };
        match serde_json::from_slice::<Config>(&bytes) {
            Ok(config) if config.valid() => Ok(config),
            _ => Err(self.set_aside()?),
        }
    }

    fn set_aside(&self) -> Result<ConfigError, ConfigError> {
        let time = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0);
        let path = self.dir.join(format!("config.damaged-{time}.json"));
        fs::rename(self.file(), &path)?;
        Ok(ConfigError::Damaged(path))
    }

    fn write(&self, config: &Config) -> Result<(), ConfigError> {
        fs::create_dir_all(&self.dir)?;
        let temporary = self.dir.join(format!("config.{}.tmp", std::process::id()));
        let text = serde_json::to_vec_pretty(config).map_err(io::Error::from)?;
        let mut file = fs::File::create(&temporary)?;
        file.write_all(&text)?;
        file.sync_all()?;
        drop(file);
        // Replaces the old file in one step on NTFS.
        fs::rename(&temporary, self.file())?;
        Ok(())
    }

    /// This PC's identity, created on first use.
    pub fn identity(&self) -> Result<Identity, ConfigError> {
        let _guard = self.lock.lock().unwrap_or_else(|e| e.into_inner());
        let mut config = self.read()?;
        if let Some(stored) = &config.identity {
            let certificate = wire::from_hex(&stored.certificate);
            let key = wire::from_hex(&stored.protected_key).and_then(|k| win::unprotect(&k).ok());
            return match (certificate, key) {
                (Some(certificate), Some(key)) => Ok(Identity {
                    device_id: stored.device_id.clone(),
                    name: stored.name.clone(),
                    certificate,
                    key,
                }),
                // The key cannot be opened, for example in a file copied from another account.
                _ => Err(self.set_aside()?),
            };
        }
        let failed = |e: rcgen::Error| ConfigError::Key(e.to_string());
        let pair = rcgen::KeyPair::generate_for(&rcgen::PKCS_ECDSA_P256_SHA256).map_err(failed)?;
        let mut params = rcgen::CertificateParams::new(Vec::<String>::new()).map_err(failed)?;
        params.distinguished_name.push(rcgen::DnType::CommonName, "WireLess PC");
        let certificate = params.self_signed(&pair).map_err(failed)?.der().to_vec();
        let mut id = [0; 16];
        SystemRandom::new().fill(&mut id).map_err(|_| ConfigError::Key("no random numbers".into()))?;
        let identity = Identity {
            device_id: wire::to_hex(&id),
            name: win::computer_name(),
            certificate,
            key: pair.serialize_der(),
        };
        config.identity = Some(StoredIdentity {
            device_id: identity.device_id.clone(),
            name: identity.name.clone(),
            certificate: wire::to_hex(&identity.certificate),
            protected_key: wire::to_hex(&win::protect(&identity.key)?),
        });
        self.write(&config)?;
        Ok(identity)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temporary(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("wireless-test-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        dir
    }

    #[test]
    fn identity_is_kept_and_its_key_is_not_stored_in_the_clear() {
        let dir = temporary("identity");
        let first = Store::new(&dir).identity().unwrap();
        let again = Store::new(&dir).identity().unwrap();
        assert_eq!(first.certificate, again.certificate);
        assert_eq!(first.key, again.key);
        let text = fs::read_to_string(dir.join("config.json")).unwrap();
        assert!(!text.contains(&wire::to_hex(&first.key)));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn a_file_from_before_the_mouse_mode_still_loads() {
        let dir = temporary("older");
        fs::create_dir_all(&dir).unwrap();
        let old = r#"{"identity":null,"paired_tv":null,"settings":{"auto_attach_new":false,"start_at_login":true},"devices":[]}"#;
        fs::write(dir.join("config.json"), old).unwrap();
        let settings = Store::new(&dir).load().unwrap().settings;
        assert!(settings.mouse_mode && settings.start_at_login && !settings.auto_attach_new);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn damage_is_reported_and_the_file_is_kept_aside() {
        let good_pin = "0".repeat(64);
        for bad in [
            "not json".to_string(),
            "{}".to_string(),
            r#"{"identity":null,"paired_tv":{"tv_id":"a","name":"b","cert_sha256":"12","last_address":"1.2.3.4:5"},"settings":{"auto_attach_new":true,"start_at_login":false},"devices":[]}"#.to_string(),
            format!(r#"{{"identity":null,"paired_tv":{{"tv_id":"a","name":"b","cert_sha256":"{good_pin}","last_address":"nonsense"}},"settings":{{"auto_attach_new":true,"start_at_login":false}},"devices":[]}}"#),
        ] {
            let dir = temporary("damaged");
            fs::create_dir_all(&dir).unwrap();
            fs::write(dir.join("config.json"), &bad).unwrap();
            let store = Store::new(&dir);
            let Err(ConfigError::Damaged(path)) = store.load() else { panic!("accepted {bad}") };
            assert_eq!(fs::read_to_string(path).unwrap(), bad);
            assert_eq!(store.damaged_copies().len(), 1);
            assert!(store.load().unwrap().paired_tv.is_none());
            fs::remove_dir_all(dir).unwrap();
        }
    }

    #[test]
    fn a_key_that_cannot_be_opened_counts_as_damage() {
        let dir = temporary("key");
        let store = Store::new(&dir);
        store.identity().unwrap();
        store.update(|c| c.identity.as_mut().unwrap().protected_key = "00112233".into()).unwrap();
        assert!(matches!(store.identity(), Err(ConfigError::Damaged(_))));
        fs::remove_dir_all(dir).unwrap();
    }
}
