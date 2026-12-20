use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet, VecDeque};
use std::io::{Read, Write};
use std::net::IpAddr;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::{sync_channel, SyncSender};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tiny_http::{Header, Method, Request, Response, Server, StatusCode};

const MAX_SYNC_BODY_BYTES: u64 = 2 * 1024 * 1024;
const MAX_AUTH_BODY_BYTES: u64 = 16 * 1024;
const MAX_ACTIVE_SSE_CLIENTS: usize = 16;
const SSE_CHANNEL_CAPACITY: usize = 32;
const WORKER_QUEUE_CAPACITY: usize = 64;

const RATE_LIMIT_MAX_FAILS: u32 = 5;
const RATE_LIMIT_LOCK_SECS: u64 = 300;
const RATE_LIMIT_TTL_SECS: u64 = 600;
const RATE_LIMIT_MAX_ENTRIES: usize = 4096;
const RATE_LIMIT_MAX_IN_FLIGHT_PER_IP: u32 = 4;

const AUTH_TIME_WINDOW_MS: u64 = 120_000;
const NONCE_TTL_SECS: u64 = 300;
const NONCE_MAX_ENTRIES: usize = 8192;
const REPLAY_BUFFER_CAPACITY: usize = 16;
const REPLAY_MAX_AGE_SECS: u64 = 300;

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

    /// 优先只驱逐未锁定条目；若 4096 条全部处于锁定态则返回 false 进入全局保护，绝不提前解锁攻击者 IP
    fn evict_unlocked_if_needed(map: &mut HashMap<String, FailRecord>, now: Instant) -> bool {
        if map.len() <= 256 {
            return true;
        }
        map.retain(|_, v| {
            let locked = v.locked_until.map(|u| u > now).unwrap_or(false);
            v.in_flight > 0 || locked || now.duration_since(v.last_seen).as_secs() < RATE_LIMIT_TTL_SECS
        });
        while map.len() >= RATE_LIMIT_MAX_ENTRIES {
            let oldest_unlocked = map
                .iter()
                .filter(|(_, v)| v.in_flight == 0 && v.locked_until.map(|u| u <= now).unwrap_or(true))
                .min_by_key(|(_, v)| v.last_seen)
                .map(|(k, _)| k.clone());
            match oldest_unlocked {
                Some(k) => {
                    map.remove(&k);
                }
                None => return false,
            }
        }
        true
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

    fn begin_attempt(&self, ip: &str) -> Result<AuthAttemptGuard, RateLimitCheck> {
        let now = Instant::now();
        let mut map = self.records.lock().unwrap();
        let can_insert = Self::evict_unlocked_if_needed(&mut map, now);
        if !can_insert && !map.contains_key(ip) {
            return Err(RateLimitCheck::Locked(60));
        }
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

/// Fail-Closed O(1) 过期防重放 Nonce 缓存（绝不驱逐未过期 Nonce，满载拒绝请求）
#[derive(Clone)]
pub struct NonceCache {
    inner: Arc<Mutex<NonceCacheInner>>,
}

struct NonceCacheInner {
    queue: VecDeque<(Instant, String)>,
    set: HashSet<String>,
}

impl NonceCache {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(Mutex::new(NonceCacheInner {
                queue: VecDeque::new(),
                set: HashSet::new(),
            })),
        }
    }

    pub fn check_and_insert(&self, nonce: &str) -> bool {
        let trimmed = nonce.trim();
        if trimmed.len() < 16 || trimmed.len() > 128 {
            return false;
        }
        let now = Instant::now();
        let mut guard = self.inner.lock().unwrap();
        while let Some((ts, _)) = guard.queue.front() {
            if now.duration_since(*ts).as_secs() >= NONCE_TTL_SECS {
                if let Some((_, expired)) = guard.queue.pop_front() {
                    guard.set.remove(&expired);
                }
            } else {
                break;
            }
        }
        if guard.set.contains(trimmed) {
            return false;
        }
        if guard.set.len() >= NONCE_MAX_ENTRIES {
            return false;
        }
        let owned = trimmed.to_string();
        guard.set.insert(owned.clone());
        guard.queue.push_back((now, owned));
        true
    }

    pub fn clear(&self) {
        let mut guard = self.inner.lock().unwrap();
        guard.queue.clear();
        guard.set.clear();
    }
}

