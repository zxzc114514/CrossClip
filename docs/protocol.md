# CrossClip v2 协议与加密规范

## 1. 端口与服务

| 端口 | 协议 | 绑定与用途 |
| :--- | :--- | :--- |
| `18234` | UDP | Windows 端局域网广播自发现应答（不含任何密钥或哈希） |
| `18236` | HTTP / SSE | Windows 端 v2 加密服务：`/ping`、`/auth`、`/heartbeat`、`/sync`、`/events` |
| `18237` | HTTP | Android 端纯回环（`127.0.0.1`）IPC 服务，强制 256-bit `X-IPC-Token` 鉴权 |
| `18239` | HTTP | Android UID 2000 `ClipShellDaemon` 纯回环（`127.0.0.1`）IPC 服务，强制 `X-IPC-Token` 鉴权 |
| — | mDNS | 服务类型 `_crossclip._tcp.local.`，仅绑定真实物理网卡 IP |

## 2. 配对 URI 格式

二维码与一键复制口令共用统一 URI：

```text
crossclip://pair?v=2&k=<master_key_b64url>&d=<device_id>&n=<name>&p=<port>&r=<https_remote_url>&l=<lan_ips>
```

- `v`：协议版本，固定为 `2`。
- `k`：32 字节（256-bit）`OsRng` 随机主密钥的无填充 Base64URL 编码（严格 43 字符）。
- `r`：可选公网穿透地址，两端均强制要求 `https://`，拒绝 `http://`。
- `l`：逗号分隔的最多 3 个真实物理私有网段 IPv4（过滤 WSL/VPN 虚拟网卡）。

## 3. 端到端加密与密钥派生（Rust & Kotlin 字节级一致）

```text
master_key = base64url_no_pad_decode(secret_key)      # 严格 32 字节
prk        = HMAC-SHA256("CrossClip-v2-HKDF-Salt", master_key)
K_auth     = HMAC-SHA256(prk, "crossclip-v2-auth" || 0x01)
K_clip     = HMAC-SHA256(prk, "crossclip-v2-clip" || 0x01)
K_resp     = HMAC-SHA256(prk, "crossclip-v2-resp" || 0x01)

ciphertext = base64(iv_12B || AES-256-GCM(subkey, iv_12B, plaintext, aad))
```

### AAD 域隔离矩阵

| 场景 | 子密钥 | AAD |
| :--- | :--- | :--- |
| `POST /auth` 鉴权挑战 | `K_auth` | `crossclip:v2:auth:POST:/auth` |
| `POST /heartbeat` 探活 | `K_auth` | `crossclip:v2:auth:POST:/heartbeat` |
| `GET /events` SSE 建连 | `K_auth` | `crossclip:v2:auth:GET:/events` |
| `/auth` 密文响应 `encrypted_info` | `K_resp` | `crossclip:v2:resp` |
| `POST /sync` 手机上行剪贴板 | `K_clip` | `crossclip:v2:clip:<sender_id>` |
| `GET /events` 电脑下行 SSE 帧 | `K_clip` | `crossclip:v2:sse:<sender_id>:<seq>` |

## 4. Windows 端 HTTP 端点（端口 `18236`）

所有响应均移除 `CORS *`，统一返回 `Cache-Control: no-store` 与 `X-Content-Type-Options: nosniff`。

| 路径 | 方法 | 说明 | 请求 / 响应要点 |
| :--- | :--- | :--- | :--- |
| `/ping` | `GET` | 最小健康探针 | 局域网返回 `{"status":"ok","v":2,"device_name":...,"device_id":...,"http_port":...}`；经回环反代（合法 `CF-Connecting-IP`）仅返回 `{"status":"ok","v":2}` |
| `/auth` | `POST` | v2 密文挑战握手 | Body `{"auth_cipher":"..."}`（内含 `ts` 与 16B `nonce`，±120s + Fail-Closed NonceCache）；成功返回 `encrypted_info`（端到端加密回传 `lan_ips`、`remote_url`、`latest_seq`、`boot_id`、`challenge_nonce`、`server_ts`） |
| `/heartbeat` | `POST` | 按需连通性探活 | 仅在网络切换怀疑半开时调用，校验 `AAD_AUTH_HEARTBEAT` 挑战 |
| `/events` | `GET` | 移动端出站 SSE 长连接 | 头 `X-Auth-Cipher`（`AAD_AUTH_EVENTS`）与可选 `?last_seq=<N>` / `Last-Event-ID`；每 15 秒发 `: keepalive`，支持最近 16 条（5 分钟内）断线补发 |
| `/sync` | `POST` | 手机上行加密剪贴板 | Body `{"v":2,"sender_id":"...","encrypted":"..."}`（不传明文 `hash`），密文内嵌 `text`、`ts`、`nonce` |

## 5. 双通道状态机与重连策略

1. **Wi-Fi 启动/切换**：并发单点探测历史 IP 与轻量 UDP 广播，1.5 秒内未命中自动切入 HTTPS 公网通道保通。
2. **公网引导升回局域网**：公网 `/auth` 鉴权通过后解密出电脑实时 `lan_ips`，若手机当前在 Wi-Fi 下则逐个单点探活；任一可达即静默热切回局域网，全部不可达（如 AP 隔离）则标记当前网络周期不再探测，安静停留高加密公网通道。
3. **防伪造与限流恢复**：局域网明文 HTTP 返回 `403`/`429` 且配置了 HTTPS `remote_url` 时，先交由可信 HTTPS 通道二次核实，防止同网段伪造锁死；真 `429` 锁定 5 分钟后自动解冻恢复。
