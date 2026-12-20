use rand::Rng;
use serde::{Deserialize, Serialize};
use std::fmt;
use std::fs;
use std::path::PathBuf;

#[derive(Clone, Serialize, Deserialize)]
pub struct AppConfig {
    pub device_id: String,
    pub device_name: String,
    /// 256-bit（32 字节 Base64URL 无填充）高熵主密钥，彻底废除 6 位数字 PIN
    #[serde(default)]
    pub secret_key: String,
    pub http_port: u16,
    pub auto_sync: bool,
    #[serde(default)]
    pub last_phone_ip: Option<String>,
    #[serde(default)]
    pub remote_url: Option<String>,
}

/// 手写 Debug 脱敏 secret_key，避免崩溃日志或调试输出泄露明文主密钥
impl fmt::Debug for AppConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("AppConfig")
            .field("device_id", &self.device_id)
            .field("device_name", &self.device_name)
            .field("secret_key", &"[REDACTED]")
            .field("http_port", &self.http_port)
            .field("auto_sync", &self.auto_sync)
            .field("remote_url", &self.remote_url)
            .finish()
    }
}

/// 强制公网地址必须使用 HTTPS，拒绝明文 http:// 公网降级
pub fn normalize_remote_url(raw: &str) -> Option<String> {
    let trimmed = raw.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        return None;
    }
    let lower = trimmed.to_lowercase();
    if lower.starts_with("http://") {
        return None;
    }
    if lower.starts_with("https://") {
        Some(trimmed.to_string())
    } else {
        Some(format!("https://{}", trimmed))
    }
}

pub fn get_config_path() -> PathBuf {
    if let Ok(exe_path) = std::env::current_exe() {
        if let Some(parent) = exe_path.parent() {
            return parent.join("config.json");
        }
    }
    PathBuf::from("config.json")
}

pub fn load_or_init_config() -> AppConfig {
    let path = get_config_path();
    let hostname = std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows 电脑".to_string());

    if path.exists() {
        if let Ok(content) = fs::read_to_string(&path) {
            let clean = content.trim_start_matches('\u{feff}');
            if let Ok(mut cfg) = serde_json::from_str::<AppConfig>(clean) {
                let mut dirty = false;
                if cfg.device_id.trim().is_empty() {
                    let mut rng = rand::thread_rng();
                    cfg.device_id = format!("win_{:04x}", rng.gen::<u16>());
                    dirty = true;
                }
                if cfg.device_name != hostname {
                    cfg.device_name = hostname;
                    dirty = true;
                }
                if cfg.http_port == 0 {
                    cfg.http_port = 18236;
                    dirty = true;
                }
                let norm_remote = cfg.remote_url.as_deref().and_then(normalize_remote_url);
                if cfg.remote_url != norm_remote {
                    cfg.remote_url = norm_remote;
                    dirty = true;
                }
                if !crate::crypto::is_valid_master_key(&cfg.secret_key) {
                    cfg.secret_key = crate::crypto::generate_master_key();
                    dirty = true;
                }
                if dirty {
                    save_config(&cfg);
                }
                return cfg;
            }
        }
    }

    let mut rng = rand::thread_rng();
    let new_cfg = AppConfig {
        device_id: format!("win_{:04x}", rng.gen::<u16>()),
        device_name: hostname,
        secret_key: crate::crypto::generate_master_key(),
        http_port: 18236,
        auto_sync: true,
        last_phone_ip: None,
        remote_url: None,
    };

    save_config(&new_cfg);
    new_cfg
}

/// 原子写配置文件（先写 .tmp 再替换），防止掉电或强制关机截断 JSON
pub fn save_config(config: &AppConfig) {
    let path = get_config_path();
    let tmp_path = path.with_extension("json.tmp");
    if let Ok(json) = serde_json::to_string_pretty(config) {
        if fs::write(&tmp_path, &json).is_ok() {
            if fs::rename(&tmp_path, &path).is_err() {
                let _ = fs::copy(&tmp_path, &path);
                let _ = fs::remove_file(&tmp_path);
            }
        }
    }
}

pub fn percent_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 2);
    for &b in input.as_bytes() {
        let unreserved = b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~');
        if unreserved {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{:02X}", b));
        }
    }
    out
}

pub fn build_pairing_uri(
    secret_key: &str,
    device_id: &str,
    device_name: &str,
    http_port: u16,
    remote_url: Option<&str>,
    lan_ips: &[String],
) -> String {
    let mut uri = format!(
        "crossclip://pair?v=2&k={}&d={}&n={}&p={}",
        percent_encode(secret_key.trim()),
        percent_encode(device_id.trim()),
        percent_encode(device_name.trim()),
        http_port
    );
    if let Some(remote) = remote_url.and_then(normalize_remote_url) {
        uri.push_str("&r=");
        uri.push_str(&percent_encode(&remote));
    }
    if !lan_ips.is_empty() {
        let joined = lan_ips.iter().take(3).cloned().collect::<Vec<_>>().join(",");
        uri.push_str("&l=");
        uri.push_str(&percent_encode(&joined));
    }
    uri
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn enforces_https_on_remote_url_and_redacts_debug() {
        assert_eq!(normalize_remote_url("http://insecure.example.com"), None);
        assert_eq!(
            normalize_remote_url("clip.example.com/"),
            Some("https://clip.example.com".to_string())
        );

        let cfg = AppConfig {
            device_id: "win_1".to_string(),
            device_name: "PC".to_string(),
            secret_key: crate::crypto::generate_master_key(),
            http_port: 18236,
            auto_sync: true,
            last_phone_ip: None,
            remote_url: None,
        };
        let dbg = format!("{:?}", cfg);
        assert!(dbg.contains("[REDACTED]"));
        assert!(!dbg.contains(&cfg.secret_key));
    }

    #[test]
    fn builds_clean_pairing_uri() {
        let key = crate::crypto::generate_master_key();
        let uri = build_pairing_uri(
            &key,
            "win_demo",
            "我的电脑",
            18236,
            Some("https://clip.example.com/"),
            &["10.0.0.10".to_string(), "192.168.1.100".to_string()],
        );
        assert!(uri.starts_with("crossclip://pair?v=2&k="));
        assert!(uri.contains("&p=18236&r=https%3A%2F%2Fclip.example.com"));
    }
}
