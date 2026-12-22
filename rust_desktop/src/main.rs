#![windows_subsystem = "windows"]

mod clipboard;
mod config;
mod crypto;
mod ip_util;
mod qr_window;
mod server;
mod udp_discovery;

use std::ffi::OsStr;
use std::os::windows::ffi::OsStrExt;
use std::ptr::null_mut;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{sync_channel, SyncSender};
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use windows_sys::Win32::Foundation::*;
use windows_sys::Win32::Graphics::Gdi::*;
use windows_sys::Win32::System::Console::*;
use windows_sys::Win32::System::DataExchange::*;
use windows_sys::Win32::System::Registry::*;
use windows_sys::Win32::System::Threading::*;
use windows_sys::Win32::UI::Shell::*;
use windows_sys::Win32::UI::WindowsAndMessaging::*;

const WM_TRAYICON: u32 = WM_USER + 1;
const WM_CLIPBOARDUPDATE: u32 = 0x031D;
const WM_QUERYENDSESSION: u32 = 0x0011;
const WM_ENDSESSION: u32 = 0x0016;

const ID_TRAY_STATUS: usize = 1001;
const ID_TRAY_IP: usize = 1002;
const ID_TRAY_SHOW_QR: usize = 1003;
const ID_TRAY_COPY_URI: usize = 1004;
const ID_TRAY_REGEN_KEY: usize = 1005;
const ID_TRAY_TOGGLE_AUTO: usize = 1006;
const ID_TRAY_AUTO_START: usize = 1007;
const ID_TRAY_SEND_MANUAL: usize = 1008;
const ID_TRAY_QUIT: usize = 1009;
const ID_TRAY_REMOTE_URL: usize = 1010;
const ID_TRAY_FINGERPRINT: usize = 1011;

unsafe extern "system" fn console_ctrl_handler(ctrl_type: u32) -> BOOL {
    if ctrl_type == CTRL_SHUTDOWN_EVENT || ctrl_type == CTRL_LOGOFF_EVENT {
        if let Ok(guard) = GLOBAL_STATE.try_lock() {
            if let Some(ref state) = *guard {
                state.broadcaster.disconnect_all_and_purge();
            }
        }
        std::process::exit(0);
    }
    0
}

static GLOBAL_STATE: Mutex<Option<AppState>> = Mutex::new(None);
// 独立于 GLOBAL_STATE 的无锁同步原语，避免 WM_CLIPBOARDUPDATE 因 try_lock 失败丢事件
static CLIP_NOTIFY_TX: OnceLock<SyncSender<()>> = OnceLock::new();
static AUTO_SYNC_FLAG: OnceLock<Arc<AtomicBool>> = OnceLock::new();

#[derive(Clone)]
pub struct AppState {
    pub secret_key: Arc<RwLock<String>>,
    pub app_config: Arc<Mutex<config::AppConfig>>,
    pub device_name: String,
    pub device_id: String,
    pub http_port: u16,
    pub remote_url: Option<String>,
    pub auto_sync: Arc<AtomicBool>,
    pub broadcaster: server::Broadcaster,
    pub hwnd: isize,
}

impl AppState {
    pub fn build_pairing_uri(&self) -> String {
        let key = self.secret_key.read().unwrap().clone();
        let lan_ips = ip_util::get_local_lan_ips();
        config::build_pairing_uri(
            &key,
            &self.device_id,
            &self.device_name,
            self.http_port,
            self.remote_url.as_deref(),
            &lan_ips,
        )
    }