enum BodyReadError {
    TooLarge,
    IoOrEncoding,
}

fn read_limited_body(request: &mut Request, max_bytes: u64) -> Result<String, BodyReadError> {
    if let Some(len) = request.body_length() {
        if (len as u64) > max_bytes {
            return Err(BodyReadError::TooLarge);
        }
    }
    let mut buf = Vec::new();
    let mut limited = request.as_reader().take(max_bytes + 1);
    if limited.read_to_end(&mut buf).is_err() {
        return Err(BodyReadError::IoOrEncoding);
    }
    if (buf.len() as u64) > max_bytes {
        return Err(BodyReadError::TooLarge);
    }
    String::from_utf8(buf).map_err(|_| BodyReadError::IoOrEncoding)
}

/// 提取真实客户端 IP，并严格校验 CF-Connecting-IP 为合法 IpAddr，杜绝超长 Key 注入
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
                if let Ok(parsed_ip) = val.parse::<IpAddr>() {
                    return (parsed_ip.to_string(), true);
                }
            }
        }
    }
    (remote_ip, false)
}

fn json_response(body: String, status: u16) -> Response<std::io::Cursor<Vec<u8>>> {
    let ct = Header::from_bytes(&b"Content-Type"[..], &b"application/json; charset=utf-8"[..]).unwrap();
    let cache = Header::from_bytes(&b"Cache-Control"[..], &b"no-store"[..]).unwrap();
    let nosniff = Header::from_bytes(&b"X-Content-Type-Options"[..], &b"nosniff"[..]).unwrap();
    Response::from_string(body)
        .with_status_code(StatusCode(status))
        .with_header(ct)
        .with_header(cache)
        .with_header(nosniff)
}

fn respond_rate_limited(request: Request, retry_after: u64) {
    let retry_header =
        Header::from_bytes(&b"Retry-After"[..], retry_after.to_string().as_bytes()).unwrap();
    let body = format!(
        r#"{{"status":"error","v":2,"message":"rate_limited","retry_after":{}}}"#,
        retry_after
    );
    let _ = request.respond(json_response(body, 429).with_header(retry_header));
}

fn respond_payload_too_large(request: Request) {
    let _ = request.respond(json_response(
        r#"{"status":"error","v":2,"message":"payload_too_large"}"#.to_string(),
        413,
    ));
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
    sender: SyncSender<Box<dyn FnOnce() + Send + 'static>>,
}

