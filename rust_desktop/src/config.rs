use rand::Rng;
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppConfig {
    pub device_id: String,
    pub device_name: String,
    pub pin_code: String,
    pub http_port: u16,
    pub auto_sync: bool,
    #[serde(default)]
    pub last_phone_ip: Option<String>,
    #[serde(default)]
    pub remote_url: Option<String>,
}

pub fn normalize_remote_url(raw: &str) -> Option<String> {
    let trimmed = raw.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with("https://") || trimmed.starts_with("http://") {
        Some(trimmed.to_string())
    } else {
        Some(format!("https://{}", trimmed))
    }
}

pub fn generate_random_pin() -> String {
    let mut rng = rand::thread_rng();
    let pin: u32 = rng.gen_range(100000..=999999);
    pin.to_string()
}

pub fn get_config_path() -> PathBuf {
    // 优先使用当前可执行文件同目录下的 config.json
    if let Ok(exe_path) = std::env::current_exe() {
        if let Some(parent) = exe_path.parent() {
            let local_cfg = parent.join("config.json");
            return local_cfg;
        }
    }
    // 降级使用当前工作目录
    PathBuf::from("config.json")
}

pub fn load_or_init_config() -> AppConfig {
    let path = get_config_path();
    if path.exists() {
        if let Ok(content) = fs::read_to_string(&path) {
            let clean = content.trim_start_matches('\u{feff}');
            if let Ok(mut cfg) = serde_json::from_str::<AppConfig>(clean) {
                // 校验 PIN 码是否有效（6位数字）
                if cfg.pin_code.len() == 6 && cfg.pin_code.chars().all(|c| c.is_ascii_digit()) {
                    // 更新可能变更的计算机名并规范化公网地址
                    let hostname = std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows 电脑".to_string());
                    cfg.device_name = hostname;
                    cfg.remote_url = cfg.remote_url.as_deref().and_then(normalize_remote_url);
                    return cfg;
                }
            }
        }
    }

    // 文件不存在或校验失败，创建全新配置并持久化
    let mut rng = rand::thread_rng();
    let hostname = std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows 电脑".to_string());
    let pin = generate_random_pin();

    let new_cfg = AppConfig {
        device_id: format!("win_{:04x}", rng.gen::<u16>()),
        device_name: hostname,
        pin_code: pin,
        http_port: 18236,
        auto_sync: true,
        last_phone_ip: None,
        remote_url: None,
    };

    save_config(&new_cfg);
    new_cfg
}

pub fn save_config(config: &AppConfig) {
    let path = get_config_path();
    if let Ok(json) = serde_json::to_string_pretty(config) {
        let _ = fs::write(path, json);
    }
}

pub fn update_persisted_pin(new_pin: &str) {
    let mut cfg = load_or_init_config();
    cfg.pin_code = new_pin.to_string();
    save_config(&cfg);
}

pub fn update_persisted_auto_sync(auto_sync: bool) {
    let mut cfg = load_or_init_config();
    cfg.auto_sync = auto_sync;
    save_config(&cfg);
}

pub fn update_persisted_phone_ip(phone_ip: &str) {
    let ip_clean = phone_ip.trim();
    if ip_clean.is_empty() || ip_clean.starts_with("127.") {
        return;
    }
    let mut cfg = load_or_init_config();
    if cfg.last_phone_ip.as_deref() != Some(ip_clean) {
        cfg.last_phone_ip = Some(ip_clean.to_string());
        save_config(&cfg);
    }
}