    pub fn rotate_secret_key(&self) -> String {
        let new_key = crypto::generate_master_key();
        {
            let mut key_lock = self.secret_key.write().unwrap();
            *key_lock = new_key.clone();
        }
        {
            let mut cfg = self.app_config.lock().unwrap();
            cfg.secret_key = new_key.clone();
            config::save_config(&cfg);
        }
        // 断开旧连接并清空重放缓冲与 Nonce 缓存，强制手机端重新扫码配对
        self.broadcaster.disconnect_all_and_purge();
        let live_ip = ip_util::get_local_lan_ips()
            .first()
            .cloned()
            .unwrap_or_else(|| "未检测到局域网 IP".to_string());
        update_tray_tooltip(
            self.hwnd as HWND,
            &crypto::key_fingerprint(&new_key),
            &live_ip,
            self.http_port,
            self.auto_sync.load(Ordering::SeqCst),
        );
        new_key
    }

    pub fn toggle_auto_sync(&self) -> bool {
        let current = self.auto_sync.load(Ordering::SeqCst);
        let new_val = !current;
        self.auto_sync.store(new_val, Ordering::SeqCst);
        {
            let mut cfg = self.app_config.lock().unwrap();
            cfg.auto_sync = new_val;
            config::save_config(&cfg);
        }
        let key = self.secret_key.read().unwrap().clone();
        let live_ip = ip_util::get_local_lan_ips()
            .first()
            .cloned()
            .unwrap_or_else(|| "未检测到局域网 IP".to_string());
        update_tray_tooltip(
            self.hwnd as HWND,
            &crypto::key_fingerprint(&key),
            &live_ip,
            self.http_port,
            new_val,
        );
        new_val
    }

    pub fn send_manual(&self) {
        let broadcaster = self.broadcaster.clone();
        std::thread::spawn(move || {
            if let Some(txt) = crate::clipboard::get_clipboard_text() {
                let trimmed = txt.trim();
                if !trimmed.is_empty() && !trimmed.starts_with("crossclip://pair?") {
                    broadcaster.broadcast_text(&txt);
                }
            }
        });
    }
}

pub fn build_current_pairing_snapshot() -> Option<(String, String, String, String)> {
    let state = GLOBAL_STATE.lock().unwrap().clone()?;
    let key = state.secret_key.read().unwrap().clone();
    let lan_ips = ip_util::get_local_lan_ips();
    let uri = config::build_pairing_uri(
        &key,
        &state.device_id,
        &state.device_name,
        state.http_port,
        state.remote_url.as_deref(),
        &lan_ips,
    );
    let fp = crypto::key_fingerprint(&key);
    let lan_text = if lan_ips.is_empty() {
        "未检测到局域网 IP".to_string()
    } else {
        format!("{}:{}", lan_ips[0], state.http_port)
    };
    let remote_text = state
        .remote_url
        .clone()
        .unwrap_or_else(|| "未配置（仅局域网）".to_string());
    Some((uri, fp, lan_text, remote_text))
}

pub fn rotate_key_from_ui() {
    if let Some(state) = GLOBAL_STATE.lock().unwrap().clone() {
        state.rotate_secret_key();
    }
}

fn to_wide(s: &str) -> Vec<u16> {
    OsStr::new(s).encode_wide().chain(Some(0)).collect()
}

fn is_auto_start_enabled() -> bool {
    unsafe {
        let subkey = to_wide(r"Software\Microsoft\Windows\CurrentVersion\Run");
        let mut hkey: HKEY = null_mut();
        let res = RegOpenKeyExW(
            HKEY_CURRENT_USER,
            subkey.as_ptr(),
            0,
            KEY_QUERY_VALUE,
            &mut hkey,
        );
        if res != 0 {
            return false;
        }

        let val_name = to_wide("CrossClip");
        let mut val_type: u32 = 0;
        let mut cb_data: u32 = 0;
        let query_res = RegQueryValueExW(
            hkey,
            val_name.as_ptr(),
            null_mut(),
            &mut val_type,
            null_mut(),
            &mut cb_data,
        );
        RegCloseKey(hkey);
        query_res == 0
    }
}