impl WorkerPool {
    fn new(size: usize, queue_cap: usize) -> Self {
        let (tx, rx) = sync_channel::<Box<dyn FnOnce() + Send + 'static>>(queue_cap);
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

    fn try_execute<F>(&self, f: F) -> bool
    where
        F: FnOnce() + Send + 'static,
    {
        self.sender.try_send(Box::new(f)).is_ok()
    }
}

#[derive(Deserialize)]
struct AuthRequest {
    auth_cipher: Option<String>,
}

#[derive(Deserialize)]
struct AuthChallengePayload {
    ts: u64,
    nonce: String,
    #[allow(dead_code)]
    device_id: Option<String>,
    #[allow(dead_code)]
    device_name: Option<String>,
}

#[derive(Deserialize)]
struct SyncRequest {
    #[serde(default)]
    v: u8,
    sender_id: String,
    encrypted: String,
}

#[derive(Serialize, Deserialize)]
struct ClipInnerPayload {
    text: String,
    ts: u64,
    nonce: String,
}

#[derive(Serialize, Deserialize)]
struct SseInnerPayload {
    text: String,
    ts: u64,
    nonce: String,
    seq: u64,
    boot_id: String,
}

#[derive(Serialize)]
struct AuthInfoPlain {
    device_name: String,
    device_id: String,
    http_port: u16,
    lan_ips: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    remote_url: Option<String>,
    latest_seq: u64,
    boot_id: String,
    challenge_nonce: String,
    server_ts: u64,
}

#[derive(Serialize)]
struct AuthOkResponse {
    status: String,
    v: u8,
    auth: bool,
    encrypted_info: String,
}

#[derive(Serialize)]
struct PingLanResponse {
    status: String,
    v: u8,
    device_name: String,
    device_id: String,
    http_port: u16,
}

fn now_epoch_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

fn verify_auth_cipher(
    cipher_b64: &str,
    secret_key: &str,
    endpoint_aad: &[u8],
    nonce_cache: &NonceCache,
) -> Option<AuthChallengePayload> {
    if cipher_b64.trim().is_empty() || secret_key.trim().is_empty() {
        return None;
    }
    let decrypted = crate::crypto::decrypt_with_domain(
        cipher_b64.trim(),
        secret_key.trim(),
        crate::crypto::DOMAIN_AUTH,
        endpoint_aad,
    )
    .ok()?;
    let payload: AuthChallengePayload = serde_json::from_str(&decrypted).ok()?;
    if now_epoch_ms().abs_diff(payload.ts) > AUTH_TIME_WINDOW_MS {
        return None;
    }
    if !nonce_cache.check_and_insert(&payload.nonce) {
        return None;
    }
    Some(payload)
}

fn extract_header(request: &Request, name: &'static str) -> Option<String> {
    for header in request.headers() {
        if header.field.equiv(name) {
            let val = header.value.as_str().trim();
            if !val.is_empty() {
                return Some(val.to_string());
            }
        }
    }
    None
}

fn parse_last_seq(request: &Request) -> u64 {
    if let Some(q) = request.url().split('?').nth(1) {
        for pair in q.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                if k == "last_seq" {
                    if let Ok(n) = v.parse::<u64>() {
                        return n;
                    }
                }
            }
        }
    }
    if let Some(id_hdr) = extract_header(request, "Last-Event-ID") {
        if let Ok(n) = id_hdr.parse::<u64>() {
            return n;
        }
    }
    0
}

#[derive(Clone)]
struct BufferedClip {
    seq: u64,
    sender_id: String,
    text: String,
    created_at: Instant,
}

#[derive(Clone)]
enum SseEvent {
    KeepAlive,
    Clip { seq: u64, frame: String },
}

#[derive(Clone)]
pub struct Broadcaster {
    clients: Arc<Mutex<Vec<SyncSender<SseEvent>>>>,
    replay_buffer: Arc<Mutex<VecDeque<BufferedClip>>>,
    seq_counter: Arc<AtomicU64>,
    secret_key: Arc<RwLock<String>>,
    nonce_cache: NonceCache,
    device_id: String,
    boot_id: String,
}

impl Broadcaster {
    pub fn new(secret_key: Arc<RwLock<String>>, device_id: String) -> Self {
        let broadcaster = Self {
            clients: Arc::new(Mutex::new(Vec::new())),
            replay_buffer: Arc::new(Mutex::new(VecDeque::with_capacity(REPLAY_BUFFER_CAPACITY))),
            seq_counter: Arc::new(AtomicU64::new(0)),
            secret_key,
            nonce_cache: NonceCache::new(),
            device_id,
            boot_id: crate::crypto::generate_nonce(),
        };

        let clients_clone = broadcaster.clients.clone();
        let replay_clone = broadcaster.replay_buffer.clone();
        std::thread::spawn(move || loop {
            std::thread::sleep(Duration::from_secs(15));
            {
                let mut clients = clients_clone.lock().unwrap();
                clients.retain(|client| client.try_send(SseEvent::KeepAlive).is_ok());
            }
            // 定期清理已超过 5 分钟的明文重放缓存，避免敏感文本长期驻留内存
            {
                let now = Instant::now();
                let mut buf = replay_clone.lock().unwrap();
                buf.retain(|item| now.duration_since(item.created_at).as_secs() <= REPLAY_MAX_AGE_SECS);
            }
        });

        broadcaster
    }

