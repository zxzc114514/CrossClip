use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc::{channel, Sender};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tiny_http::{Header, Method, Request, Response, Server, StatusCode};

const MAX_BODY_BYTES: u64 = 2 * 1024 * 1024;
const MAX_ACTIVE_SSE_CLIENTS: usize = 16;
const RATE_LIMIT_MAX_FAILS: u32 = 5;
const RATE_LIMIT_LOCK_SECS: u64 = 300;
const RATE_LIMIT_TTL_SECS: u64 = 600;
const RATE_LIMIT_MAX_ENTRIES: usize = 4096;
const RATE_LIMIT_MAX_IN_FLIGHT_PER_IP: u32 = 4;

struct FailRecord {
    fail_count: u32,
    in_flight: u32,
    locked_until: Option<Instant>,
    last_seen: Instant,
}

#[derive(Clone)]
struct AuthRateLimiter {
    records: Arc<Mutex<HashMap<String, FailRecord>>>,
}

enum RateLimitCheck {
    Locked(u64),
    TooManyConcurrent,
}

struct AuthAttemptGuard {
    limiter: AuthRateLimiter,
    ip: String,
    finished: bool,
}

impl AuthAttemptGuard {
    fn mark_success(mut self) {
        self.finished = true;
        self.limiter.finish_success(&self.ip);
    }

    fn mark_failure(mut self) -> Option<u64> {
        self.finished = true;
        self.limiter.finish_failure(&self.ip)
    }

    fn release_neutral(mut self) {
        self.finished = true;
        self.limiter.release_in_flight(&self.ip);
    }
}

impl Drop for AuthAttemptGuard {
    fn drop(&mut self) {
        if !self.finished {
            self.limiter.release_in_flight(&self.ip);
        }
    }
}