fn set_auto_start(enabled: bool) -> bool {
    unsafe {
        let subkey = to_wide(r"Software\Microsoft\Windows\CurrentVersion\Run");
        let val_name = to_wide("CrossClip");

        if enabled {
            let exe_path = match std::env::current_exe() {
                Ok(p) => p,
                Err(_) => return false,
            };
            let path_str = exe_path.to_string_lossy().to_string();
            let quoted_path = format!("\"{}\"", path_str);
            let wide_val = to_wide(&quoted_path);
            let byte_len = (wide_val.len() * std::mem::size_of::<u16>()) as u32;

            let mut hkey: HKEY = null_mut();
            let res = RegOpenKeyExW(
                HKEY_CURRENT_USER,
                subkey.as_ptr(),
                0,
                KEY_SET_VALUE,
                &mut hkey,
            );
            if res != 0 {
                return false;
            }

            let set_res = RegSetValueExW(
                hkey,
                val_name.as_ptr(),
                0,
                REG_SZ,
                wide_val.as_ptr() as *const u8,
                byte_len,
            );
            RegCloseKey(hkey);
            set_res == 0
        } else {
            let mut hkey: HKEY = null_mut();
            let res = RegOpenKeyExW(
                HKEY_CURRENT_USER,
                subkey.as_ptr(),
                0,
                KEY_SET_VALUE,
                &mut hkey,
            );
            if res != 0 {
                return false;
            }

            let del_res = RegDeleteValueW(hkey, val_name.as_ptr());
            RegCloseKey(hkey);
            del_res == 0 || del_res == 2
        }
    }
}

fn update_tray_tooltip(hwnd: HWND, fingerprint: &str, ip: &str, port: u16, auto_sync: bool) {
    unsafe {
        let mode_str = if auto_sync { "自动互传" } else { "手动模式" };
        let tip: Vec<u16> = OsStr::new(&format!(
            "CrossClip v2 ({})\n局域网: {}:{}\n密钥指纹: {}",
            mode_str, ip, port, fingerprint
        ))
        .encode_wide()
        .chain(Some(0))
        .collect();

        let mut nid: NOTIFYICONDATAW = std::mem::zeroed();
        nid.cbSize = std::mem::size_of::<NOTIFYICONDATAW>() as u32;
        nid.hWnd = hwnd;
        nid.uID = 1;
        nid.uFlags = NIF_TIP;

        let tip_len = tip.len().min(nid.szTip.len() - 1);
        std::ptr::copy_nonoverlapping(tip.as_ptr(), nid.szTip.as_mut_ptr(), tip_len);

        Shell_NotifyIconW(NIM_MODIFY, &nid);
    }
}

unsafe fn create_crossclip_tray_icon() -> HICON {
    let hdc_screen = GetDC(null_mut());
    let hdc_mem = CreateCompatibleDC(hdc_screen);
    let hdc_mask = CreateCompatibleDC(hdc_screen);

    let hbm_color = CreateCompatibleBitmap(hdc_screen, 32, 32);
    let hbm_mask = CreateBitmap(32, 32, 1, 1, null_mut());

    let old_color = SelectObject(hdc_mem, hbm_color);
    let old_mask = SelectObject(hdc_mask, hbm_mask);

    let black_brush = CreateSolidBrush(0x000000);
    let white_brush = CreateSolidBrush(0xFFFFFF);

    let full_rect = RECT {
        left: 0,
        top: 0,
        right: 32,
        bottom: 32,
    };
    FillRect(hdc_mask, &full_rect, white_brush);
    FillRect(hdc_mem, &full_rect, black_brush);

    let clip_brush = CreateSolidBrush(0xC78402);
    let clip_rect = RECT {
        left: 5,
        top: 6,
        right: 27,
        bottom: 30,
    };
    FillRect(hdc_mem, &clip_rect, clip_brush);
    FillRect(hdc_mask, &clip_rect, black_brush);

    let top_clip_brush = CreateSolidBrush(0xE2E8F0);
    let top_clip_rect = RECT {
        left: 10,
        top: 2,
        right: 22,
        bottom: 8,
    };
    FillRect(hdc_mem, &top_clip_rect, top_clip_brush);
    FillRect(hdc_mask, &top_clip_rect, black_brush);

    let line_brush = CreateSolidBrush(0xFFFFFF);
    let line1 = RECT { left: 9, top: 12, right: 23, bottom: 14 };
    let line2 = RECT { left: 9, top: 17, right: 23, bottom: 19 };
    let line3 = RECT { left: 9, top: 22, right: 18, bottom: 24 };
    FillRect(hdc_mem, &line1, line_brush);
    FillRect(hdc_mem, &line2, line_brush);
    FillRect(hdc_mem, &line3, line_brush);

    SelectObject(hdc_mem, old_color);
    SelectObject(hdc_mask, old_mask);
    DeleteDC(hdc_mem);
    DeleteDC(hdc_mask);
    ReleaseDC(null_mut(), hdc_screen);

    DeleteObject(black_brush);
    DeleteObject(white_brush);
    DeleteObject(clip_brush);
    DeleteObject(top_clip_brush);
    DeleteObject(line_brush);

    let icon_info = ICONINFO {
        fIcon: 1,
        xHotspot: 0,
        yHotspot: 0,
        hbmMask: hbm_mask,
        hbmColor: hbm_color,
    };

    let icon = CreateIconIndirect(&icon_info);
    DeleteObject(hbm_color);
    DeleteObject(hbm_mask);
    icon
}