    pub fn device_id(&self) -> &str {
        &self.device_id
    }

    pub fn boot_id(&self) -> &str {
        &self.boot_id
    }

    pub fn nonce_cache(&self) -> NonceCache {
        self.nonce_cache.clone()
    }

    pub fn latest_seq(&self) -> u64 {
        self.seq_counter.load(Ordering::SeqCst)
    }

    pub fn active_client_count(&self) -> usize {
        let clients = self.clients.lock().unwrap();
        clients.len()
    }

    fn format_sse_frame(&self, seq: u64, sender_id: &str, text: &str, key: &str) -> Option<String> {
        let inner = SseInnerPayload {
            text: text.to_string(),
            ts: now_epoch_ms(),
            nonce: crate::crypto::generate_nonce(),
            seq,
            boot_id: self.boot_id.clone(),
        };
        let inner_json = serde_json::to_string(&inner).ok()?;
        let aad = crate::crypto::sse_clip_aad(sender_id, seq);
        let encrypted =
            crate::crypto::encrypt_with_domain(&inner_json, key, crate::crypto::DOMAIN_CLIP, &aad)
                .ok()?;
        let envelope = serde_json::json!({
            "v": 2,
            "type": "CLIP_SYNC",
            "seq": seq,
            "boot_id": self.boot_id,
            "sender_id": sender_id,
            "encrypted": encrypted,
        })
        .to_string();
        Some(format!("id: {}\ndata: {}\n\n", seq, envelope))
    }

    pub fn broadcast_text(&self, text: &str) {
        if text.trim().is_empty() {
            return;
        }
        let seq = self.seq_counter.fetch_add(1, Ordering::SeqCst) + 1;
        {
            let mut buf = self.replay_buffer.lock().unwrap();
            if buf.len() >= REPLAY_BUFFER_CAPACITY {
                buf.pop_front();
            }
            buf.push_back(BufferedClip {
                seq,
                sender_id: self.device_id.clone(),
                text: text.to_string(),
                created_at: Instant::now(),
            });
        }

        let current_key = self.secret_key.read().unwrap().clone();
        if let Some(frame) = self.format_sse_frame(seq, &self.device_id, text, &current_key) {
            let mut clients = self.clients.lock().unwrap();
            clients.retain(|client| {
                client
                    .try_send(SseEvent::Clip {
                        seq,
                        frame: frame.clone(),
                    })
                    .is_ok()
            });
        }
    }

    fn missed_frames_since(&self, last_seq: u64, key: &str) -> Vec<(u64, String)> {
        if last_seq == 0 {
            return Vec::new();
        }
        let now = Instant::now();
        let snapshot: Vec<BufferedClip> = {
            let buf = self.replay_buffer.lock().unwrap();
            buf.iter()
                .filter(|item| {
                    item.seq > last_seq
                        && now.duration_since(item.created_at).as_secs() <= REPLAY_MAX_AGE_SECS
                })
                .cloned()
                .collect()
        };
        snapshot
            .into_iter()
            .filter_map(|item| {
                self.format_sse_frame(item.seq, &item.sender_id, &item.text, key)
                    .map(|f| (item.seq, f))
            })
            .collect()
    }

    pub fn disconnect_all_and_purge(&self) {
        {
            let mut clients = self.clients.lock().unwrap();
            clients.clear();
        }
        {
            let mut buf = self.replay_buffer.lock().unwrap();
            buf.clear();
        }
        self.nonce_cache.clear();
    }
}

