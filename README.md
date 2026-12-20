# CrossClip

轻量、高安全、低延迟的 Windows 与 Android 跨端纯文本剪贴板双向同步工具。专注字符、代码与链接流转（不支持图片与文件），支持局域网极速直连与自建 HTTPS 公网穿透双通道无感切换，在同局域网、校园网大二层（`/16`）或 4G/5G 蜂窝流量下均能稳定互传。

## 下载与产物

前往 [Releases](https://github.com/zxzc114514/CrossClip/releases/latest) 获取最新版本（当前 **`v2.0.0`**）：

- **Windows 电脑端**：`CrossClip.exe` — Rust + Win32 原生单文件程序（约 `807 KB`），免安装，自带原生配对二维码弹窗，常驻内存约 `5~8 MB`
- **Android 手机端**：`CrossClip.apk` — `v2.0.0`（`versionCode 23`，V2 签名，内置纯离线二维码扫描，无 GMS 依赖）

> **v2.0.0 破坏性升级提示**：本版本彻底废除旧版 6 位数字 PIN，全面升级为 256-bit 密码学主密钥与 v2 端到端协议，**不兼容 v1.x 旧客户端**。请同时更新电脑端 `CrossClip.exe` 与手机端 `CrossClip.apk` 后重新扫码配对一次（电脑端启动会自动升级现有 `config.json` 并保留已配置的 `remote_url`）。

## 核心特性

### 1. 零手输扫码配对与 256-bit 端到端加密（v2 协议）
- **彻底告别 6 位数字 PIN**：桌面端使用操作系统 CSPRNG（`OsRng`）生成 **256-bit（32 字节 Base64URL）** 高熵主密钥，托盘双击或右键弹出原生 Win32 GDI 高清配对二维码（同步打包密钥、设备 ID、实时局域网 IP、端口与可选公网域名）。
- **三种零手输配对方式**：手机端支持纯离线竖屏 **扫码配对**、**一键粘贴 `crossclip://pair?v=2...` 链接**，以及点击聊天/浏览器中的 `crossclip://pair` Deep Link 直接唤起配对。
- **HKDF 域分离 + 端点/序列号 AAD 绑定**：通过 RFC 5869 `HKDF-SHA256` 从主密钥派生独立子密钥（鉴权挑战、剪贴板正文、握手响应互不混用），配合 `AES-256-GCM`、`POST:/auth` / `POST:/heartbeat` / `GET:/events` 端点 AAD 隔离与 Fail-Closed 一次性 Nonce 缓存，阻断重放与跨端点攻击。
- **Android 硬件级密钥保护**：主密钥保存在 Android Keystore 保护的 `EncryptedSharedPreferences` 中，应用禁用云备份与设备迁移（`allowBackup="false"` + `dataExtractionRules`），严禁静默明文落盘；复制配对链接时 Windows 端自动附加防 Win+V 剪贴板历史标记并在 30 秒后自动清空。

### 2. 公网引导 + 局域网无感升回（专治 `/16` 校园网与 AP 隔离）
- **优先物理局域网直连**：修复虚拟网卡过滤（自动排除 WSL `vEthernet`、VPN、Tailscale、Radmin 等虚拟网卡，优先排列真实 WLAN/有线网卡），Wi-Fi 下 1.5 秒内优先尝试局域网直连。
- **公网引导自动升回局域网**：跨网、切 4G/5G 流量或校园网屏蔽广播时秒切 HTTPS 公网穿透保通；`/auth` 鉴权通过后，电脑端通过端到端加密响应回传最新 `lan_ips`（公网代理节点不可见），手机在 Wi-Fi 下对这 1~3 个精准内网坐标并发单点探活（彻底废弃耗电且对 `/16` 无效的 `/24` 254-IP 盲扫），直连可达即静默热切回局域网，若遭遇 AP 隔离则安静停留公网不再耗电扫描。
- **断线秒级补发与重启自对齐**：桌面端维护近期 16 条（5 分钟内）同步环形缓冲，配合单调序号 `seq` 与每次启动随机生成的 `boot_id`，手机切网重连通过 `last_seq` 自动补齐错过的剪贴板，电脑重启也能自动重置基线不丢消息。

### 3. 免 Root 后台静默同步与低功耗设计
- **受 256-bit 双向鉴权保护的 UID 2000 守护进程**：手机开机启动一次 Shizuku 后拉起独立 `ClipShellDaemon`（监听 `127.0.0.1:18239`），脱离无线调试生命周期持续运行；主进程与守护进程间（`18237`/`18239`）通过 stdin 管道注入 256-bit 随机 `X-IPC-Token` 进行常量时间双向鉴权，手机端零局域网入站监听端口。
- **出站长连接零多余心跳**：由手机主动发起出站 SSE 长连接（服务端 15 秒 `: keepalive`，客户端 35 秒读超时），取消冗余的 15 秒应用层 HTTP 心跳与前台 1 秒 UI 轮询，大幅降低后台耗电与国产 ROM 查杀风险。
- **原生安卓交互细节**：顶部通道胶囊直显 `局域网直连 · 低延迟` / `公网加密 · 远程`（点击查看详情与 6 位密钥指纹）；控制中心快捷磁贴支持一键发剪贴板或直达扫码；电脑重置密钥后手机收到 `403` 仅发一次直达扫码页的提醒通知，不盲目重连撞限流。

### 4. 轻量桌面端（Rust + Win32 原生）
- 单实例互斥体 `Local\CrossClipSingleInstanceMutex` 防多开；剪贴板事件交由独立防抖线程处理，绝不阻塞 Win32 消息泵。
- 顶层无父隐藏窗口无条件放行 `WM_QUERYENDSESSION` / `WM_ENDSESSION` 及 `SetConsoleCtrlHandler`，关机注销瞬间退出不阻塞。
- 原生 GDI 配对二维码弹窗支持高对比度渲染、一键安全复制链接、一键重置密钥（旧设备立即断开并清空重放缓冲）及按 `ESC` 快速关闭。

## 安全与隐私边界

- **端到端加密范围**：所有剪贴板正文、鉴权挑战以及 `/auth` 返回的电脑名与 `lan_ips` 均在端侧完成 `HKDF-SHA256 + AES-256-GCM` 加密，**不对外发送剪贴板明文哈希**。启用公网穿透（如 Cloudflare Tunnel）时，中转边缘节点无法读取剪贴板正文与内网拓扑。
- **公网强制 HTTPS**：Android 端通过 OkHttp `NetworkInterceptor` 强制拦截所有非私有局域网 IP 的明文 `http://` 请求并禁用重定向跟随；桌面端与配对解析器均拒绝 `http://` 公网域名。
- **元数据可见性**：启用公网反向代理/隧道时，隧道服务商仍可观测访问元数据（域名、访问时间、来源公网 IP、请求频率与加密包字节数）。
- **公网暴露面收口**：经回环反代（校验合法 `IpAddr` 的 `CF-Connecting-IP`）访问 `/ping` 仅返回 `{"status":"ok","v":2}`；全接口移除 `CORS *` 并附带 `Cache-Control: no-store` 与 `X-Content-Type-Options: nosniff`；单 IP 连续 5 次失败锁定 5 分钟（`429` + 锁定条目抗驱逐保护）；有界工作池与请求体限长（认证 `16 KB`、同步 `2 MB`）。

## 快速上手

1. **启动电脑端**：双击 `CrossClip.exe`，双击托盘图标或右键点击 **「📱 显示配对二维码」**。
   - 若同局域网被 Windows 防火墙拦截（例如 Wi-Fi 处于专用网络），请在 Windows 防火墙放行 `CrossClip.exe` 的 TCP `18236` 与 UDP `18234` 入站规则。
2. **安装并激活手机端**：安装 `CrossClip.apk`，按界面指引授权一次 Shizuku（驻留独立守护进程），并按需在折叠抽屉中开启省电无限制与自启动。
3. **扫码一次配对**：点击手机端 **「扫码配对电脑」** 对准电脑屏幕二维码（或在电脑点击「复制配对链接」发送到手机后点击「粘贴配对链接」），即刻完成加密握手。
4. **（可选）配置公网穿透**：将自建 HTTPS 隧道（如 Cloudflare Tunnel）指向电脑 `http://127.0.0.1:18236`，在电脑端 `config.json` 中填写 `"remote_url": "https://你的域名"` 并重启 `CrossClip.exe`，重新扫码或握手后手机将自动同步公网地址并在跨网/流量下无缝切换。

## 工程目录结构

```text
CrossClip/
├── CrossClip.exe                               # Windows 桌面端单文件程序 (v2.0.0)
├── CrossClip.apk                               # Android 客户端安装包 (v2.0.0 / versionCode 23)
├── README.md                                   # 项目说明文档
├── LICENSE
├── docs/                                       # v2 协议规范与工程约束文档
│
├── rust_desktop/                               # Windows 桌面端 Rust 源码
│   ├── Cargo.toml
│   └── src/
│       ├── main.rs                             # 托盘菜单、异步防抖剪贴板监听、单实例与平滑关机
│       ├── qr_window.rs                        # 纯 Win32 GDI 高清配对二维码窗口
│       ├── server.rs                           # 有界多线程 HTTP/SSE v2、端点 AAD、防重放与断线补发
│       ├── crypto.rs                           # OsRng 256-bit 主密钥、RFC 5869 HKDF-SHA256 与 AES-256-GCM
│       ├── config.rs                           # 原子写入 config.json、HTTPS 强校验与配对 URI 构建
│       ├── clipboard.rs                        # Win32 剪贴板读写与防 Win+V 历史敏感复制
│       ├── ip_util.rs                          # 物理网卡优先提取（过滤 WSL/VPN 等虚拟网卡）
│       ├── udp_discovery.rs                    # UDP 广播自动发现应答 (端口 18234)
│       └── mdns.rs                             # mDNS 服务广播
│
└── android/                                    # Android 客户端 Kotlin 源码
    └── app/
        ├── build.gradle.kts                    # v2.0.0 / versionCode 23 / Keystore & 离线 ZXing 依赖
        └── src/
            ├── main/
            │   ├── AndroidManifest.xml         # Deep Link、禁备份、dataExtractionRules、前台服务与磁贴
            │   ├── java/com/crossclip/app/
            │   │   ├── crypto/CryptoUtil.kt    # 与 Rust 字节级一致的 HKDF-SHA256 + AES-256-GCM(AAD)
            │   │   ├── storage/PairingStore.kt # Keystore 加密存储、v2 URI 解析与本地 IPC Token 管理
            │   │   ├── network/                # HttpUploader、SseClient、LanDiscovery、LocalHttpServer、NsdHelper
            │   │   ├── service/SyncForegroundService.kt  # 双通道状态机、公网升回 LAN 与剪贴板引擎
            │   │   ├── shizuku/                # 双向 Token 鉴权 ClipShellDaemon (UID 2000) 与特权助手
            │   │   ├── ui/                     # MainActivity (事件驱动主控台) 与 QrScanActivity (离线扫码)
            │   │   ├── tile/SendClipTileService.kt       # 快捷设置磁贴联动
            │   │   ├── receiver/               # 开机自启与选中文本快捷发送
            │   │   └── util/                   # 私有目录运行日志与权限引导
            │   └── res/                        # 暖纸墨黑布局、扫码页布局、data_extraction_rules 与自适应图标
            └── test/                           # JVM 跨端加密向量与 v2 协议单元测试
```