unsafe extern "system" fn wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    match msg {
        WM_CLIPBOARDUPDATE => {
            // 严禁在 Win32 消息泵线程 sleep 或做网络加密，无锁投递给专用剪贴板防抖线程
            if AUTO_SYNC_FLAG
                .get()
                .map_or(false, |flag| flag.load(Ordering::SeqCst))
            {
                if let Some(tx) = CLIP_NOTIFY_TX.get() {
                    let _ = tx.try_send(());
                }
            }
            0
        }
        WM_TRAYICON => {
            let event = lparam as u32;
            if event == WM_LBUTTONDBLCLK {
                qr_window::show_pairing_qr_window();
                return 0;
            }
            if event == WM_RBUTTONUP || event == WM_LBUTTONUP {
                let state_opt = GLOBAL_STATE.lock().unwrap().clone();
                if let Some(state) = state_opt {
                    let mut pt: POINT = std::mem::zeroed();
                    GetCursorPos(&mut pt);

                    let hmenu = CreatePopupMenu();
                    let current_key = state.secret_key.read().unwrap().clone();
                    let fingerprint = crypto::key_fingerprint(&current_key);
                    let is_auto = state.auto_sync.load(Ordering::SeqCst);
                    let active_count = state.broadcaster.active_client_count();

                    let live_ip = ip_util::get_local_lan_ips()
                        .first()
                        .cloned()
                        .unwrap_or_else(|| "未检测到局域网 IP".to_string());

                    update_tray_tooltip(hwnd, &fingerprint, &live_ip, state.http_port, is_auto);

                    let status_text = to_wide(&format!(
                        "🟢 CrossClip v2 运行中 (端口 {} · 在线 {} 台)",
                        state.http_port, active_count
                    ));
                    let ip_text = to_wide(&format!("🌐 局域网 IP: {}", live_ip));
                    let remote_label = match state.remote_url {
                        Some(ref u) => format!("☁️ 公网通道: {} (点击复制)", u),
                        None => "☁️ 公网通道: 未配置".to_string(),
                    };
                    let remote_text = to_wide(&remote_label);
                    let fp_text = to_wide(&format!("🔐 256-bit 密钥指纹: {}", fingerprint));
                    let show_qr_text = to_wide("📱 显示配对二维码（手机扫码直连）");
                    let copy_uri_text = to_wide("📋 复制配对链接（手机一键粘贴）");
                    let regen_text = to_wide("🔄 重置配对密钥（旧设备立即失效）");

                    let toggle_auto_text = to_wide(if is_auto {
                        "✅ 自动互传模式: 已开启 (点击切换)"
                    } else {
                        "⚪ 自动互传模式: 已关闭 (点击切换)"
                    });

                    let is_autostart = is_auto_start_enabled();
                    let autostart_text = to_wide(if is_autostart {
                        "✅ 开机自启动: 已开启 (点击切换)"
                    } else {
                        "⚪ 开机自启动: 已关闭 (点击切换)"
                    });

                    let manual_send_text = to_wide("📤 手动发送当前剪贴板到手机");
                    let quit_text = to_wide("❌ 退出 CrossClip");

                    AppendMenuW(hmenu, MF_STRING | MF_GRAYED, ID_TRAY_STATUS, status_text.as_ptr());
                    AppendMenuW(hmenu, MF_STRING | MF_GRAYED, ID_TRAY_IP, ip_text.as_ptr());
                    if state.remote_url.is_some() {
                        AppendMenuW(hmenu, MF_STRING, ID_TRAY_REMOTE_URL, remote_text.as_ptr());
                    } else {
                        AppendMenuW(hmenu, MF_STRING | MF_GRAYED, ID_TRAY_REMOTE_URL, remote_text.as_ptr());
                    }
                    AppendMenuW(hmenu, MF_STRING | MF_GRAYED, ID_TRAY_FINGERPRINT, fp_text.as_ptr());
                    AppendMenuW(hmenu, MF_SEPARATOR, 0, null_mut());
                    AppendMenuW(hmenu, MF_STRING, ID_TRAY_SHOW_QR, show_qr_text.as_ptr());
                    AppendMenuW(hmenu, MF_STRING, ID_TRAY_COPY_URI, copy_uri_text.as_ptr());
                    AppendMenuW(hmenu, MF_STRING, ID_TRAY_REGEN_KEY, regen_text.as_ptr());
                    AppendMenuW(hmenu, MF_SEPARATOR, 0, null_mut());
                    AppendMenuW(hmenu, MF_STRING, ID_TRAY_TOGGLE_AUTO, toggle_auto_text.as_ptr());
                    AppendMenuW(hmenu, MF_STRING, ID_TRAY_AUTO_START, autostart_text.as_ptr());
                    if !is_auto {
                        AppendMenuW(hmenu, MF_STRING, ID_TRAY_SEND_MANUAL, manual_send_text.as_ptr());
                    }
                    AppendMenuW(hmenu, MF_SEPARATOR, 0, null_mut());
                    AppendMenuW(hmenu, MF_STRING, ID_TRAY_QUIT, quit_text.as_ptr());

                    SetForegroundWindow(hwnd);
                    let cmd = TrackPopupMenu(
                        hmenu,
                        TPM_RETURNCMD | TPM_NONOTIFY,
                        pt.x,
                        pt.y,
                        0,
                        hwnd,
                        null_mut(),
                    );
                    DestroyMenu(hmenu);
                    PostMessageW(hwnd, WM_NULL, 0, 0);

                    if cmd == ID_TRAY_SHOW_QR as i32 {
                        qr_window::show_pairing_qr_window();
                    } else if cmd == ID_TRAY_COPY_URI as i32 {
                        let uri = state.build_pairing_uri();
                        crate::clipboard::set_sensitive_clipboard_text(&uri);
                    } else if cmd == ID_TRAY_REMOTE_URL as i32 {
                        if let Some(ref u) = state.remote_url {
                            crate::clipboard::set_clipboard_text(u);
                        }
                    } else if cmd == ID_TRAY_REGEN_KEY as i32 {
                        state.rotate_secret_key();
                        qr_window::show_pairing_qr_window();
                    } else if cmd == ID_TRAY_TOGGLE_AUTO as i32 {
                        state.toggle_auto_sync();
                    } else if cmd == ID_TRAY_AUTO_START as i32 {
                        let cur = is_auto_start_enabled();
                        set_auto_start(!cur);
                    } else if cmd == ID_TRAY_SEND_MANUAL as i32 {
                        state.send_manual();
                    } else if cmd == ID_TRAY_QUIT as i32 {
                        qr_window::close_if_open();
                        state.broadcaster.disconnect_all_and_purge();
                        PostQuitMessage(0);
                    }
                }
            }
            0
        }
        WM_QUERYENDSESSION => 1,
        WM_ENDSESSION => {
            if wparam != 0 {
                if let Ok(guard) = GLOBAL_STATE.try_lock() {
                    if let Some(ref state) = *guard {
                        state.broadcaster.disconnect_all_and_purge();
                    }
                }
                RemoveClipboardFormatListener(hwnd);
                std::process::exit(0);
            }
            0
        }
        WM_DESTROY => {
            RemoveClipboardFormatListener(hwnd);
            0
        }
        _ => DefWindowProcW(hwnd, msg, wparam, lparam),
    }
}