impl AuthRateLimiter {
    fn new() -> Self {
        Self {
            records: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    fn evict_if_needed(map: &mut HashMap<String, FailRecord>, now: Instant) {
        if map.len() <= 256 {
            return;
        }
        map.retain(|_, v| {
            let locked = v.locked_until.map(|u| u > now).unwrap_or(false);
            v.in_flight > 0 || locked || now.duration_since(v.last_seen).as_secs() < RATE_LIMIT_TTL_SECS
        });
        while map.len() >= RATE_LIMIT_MAX_ENTRIES {
            let oldest_key = map
                .iter()
                .filter(|(_, v)| v.in_flight == 0)
                .min_by_key(|(_, v)| v.last_seen)
                .map(|(k, _)| k.clone());
            match oldest_key {
                Some(k) => {
                    map.remove(&k);
                }
                None => break,
            }
        }
    }

    fn check_locked_only(&self, ip: &str) -> Option<u64> {
        let now = Instant::now();
        let mut map = self.records.lock().unwrap();
        if let Some(rec) = map.get_mut(ip) {
            if let Some(until) = rec.locked_until {
                if until > now {
                    return Some(until.duration_since(now).as_secs().max(1));
                }
                rec.locked_until = None;
                rec.fail_count = 0;
            }
        }
        None
    }

    /// 原子检查锁定并占位并发认证槽位，彻底阻断并发 TOCTOU 放大爆破
    fn begin_attempt(&self, ip: &str) -> Result<AuthAttemptGuard, RateLimitCheck> {
        let now = Instant::now();
        let mut map = self.records.lock().unwrap();
        Self::evict_if_needed(&mut map, now);
        let rec = map.entry(ip.to_string()).or_insert(FailRecord {
            fail_count: 0,
            in_flight: 0,
            locked_until: None,
            last_seen: now,
        });
        rec.last_seen = now;
        if let Some(until) = rec.locked_until {
            if until > now {
                return Err(RateLimitCheck::Locked(until.duration_since(now).as_secs().max(1)));
            }
            rec.locked_until = None;
            rec.fail_count = 0;
        }
        if rec.in_flight >= RATE_LIMIT_MAX_IN_FLIGHT_PER_IP
            || rec.fail_count.saturating_add(rec.in_flight) >= RATE_LIMIT_MAX_FAILS
        {
            return Err(RateLimitCheck::TooManyConcurrent);
        }
        rec.in_flight = rec.in_flight.saturating_add(1);
        Ok(AuthAttemptGuard {
            limiter: self.clone(),
            ip: ip.to_string(),
            finished: false,
        })
    }

    fn finish_failure(&self, ip: &str) -> Option<u64> {
        let now = Instant::now();
        let mut map = self.records.lock().unwrap();
        let rec = map.entry(ip.to_string()).or_insert(FailRecord {
            fail_count: 0,
            in_flight: 0,
            locked_until: None,
            last_seen: now,
        });
        rec.last_seen = now;
        rec.in_flight = rec.in_flight.saturating_sub(1);
        rec.fail_count = rec.fail_count.saturating_add(1);
        if rec.fail_count >= RATE_LIMIT_MAX_FAILS {
            rec.locked_until = Some(now + Duration::from_secs(RATE_LIMIT_LOCK_SECS));
            return Some(RATE_LIMIT_LOCK_SECS);
        }
        None
    }

    fn finish_success(&self, ip: &str) {
        let mut map = self.records.lock().unwrap();
        if let Some(rec) = map.get_mut(ip) {
            rec.in_flight = rec.in_flight.saturating_sub(1);
            rec.fail_count = 0;
            rec.locked_until = None;
            if rec.in_flight == 0 {
                map.remove(ip);
            }
        }
    }

    fn release_in_flight(&self, ip: &str) {
        let mut map = self.records.lock().unwrap();
        if let Some(rec) = map.get_mut(ip) {
            rec.in_flight = rec.in_flight.saturating_sub(1);
            if rec.in_flight == 0 && rec.fail_count == 0 && rec.locked_until.is_none() {
                map.remove(ip);
            }
        }
    }
}

enum BodyReadError {
    TooLarge,
    IoOrEncoding,
}

fn read_limited_body(request: &mut Request) -> Result<String, BodyReadError> {
    if let Some(len) = request.body_length() {
        if (len as u64) > MAX_BODY_BYTES {
            return Err(BodyReadError::TooLarge);
        }
    }
    let mut buf = Vec::new();
    let mut limited = request.as_reader().take(MAX_BODY_BYTES + 1);
    if limited.read_to_end(&mut buf).is_err() {
        return Err(BodyReadError::IoOrEncoding);
    }
    if (buf.len() as u64) > MAX_BODY_BYTES {
        return Err(BodyReadError::TooLarge);
    }
    String::from_utf8(buf).map_err(|_| BodyReadError::IoOrEncoding)
}

/// 提取真实客户端 IP，并标识是否来自本地 Cloudflare Tunnel 反向代理（仅回环连接信任 CF-Connecting-IP）
fn extract_client_info(request: &Request) -> (String, bool) {
    let remote_addr = match request.remote_addr() {
        Some(a) => a,
        None => return ("unknown".to_string(), false),
    };
    let remote_ip = remote_addr.ip().to_string();
    if remote_addr.ip().is_loopback() {
        for header in request.headers() {
            if header.field.equiv("CF-Connecting-IP") {
                let val = header.value.as_str().trim();
                if !val.is_empty() {
                    return (val.to_string(), true);
                }
            }
        }
    }
    (remote_ip, false)
}

fn respond_rate_limited(request: Request, retry_after: u64, cors_header: Header, content_type: Header) {
    let retry_header = Header::from_bytes(&b"Retry-After"[..], retry_after.to_string().as_bytes()).unwrap();
    let body = format!(
        r#"{{"status":"error","message":"rate_limited","retry_after":{}}}"#,
        retry_after
    );
    let resp = Response::from_string(body)
        .with_status_code(StatusCode(429))
        .with_header(cors_header)
        .with_header(content_type)
        .with_header(retry_header);
    let _ = request.respond(resp);
}

fn respond_payload_too_large(request: Request, cors_header: Header, content_type: Header) {
    let resp = Response::from_string(r#"{"status":"error","message":"payload_too_large"}"#)
        .with_status_code(StatusCode(413))
        .with_header(cors_header)
        .with_header(content_type);
    let _ = request.respond(resp);
}

struct SseSlotGuard {
    counter: Arc<AtomicUsize>,
}

impl Drop for SseSlotGuard {
    fn drop(&mut self) {
        self.counter.fetch_sub(1, Ordering::SeqCst);
    }
}

struct WorkerPool {
    sender: Sender<Box<dyn FnOnce() + Send + 'static>>,
}

impl WorkerPool {
    fn new(size: usize) -> Self {
        let (tx, rx) = channel::<Box<dyn FnOnce() + Send + 'static>>();
        let rx = Arc::new(Mutex::new(rx));
        for _ in 0..size {
            let rx = rx.clone();
            std::thread::spawn(move || {
                while let Ok(job) = {
                    let lock = rx.lock().unwrap();
                    lock.recv()
                } {
                    job();
                }
            });
        }
        Self { sender: tx }
    }

    fn execute<F>(&self, f: F)
    where
        F: FnOnce() + Send + 'static,
    {
        let _ = self.sender.send(Box::new(f));
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct ClientPeer {
    pub ip: String,
    pub port: u16,
    pub device_id: String,
    pub device_name: String,
    pub last_seen: u64,
}

#[derive(Deserialize)]
struct AuthRequest {
    auth_cipher: Option<String>,
}

#[derive(Deserialize)]
struct AuthChallengePayload {
    timestamp: u64,
    device_id: Option<String>,
    device_name: Option<String>,
    client_port: Option<u16>,
}

#[derive(Deserialize)]
struct SyncRequest {
    encrypted: String,
    hash: String,
    sender_id: Option<String>,
}

/// 统一验证 AES-256-GCM 密文挑战令牌（带 5 分钟防重放时间窗校验）
fn verify_auth_cipher(cipher_b64: &str, current_pin: &str) -> Option<AuthChallengePayload> {
    if cipher_b64.trim().is_empty() || current_pin.trim().is_empty() {
        return None;
    }
    let decrypted = crate::crypto::decrypt(cipher_b64.trim(), current_pin.trim()).ok()?;
    let payload: AuthChallengePayload = serde_json::from_str(&decrypted).ok()?;
    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64;
    if now_ms.abs_diff(payload.timestamp) <= 300_000 {
        Some(payload)
    } else {
        None
    }
}

fn extract_auth_cipher_from_request(request: &Request) -> Option<String> {
    for header in request.headers() {
        if header.field.equiv("X-Auth-Cipher") {
            let val = header.value.as_str().trim();
            if !val.is_empty() {
                return Some(val.to_string());
            }
        }
    }
    None
}

#[derive(Serialize)]
struct StatusResponse {
    status: String,
    auth: Option<bool>,
    device_name: Option<String>,
    device_id: Option<String>,
    message: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    remote_url: Option<String>,
}

#[derive(Clone)]
pub struct Broadcaster {
    clients: Arc<Mutex<Vec<Sender<String>>>>,
    peers: Arc<RwLock<Vec<ClientPeer>>>,
    pin_code: Arc<RwLock<String>>,
    device_id: String,
}

impl Broadcaster {
    pub fn device_id(&self) -> &str {
        &self.device_id
    }

    pub fn has_active_clients(&self) -> bool {
        let mut clients = self.clients.lock().unwrap();
        clients.retain(|client| client.send(": keepalive\n\n".to_string()).is_ok());
        !clients.is_empty()
    }

    pub fn active_client_count(&self) -> usize {
        let clients = self.clients.lock().unwrap();
        clients.len()
    }

    pub fn new(pin_code: Arc<RwLock<String>>, device_id: String) -> Self {
        let broadcaster = Self {
            clients: Arc::new(Mutex::new(Vec::new())),
            peers: Arc::new(RwLock::new(Vec::new())),
            pin_code,
            device_id,
        };

        let peers_clone = broadcaster.peers.clone();
        let clients_clone = broadcaster.clients.clone();
        std::thread::spawn(move || loop {
            // 每 15 秒下发一次 SSE 保活帧，配合手机端 25 秒读超时实现快速断线感知
            std::thread::sleep(Duration::from_secs(15));
            let now = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default()
                .as_secs();

            {
                let mut peers = peers_clone.write().unwrap();
                peers.retain(|p| now.saturating_sub(p.last_seen) < 600);
            }
            {
                let mut clients = clients_clone.lock().unwrap();
                clients.retain(|client| client.send(": keepalive\n\n".to_string()).is_ok());
            }
        });

        broadcaster
    }

    pub fn register_peer(&self, ip: String, port: u16, device_id: String, device_name: String, is_proxied: bool) {
        if is_proxied {
            return;
        }
        if !ip.starts_with("127.") {
            crate::config::update_persisted_phone_ip(&ip);
        }
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();
        let mut peers = self.peers.write().unwrap();
        if let Some(existing) = peers.iter_mut().find(|p| p.ip == ip) {
            existing.last_seen = now;
            existing.port = port;
            if !device_id.is_empty() {
                existing.device_id = device_id;
            }
            if !device_name.is_empty() {
                existing.device_name = device_name;
            }
        } else {
            peers.push(ClientPeer {
                ip,
                port,
                device_id,
                device_name,
                last_seen: now,
            });
        }
    }

    pub fn broadcast_text(&self, text: &str) {
        if text.trim().is_empty() {
            return;
        }
        let current_pin = self.pin_code.read().unwrap().clone();
        if let Ok(encrypted) = crate::crypto::encrypt(text, &current_pin) {
            let hash = crate::crypto::compute_hash(text);
            let now_ms = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default()
                .as_millis() as u64;

            let payload = serde_json::json!({
                "type": "CLIP_SYNC",
                "encrypted": encrypted,
                "hash": hash,
                "sender_id": self.device_id,
                "timestamp": now_ms
            })
            .to_string();

            // 1. 毫秒级优先推送到所有活跃的 SSE 长连接（手机端直达通道）
            let msg = format!("data: {}\n\n", payload);
            {
                let mut clients = self.clients.lock().unwrap();
                clients.retain(|client| client.send(msg.clone()).is_ok());
            }

            // 2. 异步向局域网已鉴权的对等节点做 HTTP POST 兜底通知
            let peers: Vec<ClientPeer> = self.peers.read().unwrap().clone();
            if !peers.is_empty() {
                std::thread::spawn(move || {
                    for peer in peers {
                        let ip = peer.ip.clone();
                        let port = peer.port;
                        let payload_clone = payload.clone();
                        let _ = send_raw_http_post(&ip, port, "/sync", &payload_clone);
                    }
                });
            }
        }
    }

    pub fn disconnect_all(&self) {
        let mut clients = self.clients.lock().unwrap();
        clients.clear();
        let mut peers = self.peers.write().unwrap();
        peers.clear();
    }
}

fn send_raw_http_post(ip: &str, port: u16, path: &str, json_body: &str) -> bool {
    let addr_str = format!("{}:{}", ip, port);
    let socket_addr: SocketAddr = match addr_str.parse() {
        Ok(addr) => addr,
        Err(_) => return false,
    };

    if let Ok(mut stream) = TcpStream::connect_timeout(&socket_addr, Duration::from_millis(1200)) {
        let _ = stream.set_write_timeout(Some(Duration::from_millis(1200)));
        let _ = stream.set_read_timeout(Some(Duration::from_millis(1200)));
        let body_bytes = json_body.as_bytes();
        let request = format!(
            "POST {} HTTP/1.1\r\nHost: {}:{}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
            path, ip, port, body_bytes.len()
        );
        if stream.write_all(request.as_bytes()).is_ok() && stream.write_all(body_bytes).is_ok() {
            let _ = stream.flush();
            let mut buf = [0u8; 128];
            let _ = stream.read(&mut buf);
            return true;
        }
    }
    false
}

fn start_phone_wake_daemon(http_port: u16, device_id: String, device_name: String, broadcaster: Broadcaster) {
    std::thread::spawn(move || {
        // 开机初始密集唤醒阶段：前 15 秒每 3 秒单播一次，迅速叫醒手机
        for _ in 0..5 {
            send_wakeup_to_saved_phone(http_port, &device_id, &device_name);
            std::thread::sleep(Duration::from_secs(3));
        }

        // 动态自适应阶段：若当前无活跃 SSE 连接（如手机刚离开局域网或正返回局域网），每 8 秒探测唤醒一次；
        // 若手机已稳定连接，则每 45 秒低频探测一次
        loop {
            let sleep_secs = if broadcaster.has_active_clients() { 45 } else { 8 };
            std::thread::sleep(Duration::from_secs(sleep_secs));
            if !broadcaster.has_active_clients() {
                send_wakeup_to_saved_phone(http_port, &device_id, &device_name);
            }
        }
    });
}

fn send_wakeup_to_saved_phone(http_port: u16, device_id: &str, device_name: &str) {
    let cfg = crate::config::load_or_init_config();
    if let Some(ref phone_ip) = cfg.last_phone_ip {
        if !phone_ip.is_empty() && !phone_ip.starts_with("127.") {
            let lan_ips = crate::ip_util::get_local_lan_ips();
            let main_ip = lan_ips.first().cloned().unwrap_or_else(|| "127.0.0.1".to_string());
            let payload = serde_json::json!({
                "type": "WAKEUP",
                "pc_ip": main_ip,
                "pc_port": http_port,
                "device_id": device_id,
                "device_name": device_name
            })
            .to_string();

            let _ = send_raw_http_post(phone_ip, 18237, "/wakeup", &payload);
        }
    }
}

pub fn start_http_server(
    port: u16,
    pin_code: Arc<RwLock<String>>,
    device_name: String,
    remote_url: Option<String>,
    broadcaster: Broadcaster,
    on_text_received: Arc<dyn Fn(String, String) + Send + Sync + 'static>,
) {
    start_phone_wake_daemon(
        port,
        broadcaster.device_id().to_string(),
        device_name.clone(),
        broadcaster.clone(),
    );

    let rate_limiter = AuthRateLimiter::new();
    let active_sse_threads = Arc::new(AtomicUsize::new(0));

    std::thread::spawn(move || {
        let addr = format!("0.0.0.0:{}", port);
        let server = match Server::http(&addr) {
            Ok(s) => Arc::new(s),
            Err(e) => {
                eprintln!("[HTTP] 无法绑定端口 {}: {}", port, e);
                return;
            }
        };

        let pool = Arc::new(WorkerPool::new(16));

        for request in server.incoming_requests() {
            let pin_code_clone = pin_code.clone();
            let device_name_clone = device_name.clone();
            let remote_url_clone = remote_url.clone();
            let broadcaster_clone = broadcaster.clone();
            let on_received_clone = on_text_received.clone();
            let limiter_clone = rate_limiter.clone();
            let sse_counter_clone = active_sse_threads.clone();

            let req_path = request.url().split('?').next().unwrap_or("");
            if req_path == "/events" && *request.method() == Method::Get {
                // 先在受限线程池中执行前置限流与鉴权，杜绝公网高频 /events 无限 spawn 线程 DoS
                let (pre_ip, _) = extract_client_info(&request);
                if let Some(retry_after) = limiter_clone.check_locked_only(&pre_ip) {
                    let cors = Header::from_bytes(&b"Access-Control-Allow-Origin"[..], &b"*"[..]).unwrap();
                    let ct = Header::from_bytes(&b"Content-Type"[..], &b"application/json; charset=utf-8"[..]).unwrap();
                    respond_rate_limited(request, retry_after, cors, ct);
                    continue;
                }
                pool.execute(move || {
                    handle_events_request(
                        request,
                        pin_code_clone,
                        broadcaster_clone,
                        limiter_clone,
                        sse_counter_clone,
                    );
                });
            } else {
                pool.execute(move || {
                    handle_client_request(
                        request,
                        pin_code_clone,
                        device_name_clone,
                        remote_url_clone,
                        broadcaster_clone,
                        limiter_clone,
                        on_received_clone,
                    );
                });
            }
        }
    });
}

fn handle_events_request(
    request: Request,
    pin_code: Arc<RwLock<String>>,
    broadcaster: Broadcaster,
    rate_limiter: AuthRateLimiter,
    active_sse_threads: Arc<AtomicUsize>,
) {
    let cors_header = Header::from_bytes(&b"Access-Control-Allow-Origin"[..], &b"*"[..]).unwrap();
    let content_type = Header::from_bytes(
        &b"Content-Type"[..],
        &b"application/json; charset=utf-8"[..],
    )
    .unwrap();

    let (client_ip, is_proxied) = extract_client_info(&request);
    let guard = match rate_limiter.begin_attempt(&client_ip) {
        Ok(g) => g,
        Err(RateLimitCheck::Locked(secs)) => {
            respond_rate_limited(request, secs, cors_header, content_type);
            return;
        }
        Err(RateLimitCheck::TooManyConcurrent) => {
            respond_rate_limited(request, 5, cors_header, content_type);
            return;
        }
    };

    let current_pin = pin_code.read().unwrap().clone();
    let auth_cipher = extract_auth_cipher_from_request(&request).unwrap_or_default();
    let verified_payload = verify_auth_cipher(&auth_cipher, &current_pin);

    if verified_payload.is_none() {
        if let Some(retry_after) = guard.mark_failure() {
            respond_rate_limited(request, retry_after, cors_header, content_type);
            return;
        }
        let resp_data = serde_json::to_string(&StatusResponse {
            status: "error".to_string(),
            auth: Some(false),
            device_name: None,
            device_id: None,
            message: Some("pin_mismatch".to_string()),
            remote_url: None,
        })
        .unwrap();
        let resp = Response::from_string(resp_data)
            .with_status_code(StatusCode(403))
            .with_header(cors_header)
            .with_header(content_type);
        let _ = request.respond(resp);
        return;
    }

    guard.mark_success();

    // 限制同时活跃的 SSE 线程上限，防止连接泄漏耗尽系统线程
    let prev = active_sse_threads.fetch_add(1, Ordering::SeqCst);
    if prev >= MAX_ACTIVE_SSE_CLIENTS {
        active_sse_threads.fetch_sub(1, Ordering::SeqCst);
        let resp = Response::from_string(r#"{"status":"error","message":"too_many_sse_clients"}"#)
            .with_status_code(StatusCode(503))
            .with_header(cors_header)
            .with_header(content_type);
        let _ = request.respond(resp);
        return;
    }
    let slot_guard = SseSlotGuard {
        counter: active_sse_threads,
    };

    let payload = verified_payload.unwrap();
    broadcaster.register_peer(
        client_ip,
        payload.client_port.unwrap_or(18237),
        payload.device_id.unwrap_or_else(|| "android_phone".to_string()),
        payload.device_name.unwrap_or_else(|| "安卓手机".to_string()),
        is_proxied,
    );

    // 鉴权彻底通过后才 spawn 独立长连接写线程，立即释放工作线程池槽位
    let spawn_res = std::thread::Builder::new()
        .name("crossclip-sse".to_string())
        .spawn(move || {
            let _slot = slot_guard;
            let (tx, rx) = channel::<String>();
            {
                let mut clients = broadcaster.clients.lock().unwrap();
                clients.push(tx);
            }

            let mut writer = request.into_writer();
            let response_line = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache, no-transform\r\nX-Accel-Buffering: no\r\nConnection: keep-alive\r\nAccess-Control-Allow-Origin: *\r\n\r\n";
            if writer.write_all(response_line.as_bytes()).is_err() {
                return;
            }
            let _ = writer.flush();

            let _ = writer.write_all(b": connected\n\n");
            let _ = writer.flush();

            while let Ok(msg) = rx.recv() {
                if writer.write_all(msg.as_bytes()).is_err() {
                    break;
                }
                if writer.flush().is_err() {
                    break;
                }
            }
        });
    if spawn_res.is_err() {
        // spawn 失败时 slot_guard 会在作用域结束自动回收计数
    }
}

fn handle_client_request(
    mut request: Request,
    pin_code: Arc<RwLock<String>>,
    device_name: String,
    remote_url: Option<String>,
    broadcaster: Broadcaster,
    rate_limiter: AuthRateLimiter,
    on_text_received: Arc<dyn Fn(String, String) + Send + Sync + 'static>,
) {
    let cors_header = Header::from_bytes(&b"Access-Control-Allow-Origin"[..], &b"*"[..]).unwrap();
    let cors_headers_allow = Header::from_bytes(
        &b"Access-Control-Allow-Headers"[..],
        &b"Content-Type, Accept, Authorization, X-Auth-Cipher"[..],
    )
    .unwrap();
    let content_type = Header::from_bytes(
        &b"Content-Type"[..],
        &b"application/json; charset=utf-8"[..],
    )
    .unwrap();

    let (client_ip, is_proxied) = extract_client_info(&request);

    let url = request.url().to_string();
    let path = url.split('?').next().unwrap_or("").to_string();
    let method = request.method().clone();

    if method == Method::Options {
        let resp = Response::empty(StatusCode(200))
            .with_header(cors_header)
            .with_header(cors_headers_allow);
        let _ = request.respond(resp);
        return;
    }

    if path == "/ping" && method == Method::Get {
        // 公网经 Cloudflare 隧道访问时隐藏主机名与设备指纹，仅返回最小健康探针
        let resp_data = if is_proxied {
            r#"{"status":"ok"}"#.to_string()
        } else {
            serde_json::to_string(&StatusResponse {
                status: "ok".to_string(),
                auth: None,
                device_name: Some(device_name),
                device_id: Some(broadcaster.device_id().to_string()),
                message: None,
                remote_url: None,
            })
            .unwrap()
        };

        let resp = Response::from_string(resp_data)
            .with_header(cors_header)
            .with_header(content_type);
        let _ = request.respond(resp);
        return;
    }

    if path == "/heartbeat" && method == Method::Post {
        let guard = match rate_limiter.begin_attempt(&client_ip) {
            Ok(g) => g,
            Err(RateLimitCheck::Locked(secs)) => {
                respond_rate_limited(request, secs, cors_header, content_type);
                return;
            }
            Err(RateLimitCheck::TooManyConcurrent) => {
                respond_rate_limited(request, 5, cors_header, content_type);
                return;
            }
        };
        let body = match read_limited_body(&mut request) {
            Ok(b) => b,
            Err(BodyReadError::TooLarge) => {
                guard.release_neutral();
                respond_payload_too_large(request, cors_header, content_type);
                return;
            }
            Err(BodyReadError::IoOrEncoding) => {
                guard.release_neutral();
                let resp = Response::from_string(r#"{"status":"error","message":"bad_request"}"#)
                    .with_status_code(StatusCode(400))
                    .with_header(cors_header)
                    .with_header(content_type);
                let _ = request.respond(resp);
                return;
            }
        };
        if let Ok(req) = serde_json::from_str::<AuthRequest>(&body) {
            let current_pin = pin_code.read().unwrap().clone();
            if let Some(ref cipher) = req.auth_cipher {
                if let Some(payload) = verify_auth_cipher(cipher, &current_pin) {
                    guard.mark_success();
                    let port = payload.client_port.unwrap_or(18237);
                    let dev_id = payload.device_id.unwrap_or_default();
                    let dev_name = payload.device_name.unwrap_or_default();
                    broadcaster.register_peer(client_ip, port, dev_id, dev_name, is_proxied);
                    let resp = Response::from_string(r#"{"status":"ok"}"#)
                        .with_header(cors_header)
                        .with_header(content_type);
                    let _ = request.respond(resp);
                    return;
                }
            }
        }
        if let Some(retry_after) = guard.mark_failure() {
            respond_rate_limited(request, retry_after, cors_header, content_type);
            return;
        }
        let resp = Response::from_string(r#"{"status":"error","message":"pin_mismatch"}"#)
            .with_status_code(StatusCode(403))
            .with_header(cors_header)
            .with_header(content_type);
        let _ = request.respond(resp);
        return;
    }

    if path == "/auth" && method == Method::Post {
        let guard = match rate_limiter.begin_attempt(&client_ip) {
            Ok(g) => g,
            Err(RateLimitCheck::Locked(secs)) => {
                respond_rate_limited(request, secs, cors_header, content_type);
                return;
            }
            Err(RateLimitCheck::TooManyConcurrent) => {
                respond_rate_limited(request, 5, cors_header, content_type);
                return;
            }
        };
        let body = match read_limited_body(&mut request) {
            Ok(b) => b,
            Err(BodyReadError::TooLarge) => {
                guard.release_neutral();
                respond_payload_too_large(request, cors_header, content_type);
                return;
            }
            Err(BodyReadError::IoOrEncoding) => {
                guard.release_neutral();
                let resp = Response::from_string(r#"{"status":"error","message":"bad_request"}"#)
                    .with_status_code(StatusCode(400))
                    .with_header(cors_header)
                    .with_header(content_type);
                let _ = request.respond(resp);
                return;
            }
        };
        let auth_req: Result<AuthRequest, _> = serde_json::from_str(&body);
        let current_pin = pin_code.read().unwrap().clone();

        let mut verified: Option<AuthChallengePayload> = None;
        if let Ok(req) = auth_req {
            if let Some(ref cipher) = req.auth_cipher {
                verified = verify_auth_cipher(cipher, &current_pin);
            }
        }

        if let Some(payload) = verified {
            guard.mark_success();
            let client_port = payload.client_port.unwrap_or(18237);
            let dev_id = payload.device_id.unwrap_or_else(|| "android_phone".to_string());
            let dev_name = payload.device_name.unwrap_or_else(|| "安卓手机".to_string());
            broadcaster.register_peer(client_ip, client_port, dev_id, dev_name, is_proxied);

            let resp_data = serde_json::to_string(&StatusResponse {
                status: "ok".to_string(),
                auth: Some(true),
                device_name: Some(device_name),
                device_id: Some(broadcaster.device_id().to_string()),
                message: None,
                remote_url,
            })
            .unwrap();
            let resp = Response::from_string(resp_data)
                .with_header(cors_header)
                .with_header(content_type);
            let _ = request.respond(resp);
            return;
        }
        if let Some(retry_after) = guard.mark_failure() {
            respond_rate_limited(request, retry_after, cors_header, content_type);
            return;
        }
        let resp_data = serde_json::to_string(&StatusResponse {
            status: "error".to_string(),
            auth: Some(false),
            device_name: None,
            device_id: None,
            message: Some("pin_mismatch".to_string()),
            remote_url: None,
        })
        .unwrap();
        let resp = Response::from_string(resp_data)
            .with_status_code(StatusCode(403))
            .with_header(cors_header)
            .with_header(content_type);
        let _ = request.respond(resp);
        return;
    }

    if path == "/sync" && method == Method::Post {
        let guard = match rate_limiter.begin_attempt(&client_ip) {
            Ok(g) => g,
            Err(RateLimitCheck::Locked(secs)) => {
                respond_rate_limited(request, secs, cors_header, content_type);
                return;
            }
            Err(RateLimitCheck::TooManyConcurrent) => {
                respond_rate_limited(request, 5, cors_header, content_type);
                return;
            }
        };
        let body = match read_limited_body(&mut request) {
            Ok(b) => b,
            Err(BodyReadError::TooLarge) => {
                guard.release_neutral();
                respond_payload_too_large(request, cors_header, content_type);
                return;
            }
            Err(BodyReadError::IoOrEncoding) => {
                guard.release_neutral();
                let resp = Response::from_string(r#"{"status":"error","message":"bad_request"}"#)
                    .with_status_code(StatusCode(400))
                    .with_header(cors_header)
                    .with_header(content_type);
                let _ = request.respond(resp);
                return;
            }
        };
        if let Ok(sync_req) = serde_json::from_str::<SyncRequest>(&body) {
            let current_pin = pin_code.read().unwrap().clone();
            if let Ok(decrypted) = crate::crypto::decrypt(&sync_req.encrypted, &current_pin) {
                if crate::crypto::compute_hash(&decrypted) == sync_req.hash {
                    guard.mark_success();
                    broadcaster.register_peer(
                        client_ip,
                        18237,
                        "android_phone".to_string(),
                        "安卓手机".to_string(),
                        is_proxied,
                    );

                    crate::clipboard::set_clipboard_text(&decrypted);

                    let sender = sync_req.sender_id.unwrap_or_else(|| "手机端".to_string());
                    on_text_received(decrypted, sender);

                    let resp = Response::from_string(r#"{"status":"ok","message":"synced"}"#)
                        .with_header(cors_header)
                        .with_header(content_type);
                    let _ = request.respond(resp);
                    return;
                }
            }
        }

        if let Some(retry_after) = guard.mark_failure() {
            respond_rate_limited(request, retry_after, cors_header, content_type);
            return;
        }
        let resp = Response::from_string(r#"{"status":"error","message":"invalid_payload"}"#)
            .with_status_code(StatusCode(400))
            .with_header(cors_header)
            .with_header(content_type);
        let _ = request.respond(resp);
        return;
    }

    let resp = Response::from_string("404 Not Found")
        .with_status_code(StatusCode(404))
        .with_header(cors_header);
    let _ = request.respond(resp);
}