pub fn start_http_server(
    port: u16,
    secret_key: Arc<RwLock<String>>,
    device_name: String,
    remote_url: Option<String>,
    broadcaster: Broadcaster,
    on_text_received: Arc<dyn Fn(String, String) + Send + Sync + 'static>,
) {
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

        let pool = Arc::new(WorkerPool::new(16, WORKER_QUEUE_CAPACITY));

        for request in server.incoming_requests() {
            let secret_key_clone = secret_key.clone();
            let device_name_clone = device_name.clone();
            let remote_url_clone = remote_url.clone();
            let broadcaster_clone = broadcaster.clone();
            let on_received_clone = on_text_received.clone();
            let limiter_clone = rate_limiter.clone();
            let sse_counter_clone = active_sse_threads.clone();

            let req_path = request.url().split('?').next().unwrap_or("");
            if req_path == "/events" && *request.method() == Method::Get {
                let (pre_ip, _) = extract_client_info(&request);
                if let Some(retry_after) = limiter_clone.check_locked_only(&pre_ip) {
                    respond_rate_limited(request, retry_after);
                    continue;
                }
                let queued = pool.try_execute(move || {
                    handle_events_request(
                        request,
                        secret_key_clone,
                        broadcaster_clone,
                        limiter_clone,
                        sse_counter_clone,
                    );
                });
                if !queued {
                    // 队列已满，直接丢弃保护服务不被 OOM
                }
            } else {
                let _ = pool.try_execute(move || {
                    handle_client_request(
                        request,
                        port,
                        secret_key_clone,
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
    secret_key: Arc<RwLock<String>>,
    broadcaster: Broadcaster,
    rate_limiter: AuthRateLimiter,
    active_sse_threads: Arc<AtomicUsize>,
) {
    let (client_ip, _) = extract_client_info(&request);
    let guard = match rate_limiter.begin_attempt(&client_ip) {
        Ok(g) => g,
        Err(RateLimitCheck::Locked(secs)) => {
            respond_rate_limited(request, secs);
            return;
        }
        Err(RateLimitCheck::TooManyConcurrent) => {
            respond_rate_limited(request, 5);
            return;
        }
    };

    let current_key = secret_key.read().unwrap().clone();
    let auth_cipher = extract_header(&request, "X-Auth-Cipher").unwrap_or_default();
    let nonce_cache = broadcaster.nonce_cache();
    let verified = verify_auth_cipher(
        &auth_cipher,
        &current_key,
        crate::crypto::AAD_AUTH_EVENTS,
        &nonce_cache,
    );

    if verified.is_none() {
        if let Some(retry_after) = guard.mark_failure() {
            respond_rate_limited(request, retry_after);
            return;
        }
        let _ = request.respond(json_response(
            r#"{"status":"error","v":2,"auth":false,"message":"key_mismatch"}"#.to_string(),
            403,
        ));
        return;
    }

    guard.mark_success();

    let prev = active_sse_threads.fetch_add(1, Ordering::SeqCst);
    if prev >= MAX_ACTIVE_SSE_CLIENTS {
        active_sse_threads.fetch_sub(1, Ordering::SeqCst);
        let _ = request.respond(json_response(
            r#"{"status":"error","v":2,"message":"too_many_sse_clients"}"#.to_string(),
            503,
        ));
        return;
    }
    let slot_guard = SseSlotGuard {
        counter: active_sse_threads,
    };

    let last_seq = parse_last_seq(&request);

    let _ = std::thread::Builder::new()
        .name("crossclip-sse".to_string())
        .spawn(move || {
            let _slot = slot_guard;
            let (tx, rx) = sync_channel::<SseEvent>(SSE_CHANNEL_CAPACITY);
            // 先订阅实时流，再读取补发缓冲，消除注册间隙丢消息窗口
            {
                let mut clients = broadcaster.clients.lock().unwrap();
                clients.push(tx);
            }
            let missed_frames = broadcaster.missed_frames_since(last_seq, &current_key);
            let max_missed_seq = missed_frames.last().map(|(s, _)| *s).unwrap_or(last_seq);

            let mut writer = request.into_writer();
            let response_line = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache, no-store, no-transform\r\nX-Content-Type-Options: nosniff\r\nX-Accel-Buffering: no\r\nConnection: keep-alive\r\n\r\n";
            if writer.write_all(response_line.as_bytes()).is_err() || writer.flush().is_err() {
                return;
            }
            if writer.write_all(b": connected\n\n").is_err() || writer.flush().is_err() {
                return;
            }

            for (_, frame) in missed_frames {
                if writer.write_all(frame.as_bytes()).is_err() || writer.flush().is_err() {
                    return;
                }
            }

            while let Ok(evt) = rx.recv() {
                match evt {
                    SseEvent::KeepAlive => {
                        if writer.write_all(b": keepalive\n\n").is_err() || writer.flush().is_err() {
                            break;
                        }
                    }
                    SseEvent::Clip { seq, frame } => {
                        if seq <= max_missed_seq {
                            continue;
                        }
                        if writer.write_all(frame.as_bytes()).is_err() || writer.flush().is_err() {
                            break;
                        }
                    }
                }
            }
        });
}

fn handle_client_request(
    mut request: Request,
    http_port: u16,
    secret_key: Arc<RwLock<String>>,
    device_name: String,
    remote_url: Option<String>,
    broadcaster: Broadcaster,
    rate_limiter: AuthRateLimiter,
    on_text_received: Arc<dyn Fn(String, String) + Send + Sync + 'static>,
) {
    let (client_ip, is_proxied) = extract_client_info(&request);
    let url = request.url().to_string();
    let path = url.split('?').next().unwrap_or("").to_string();
    let method = request.method().clone();

    if path == "/ping" && method == Method::Get {
        let resp_data = if is_proxied {
            r#"{"status":"ok","v":2}"#.to_string()
        } else {
            serde_json::to_string(&PingLanResponse {
                status: "ok".to_string(),
                v: 2,
                device_name,
                device_id: broadcaster.device_id().to_string(),
                http_port,
            })
            .unwrap()
        };
        let _ = request.respond(json_response(resp_data, 200));
        return;
    }

    if path == "/heartbeat" && method == Method::Post {
        let guard = match rate_limiter.begin_attempt(&client_ip) {
            Ok(g) => g,
            Err(RateLimitCheck::Locked(secs)) => {
                respond_rate_limited(request, secs);
                return;
            }
            Err(RateLimitCheck::TooManyConcurrent) => {
                respond_rate_limited(request, 5);
                return;
            }
        };
        let body = match read_limited_body(&mut request, MAX_AUTH_BODY_BYTES) {
            Ok(b) => b,
            Err(BodyReadError::TooLarge) => {
                let _ = guard.mark_failure();
                respond_payload_too_large(request);
                return;
            }
            Err(BodyReadError::IoOrEncoding) => {
                let _ = guard.mark_failure();
                let _ = request.respond(json_response(
                    r#"{"status":"error","v":2,"message":"bad_request"}"#.to_string(),
                    400,
                ));
                return;
            }
        };
        let current_key = secret_key.read().unwrap().clone();
        let nonce_cache = broadcaster.nonce_cache();
        let cipher_opt = serde_json::from_str::<AuthRequest>(&body)
            .ok()
            .and_then(|r| r.auth_cipher)
            .or_else(|| extract_header(&request, "X-Auth-Cipher"));

        if let Some(cipher) = cipher_opt {
            if verify_auth_cipher(
                &cipher,
                &current_key,
                crate::crypto::AAD_AUTH_HEARTBEAT,
                &nonce_cache,
            )
            .is_some()
            {
                guard.mark_success();
                let _ = request.respond(json_response(r#"{"status":"ok","v":2}"#.to_string(), 200));
                return;
            }
        }
        if let Some(retry_after) = guard.mark_failure() {
            respond_rate_limited(request, retry_after);
            return;
        }
        let _ = request.respond(json_response(
            r#"{"status":"error","v":2,"message":"key_mismatch"}"#.to_string(),
            403,
        ));
        return;
    }

    if path == "/auth" && method == Method::Post {
        let guard = match rate_limiter.begin_attempt(&client_ip) {
            Ok(g) => g,
            Err(RateLimitCheck::Locked(secs)) => {
                respond_rate_limited(request, secs);
                return;
            }
            Err(RateLimitCheck::TooManyConcurrent) => {
                respond_rate_limited(request, 5);
                return;
            }
        };
        let body = match read_limited_body(&mut request, MAX_AUTH_BODY_BYTES) {
            Ok(b) => b,
            Err(BodyReadError::TooLarge) => {
                let _ = guard.mark_failure();
                respond_payload_too_large(request);
                return;
            }
            Err(BodyReadError::IoOrEncoding) => {
                let _ = guard.mark_failure();
                let _ = request.respond(json_response(
                    r#"{"status":"error","v":2,"message":"bad_request"}"#.to_string(),
                    400,
                ));
                return;
            }
        };
        let current_key = secret_key.read().unwrap().clone();
        let nonce_cache = broadcaster.nonce_cache();
        let cipher_opt = serde_json::from_str::<AuthRequest>(&body)
            .ok()
            .and_then(|r| r.auth_cipher)
            .or_else(|| extract_header(&request, "X-Auth-Cipher"));

        if let Some(cipher) = cipher_opt {
            if let Some(challenge) = verify_auth_cipher(
                &cipher,
                &current_key,
                crate::crypto::AAD_AUTH_HANDSHAKE,
                &nonce_cache,
            ) {
                guard.mark_success();
                let info = AuthInfoPlain {
                    device_name,
                    device_id: broadcaster.device_id().to_string(),
                    http_port,
                    lan_ips: crate::ip_util::get_local_lan_ips(),
                    remote_url,
                    latest_seq: broadcaster.latest_seq(),
                    boot_id: broadcaster.boot_id().to_string(),
                    challenge_nonce: challenge.nonce,
                    server_ts: now_epoch_ms(),
                };
                if let Ok(info_json) = serde_json::to_string(&info) {
                    if let Ok(encrypted_info) = crate::crypto::encrypt_with_domain(
                        &info_json,
                        &current_key,
                        crate::crypto::DOMAIN_RESP,
                        crate::crypto::AAD_RESP,
                    ) {
                        let resp_data = serde_json::to_string(&AuthOkResponse {
                            status: "ok".to_string(),
                            v: 2,
                            auth: true,
                            encrypted_info,
                        })
                        .unwrap();
                        let _ = request.respond(json_response(resp_data, 200));
                        return;
                    }
                }
                let _ = request.respond(json_response(
                    r#"{"status":"error","v":2,"message":"internal_encrypt_error"}"#.to_string(),
                    500,
                ));
                return;
            }
        }
        if let Some(retry_after) = guard.mark_failure() {
            respond_rate_limited(request, retry_after);
            return;
        }
        let _ = request.respond(json_response(
            r#"{"status":"error","v":2,"auth":false,"message":"key_mismatch"}"#.to_string(),
            403,
        ));
        return;
    }

    if path == "/sync" && method == Method::Post {
        let guard = match rate_limiter.begin_attempt(&client_ip) {
            Ok(g) => g,
            Err(RateLimitCheck::Locked(secs)) => {
                respond_rate_limited(request, secs);
                return;
            }
            Err(RateLimitCheck::TooManyConcurrent) => {
                respond_rate_limited(request, 5);
                return;
            }
        };
        let body = match read_limited_body(&mut request, MAX_SYNC_BODY_BYTES) {
            Ok(b) => b,
            Err(BodyReadError::TooLarge) => {
                let _ = guard.mark_failure();
                respond_payload_too_large(request);
                return;
            }
            Err(BodyReadError::IoOrEncoding) => {
                let _ = guard.mark_failure();
                let _ = request.respond(json_response(
                    r#"{"status":"error","v":2,"message":"bad_request"}"#.to_string(),
                    400,
                ));
                return;
            }
        };
        if let Ok(sync_req) = serde_json::from_str::<SyncRequest>(&body) {
            let sender = sync_req.sender_id.trim();
            if sync_req.v == 2 && !sender.is_empty() && !sync_req.encrypted.trim().is_empty() {
                let current_key = secret_key.read().unwrap().clone();
                let aad = crate::crypto::clip_aad(sender);
                if let Ok(decrypted_json) = crate::crypto::decrypt_with_domain(
                    &sync_req.encrypted,
                    &current_key,
                    crate::crypto::DOMAIN_CLIP,
                    &aad,
                ) {
                    if let Ok(inner) = serde_json::from_str::<ClipInnerPayload>(&decrypted_json) {
                        let nonce_cache = broadcaster.nonce_cache();
                        if now_epoch_ms().abs_diff(inner.ts) <= AUTH_TIME_WINDOW_MS
                            && nonce_cache.check_and_insert(&inner.nonce)
                        {
                            guard.mark_success();
                            crate::clipboard::set_clipboard_text(&inner.text);
                            on_text_received(inner.text, sender.to_string());
                            let _ = request.respond(json_response(
                                r#"{"status":"ok","v":2,"message":"synced"}"#.to_string(),
                                200,
                            ));
                            return;
                        }
                    }
                }
            }
        }
        if let Some(retry_after) = guard.mark_failure() {
            respond_rate_limited(request, retry_after);
            return;
        }
        let _ = request.respond(json_response(
            r#"{"status":"error","v":2,"message":"invalid_or_replayed_payload"}"#.to_string(),
            403,
        ));
        return;
    }

    let _ = request.respond(json_response(
        r#"{"status":"error","v":2,"message":"not_found"}"#.to_string(),
        404,
    ));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nonce_cache_blocks_replay_and_fails_closed() {
        let cache = NonceCache::new();
        let n = crate::crypto::generate_nonce();
        assert!(cache.check_and_insert(&n));
        assert!(!cache.check_and_insert(&n));
        assert!(!cache.check_and_insert("too_short"));
        cache.clear();
        assert!(cache.check_and_insert(&n));
    }

    #[test]
    fn verify_auth_cipher_blocks_cross_endpoint_and_replay() {
        let key = crate::crypto::generate_master_key();
        let cache = NonceCache::new();
        let payload = serde_json::json!({
            "ts": now_epoch_ms(),
            "nonce": crate::crypto::generate_nonce(),
            "device_id": "android_test",
            "device_name": "Pixel"
        })
        .to_string();
        let cipher = crate::crypto::encrypt_with_domain(
            &payload,
            &key,
            crate::crypto::DOMAIN_AUTH,
            crate::crypto::AAD_AUTH_HEARTBEAT,
        )
        .unwrap();

        // /heartbeat 令牌不可跨端点重放到 /events 或 /auth
        assert!(verify_auth_cipher(&cipher, &key, crate::crypto::AAD_AUTH_EVENTS, &cache).is_none());
        assert!(verify_auth_cipher(&cipher, &key, crate::crypto::AAD_AUTH_HANDSHAKE, &cache).is_none());
        // 正确端点一次通过
        assert!(verify_auth_cipher(&cipher, &key, crate::crypto::AAD_AUTH_HEARTBEAT, &cache).is_some());
        // 二次重放被拦截
        assert!(verify_auth_cipher(&cipher, &key, crate::crypto::AAD_AUTH_HEARTBEAT, &cache).is_none());
    }

    #[test]
    fn broadcaster_replays_missed_messages_only_when_last_seq_positive() {
        let key = crate::crypto::generate_master_key();
        let key_arc = Arc::new(RwLock::new(key.clone()));
        let b = Broadcaster::new(key_arc, "win_test".to_string());
        b.broadcast_text("first");
        b.broadcast_text("second");

        assert_eq!(b.latest_seq(), 2);
        assert!(b.missed_frames_since(0, &key).is_empty());
        let missed = b.missed_frames_since(1, &key);
        assert_eq!(missed.len(), 1);
        assert_eq!(missed[0].0, 2);
        assert!(missed[0].1.starts_with("id: 2\ndata: "));

        b.disconnect_all_and_purge();
        assert!(b.missed_frames_since(1, &key).is_empty());
    }
}