fn main() {
    std::panic::set_hook(Box::new(|info| {
        let msg = format!("CrossClip 崩溃: {:?}", info);
        let log_path = std::env::current_exe()
            .ok()
            .and_then(|p| p.parent().map(|d| d.join("crossclip_crash.log")))
            .unwrap_or_else(|| std::path::PathBuf::from("crossclip_crash.log"));
        let _ = std::fs::write(log_path, msg);
    }));

    unsafe {
        SetConsoleCtrlHandler(Some(console_ctrl_handler), 1);
    }

    let mutex_name = to_wide("Local\\CrossClipSingleInstanceMutex");
    let _h_single_instance = unsafe {
        let h = CreateMutexW(null_mut(), 1, mutex_name.as_ptr());
        if !h.is_null() && GetLastError() == ERROR_ALREADY_EXISTS {
            std::process::exit(0);
        }
        h
    };

    let cfg = config::load_or_init_config();
    let initial_key = cfg.secret_key.clone();
    let secret_key_arc = Arc::new(RwLock::new(initial_key.clone()));
    let app_config_arc = Arc::new(Mutex::new(cfg.clone()));
    let lan_ips = ip_util::get_local_lan_ips();
    let main_ip = lan_ips
        .first()
        .cloned()
        .unwrap_or_else(|| "未检测到局域网 IP".to_string());
    let auto_sync_arc = Arc::new(AtomicBool::new(cfg.auto_sync));
    let _ = AUTO_SYNC_FLAG.set(auto_sync_arc.clone());

    let broadcaster = server::Broadcaster::new(secret_key_arc.clone(), cfg.device_id.clone());

    // 1. 专用剪贴板事件防抖处理线程（彻底解耦 Win32 消息泵，0 阻塞）
    let (clip_notify_tx, clip_notify_rx) = sync_channel::<()>(1);
    let _ = CLIP_NOTIFY_TX.set(clip_notify_tx);
    {
        let broadcaster_clip = broadcaster.clone();
        let auto_sync_clip = auto_sync_arc.clone();
        std::thread::spawn(move || {
            while clip_notify_rx.recv().is_ok() {
                // 25ms 防抖并合并突发连续事件，同时让复制源应用释放剪贴板句柄
                std::thread::sleep(std::time::Duration::from_millis(25));
                while clip_notify_rx.try_recv().is_ok() {}
                if auto_sync_clip.load(Ordering::SeqCst) {
                    if let Some(text) = crate::clipboard::on_clipboard_updated() {
                        broadcaster_clip.broadcast_text(&text);
                    }
                }
            }
        });
    }

    // 2. 启动 UDP 局域网广播应答服务
    udp_discovery::start_udp_discovery_responder(
        cfg.device_name.clone(),
        cfg.device_id.clone(),
        cfg.http_port,
    );

    // 3. 启动 HTTP/SSE v2 服务
    let on_received = Arc::new(move |_text: String, _sender: String| {});
    server::start_http_server(
        cfg.http_port,
        secret_key_arc.clone(),
        cfg.device_name.clone(),
        cfg.remote_url.clone(),
        broadcaster.clone(),
        on_received,
    );

    // 4. 低频剪贴板兜底线程（15000ms，无锁序列号过滤）
    let auto_sync_for_poll = auto_sync_arc.clone();
    let broadcaster_for_poll = broadcaster.clone();
    std::thread::spawn(move || loop {
        std::thread::sleep(std::time::Duration::from_millis(15000));
        if auto_sync_for_poll.load(Ordering::SeqCst) {
            if let Some(text) = crate::clipboard::poll_clipboard_if_changed() {
                broadcaster_for_poll.broadcast_text(&text);
            }
        }
    });

    // 5. 顶层无父隐藏窗口 + 托盘消息循环（确保无条件接收 WM_QUERYENDSESSION / WM_ENDSESSION）
    unsafe {
        let class_name = to_wide("CrossClipTrayWndMainV2");
        let wnd_class = WNDCLASSEXW {
            cbSize: std::mem::size_of::<WNDCLASSEXW>() as u32,
            style: 0,
            lpfnWndProc: Some(wnd_proc),
            cbClsExtra: 0,
            cbWndExtra: 0,
            hInstance: null_mut(),
            hIcon: null_mut(),
            hCursor: null_mut(),
            hbrBackground: null_mut(),
            lpszMenuName: null_mut(),
            lpszClassName: class_name.as_ptr(),
            hIconSm: null_mut(),
        };
        RegisterClassExW(&wnd_class);

        let hwnd = CreateWindowExW(
            0,
            class_name.as_ptr(),
            class_name.as_ptr(),
            0,
            0,
            0,
            0,
            0,
            null_mut(),
            null_mut(),
            null_mut(),
            null_mut(),
        );

        let state = AppState {
            secret_key: secret_key_arc,
            app_config: app_config_arc,
            device_name: cfg.device_name.clone(),
            device_id: cfg.device_id.clone(),
            http_port: cfg.http_port,
            remote_url: cfg.remote_url.clone(),
            auto_sync: auto_sync_arc,
            broadcaster,
            hwnd: hwnd as isize,
        };
        *GLOBAL_STATE.lock().unwrap() = Some(state);

        AddClipboardFormatListener(hwnd);

        let h_icon = create_crossclip_tray_icon();
        let mut nid: NOTIFYICONDATAW = std::mem::zeroed();
        nid.cbSize = std::mem::size_of::<NOTIFYICONDATAW>() as u32;
        nid.hWnd = hwnd;
        nid.uID = 1;
        nid.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
        nid.uCallbackMessage = WM_TRAYICON;
        nid.hIcon = if !h_icon.is_null() {
            h_icon
        } else {
            LoadIconW(null_mut(), IDI_APPLICATION)
        };

        let mode_str = if cfg.auto_sync { "自动互传" } else { "手动模式" };
        let fp = crypto::key_fingerprint(&initial_key);
        let tip = to_wide(&format!(
            "CrossClip v2 ({})\n局域网: {}:{}\n密钥指纹: {}",
            mode_str, main_ip, cfg.http_port, fp
        ));
        let tip_len = tip.len().min(nid.szTip.len() - 1);
        std::ptr::copy_nonoverlapping(tip.as_ptr(), nid.szTip.as_mut_ptr(), tip_len);

        Shell_NotifyIconW(NIM_ADD, &nid);

        let mut msg: MSG = std::mem::zeroed();
        while GetMessageW(&mut msg, null_mut(), 0, 0) > 0 {
            // 子按钮获焦时按 ESC 也能立即关闭配对二维码弹窗
            if msg.message == WM_KEYDOWN && msg.wParam == 0x1B && qr_window::is_qr_window_open() {
                qr_window::close_if_open();
                continue;
            }
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }

        Shell_NotifyIconW(NIM_DELETE, &nid);
        if !h_icon.is_null() {
            DestroyIcon(h_icon);
        }
    }
}
