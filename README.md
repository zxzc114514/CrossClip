# CrossClip

轻量、低延迟的 Windows 与 Android 跨端纯文本剪贴板双向同步工具。专注字符、代码与链接流转（不支持图片与文件），支持局域网极速直连，也可按需配置自建公网 HTTPS 穿透，在任意 Wi-Fi 或 4G/5G 流量下保持无感互传。

## 下载与产物

前往 [Releases](https://github.com/zxzc114514/CrossClip/releases/latest) 获取最新版本（当前 `v1.4.1`）：

- **Windows 电脑端**：`CrossClip.exe` — Rust 原生单文件程序，免安装，常驻内存约 5~8 MB
- **Android 手机端**：`CrossClip.apk` — `v1.4.1`（`versionCode 22`，V2 签名，可直接覆盖安装旧版）

## 核心特性

### 1. 双通道无感切换（局域网优先 + 可选公网穿透）
- 默认采用纯局域网对等通信（UDP 广播自发现 + mDNS + 单点历史 IP 探测），**未配置公网地址时不经过任何第三方服务器**。
- 可按需在手机端与电脑端填入自己的 HTTPS 穿透域名（例如 Cloudflare Tunnel），监听 `Wi-Fi` 与 `4G/5G` 蜂窝流量切换：同局域网优先直连，跨网或切流量自动无缝切换至公网通道。
- 手机端启用 OkHttp 连接池复用与指数退避重连，心跳允许连续抖动 3 次再判定失活，发送失败自动安排公网应急补发与退避重试。

### 2. 免 Root 后台静默剪贴板同步
- **UID 2000 独立守护进程（`ClipShellDaemon`）**：手机开机并启动一次 Shizuku 后，自动拉起脱离父进程组的独立守护进程（监听 `127.0.0.1:18239`）。即便离开 Wi-Fi 导致系统关闭无线调试、Shizuku 退出，仍可维持后台剪贴板监听、读取与带回读强校验的写入。
- **移动端出站长连接**：由手机主动发起 SSE 长连接（服务端 15 秒心跳、客户端 35 秒读超时），规避定制 Android 系统息屏待机对入站 TCP 握手的拦截。
- **SHA-256 双向防回环**：双端均维护近期内容哈希环形队列，防止剪贴板互相反射死循环。

### 3. 轻量桌面端（Rust + Win32 原生）
- 全局命名互斥体 `Local\CrossClipSingleInstanceMutex` 防止多开与端口冲突。
- 基于 `AddClipboardFormatListener` 监听系统剪贴板变化，避让 15 ms 减少与办公软件、浏览器的锁竞争。
- 顶层无父隐藏窗口配合 `WM_QUERYENDSESSION` / `WM_ENDSESSION` 与 `SetConsoleCtrlHandler` 兜底，关机与注销即时退出不阻塞。
- 托盘菜单支持实时刷新局域网 IP、查看与复制公网通道地址、复制或重置 6 位 PIN 码、开关自动互传与开机自启。

### 4. 暖纸墨黑界面（v1.4.1）
- 采用暖纸底色 `#FAF9F5`、纯白细描边卡片与墨黑主按钮，适配浅色状态栏与导航栏。
- 配备定制双向回环多分辨率与 Android 8+ 自适应图标，并将低频保活设置与运行日志诊断收纳进折叠抽屉。

## 安全与隐私说明

- **默认局域网模式**：UDP 广播（`18234`）与 `/ping` 不暴露 PIN 或静态哈希；配对、心跳与 SSE 均校验带毫秒级时间戳的 AES-256-GCM 密文挑战令牌（5 分钟防重放窗口）。
- **启用公网穿透模式时**：
  - **剪贴板正文**：在离开手机或电脑前已使用 AES-256-GCM 端到端加密（密钥由 6 位 PIN 派生），中转/隧道服务商（如 Cloudflare）看不到剪贴板明文。
  - **元数据可见性**：公网反向代理或隧道节点仍可看到访问元数据（域名、访问时间、来源公网 IP、请求频率与大概的包大小）。
  - **公网暴露面收口**：经回环反向代理（`CF-Connecting-IP`）访问的 `/ping` 仅返回 `{"status":"ok"}`，不暴露主机名与设备指纹；`/auth`、`/heartbeat`、`/events`、`/sync` 对单 IP 连续 5 次鉴权失败锁定 5 分钟（返回 `429` + `Retry-After`）；SSE 携带 `X-Accel-Buffering: no` 防止代理缓冲；超过 2 MB 的请求体直接返回 `413` 且不计入失败次数。
  - **使用建议**：6 位数字 PIN 兼顾手输便利与日常防爆破，但不建议用于传输私钥、助记词或银行卡号等极高敏感信息，也不要将私人穿透域名公开传播。

## 快速上手

1. **启动电脑端**：双击 `CrossClip.exe`，右键右下角系统托盘即可查看并复制 6 位配对 PIN 码。
2. **安装并激活手机端**：安装 `CrossClip.apk`，按界面指引开启一次 Shizuku 授权（激活独立守护进程），并按需在折叠抽屉中开启后台省电无限制与自启动。
3. **局域网配对**：确保手机与电脑处于同一局域网，在 App 中输入电脑托盘显示的 6 位 PIN 码即可连接。
4. **（可选）配置公网穿透**：将自己的公网 HTTPS 隧道反向代理至电脑 `http://127.0.0.1:18236`，在手机端展开「公网穿透 / 手动地址设置」填入域名（如 `https://clip.example.com`）保存并连接；也可在电脑端 `config.json` 中写入 `"remote_url"` 字段，局域网首次握手时会自动下发给手机端。

## 工程目录结构

```text
CrossClip/
├── CrossClip.exe                           # Windows 桌面端单文件可执行程序
├── CrossClip.apk                           # Android 安装包 (v1.4.1 / versionCode 22)
├── README.md                               # 项目说明文档
├── LICENSE
├── docs/                                   # 协议与工程规范文档
│
├── rust_desktop/                           # Windows 桌面端 Rust 源码
│   ├── Cargo.toml
│   └── src/
│       ├── main.rs                         # 托盘菜单、单实例互斥、剪贴板监听与平滑关机
│       ├── server.rs                       # 多线程 HTTP/SSE、AES-GCM 鉴权与防爆破限流
│       ├── clipboard.rs                    # Win32 剪贴板读写
│       ├── crypto.rs                       # AES-256-GCM 与 SHA-256
│       ├── config.rs                       # 本地 config.json 读写与 remote_url 规范化
│       ├── ip_util.rs                      # 物理局域网 IP 提取（过滤虚拟网卡）
│       ├── udp_discovery.rs                # UDP 广播自动发现应答 (端口 18234)
│       └── mdns.rs                         # mDNS 服务广播
│
└── android/                                # Android 客户端 Kotlin 源码
    └── app/
        ├── build.gradle.kts                # v1.4.1 / versionCode 22 / Release 签名配置
        └── src/main/
            ├── AndroidManifest.xml         # 权限、前台服务、开机自启与图标配置
            ├── java/com/crossclip/app/
            │   ├── CrossClipApp.kt         # 全局 Application 入口
            │   ├── service/SyncForegroundService.kt  # 双通道调度、全网络监听与重连状态机
            │   ├── shizuku/                # ClipShellDaemon (UID 2000) 与双通道剪贴板读写
            │   ├── network/                # HttpUploader、SseClient、LanDiscovery、LocalHttpServer、NsdHelper
            │   ├── crypto/CryptoUtil.kt    # AES-256-GCM 与 SHA-256
            │   ├── receiver/               # 开机自启与选中文本分享入口
            │   ├── tile/SendClipTileService.kt # 快捷设置磁贴发送入口
            │   ├── util/                   # 权限引导与本地日志工具
            │   └── ui/MainActivity.kt      # 主控台界面与交互逻辑
            └── res/                        # 暖纸墨黑布局、主题、按钮与自适应图标资源
```
