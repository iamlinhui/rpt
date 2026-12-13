# RPT v2.8.3

本次发布聚焦 **HTTP 流式反向代理重构**、**三层监控统计与 Dashboard 重设计**、**安全加固（反序列化 / TLS / 鉴权）**、**会话生命周期与选路并发优化**，以及 **Go 客户端与桌面端稳定性修复**。

## ✨ 新特性

- **HTTP 反向代理流式解码与连接池跨域名复用**（Java 服务端）
  `HttpApplication` 与 `RequestHandler` 改为常驻 `HttpRequestDecoder` 流式解码 + 统一 `ByteBuf` 出站，取消原 `8MB` 请求体聚合上限，支持任意大小请求体与 Keep-Alive 长连接复用；后端会话 ID（`sessionId`）与前端连接解耦，支持同一连接池跨域名平滑切换并重新走 Host 路由与 `AuthGuard` 鉴权，仅在 `Upgrade` 协议升级时移除解码器切为纯字节透传；后端建连失败或超时分别返回 `502 Bad Gateway` 与 `504 Gateway Timeout`。
- **SOCKS5 延迟应答**（Java 服务端）
  `Socks5Handler` 改为等待内网客户端返回 `TYPE_CONNECTED` ACK 后再向外部回复 `SUCCESS` 并移交 `TcpHandler`；目标建连失败或超时准确返回 `FAILURE` / `TTL_EXPIRED`。
- **同 `clientKey` 闪断重连安全踢旧**（Java 服务端）
  `RegisterExecutor` 新增注册配置预校验与同 `clientKey` 冲突端口/域名安全抢占机制，先有序释放冲突旧端口/域名再完成新会话绑定，解决客户端网络闪断重连时受限于旧会话心跳超时的问题。
- **三层流量监控与新版 Dashboard**（Java 服务端）
  - 重构 `TrafficStatsCache`：基于无锁 `RingWindow` / `TrafficMeter` / `SessionCounter`，支持**全局、在线客户端、代理规则**（区分 `TCP` / `UDP` / `SOCKS5` / `HTTP`）三层流量、实时流速、会话数与健康事件（建连失败、背压触发、鉴权拒绝）统计及最近 2 分钟吞吐趋势，在线客户端及规则统计在客户端断开后立即清理以保持内存恒定。
  - 重设计零外部依赖 `dashboard.html`：精简顶栏端口徽章与刷新周期控制（`2s` / `5s` / `暂停`），新增全服 KPI 卡片、自适应等比 SVG 实时吞吐趋势图、支持协议筛选/关键字搜索/多维排序的「代理规则」与「在线客户端（含共享隧道分布与可写状态）」双视图，所有动态输出统一做 HTML 转义。
- **可选 Linux Native Epoll 与外部文件系统证书路径**（Java）
  新增 `TransportFactory`（自动检测并在可用时启用 `netty-transport-native-epoll`，否则回退 NIO）与 `ResourceUtils`（证书加载优先读取文件系统路径，找不到再回退 classpath 资源）。
- **UDP 多级配额与待建连超时**（Java 服务端）
  新增 `UdpSessionQuota` 及单端口/全局会话上限、单会话/单端口/全局待建连缓冲上限，以及待建连超时回收机制。
- **Windows 安装包自动化发布与桌面端检查更新**（GitHub Actions + Go 桌面端）
  将 [Reverse Proxy Tool.iss](doc/Reverse%20Proxy%20Tool.iss) 纳入 Release 工作流，随发布自动产出 `rpt-desktop-<version>-windows-setup.exe` 安装包（统一安装文件名为 `rpt-desktop.exe` 以支持平滑覆盖升级并保留配置）；桌面端新增启动静默检查、顶栏/托盘/关于页手动检查更新、更新日志展示、分块进度下载与分平台安装引导（Windows Inno Setup 自动静默升级并重启、macOS 打开 DMG、Linux 原子替换重启）。

## 🔒 安全加固

- **Protostuff 反序列化白名单与帧长度防护**（Java + Go）
  移除 `ProtostuffDataInputStream` 中的任意 `Class.forName`，固定并校验目标类型为 `Meta.class` 且强制 UTF-8 编码；Java `MessageDecoder` 与 Go `DecodeMessage` 补齐 `metaLength` 负值/越界与帧头合法性校验。
- **Go 客户端服务端 TLS 证书链校验**（Go）
  `LoadTLSConfig` 严格校验 CA PEM 有效性，在保留 `InsecureSkipVerify: true`（兼容无 SAN 的内置服务端证书）的同时增加 `VerifyPeerCertificate` 回调，强制校验证书链与有效期。
- **Dashboard 与桌面端安全修复**（Java + Go）
  移除 `DashboardHandler` 的 `Access-Control-Allow-Origin: *` 响应头并修复空密码拼接成 `"null"` 的缺陷；`rpt-desktop-go` 配置文件写入权限由 `0644` 收紧为 `0600`。

## 🐛 修复

- **服务端会话归属校验与竞态修复**（Java）
  - `RegisterExecutor.completeRegistration` 改为先写入 `ServerChannelCache` 与通道属性再 `writeAndFlush(TYPE_AUTH)`，消除客户端收包后立即建隧道导致的 `serverId` 竞态。
  - `ConnectedExecutor` 对 `Server.PROXY` 使用跨隧道原子 `compareAndSet`，防止重复 ACK 覆盖隧道与计数翻倍；`DisconnectedExecutor` 补齐 `meta` 判空并支持 HTTP 建连失败转发；`ServerChannelCache` 按通道条件移除域名防止抢占时误删新会话；`IpCountryFilter` 初始化加锁确保并发安全。
- **客户端死隧道/死控制通道泄漏与认证退出策略**（Java + Go）
  - Java/Go 客户端在 `TcpHandler` / `UdpHandler` 建连完成时校验控制通道与共享隧道存活，失效时及时关闭本地连接并回滚。
  - 客户端收到 `"Invalid client key"` 等致命认证拒绝时立即停止重连，非致命拒绝采用指数退避重试。
  - Go 客户端修复 `Run()`/`stopped`/`resetDelay` 数据竞争、HTTP 未知域名主动回 `TypeDisconnected`、UDP 会话 65535B 读缓冲与直写逻辑（避免 32KB 截断及排空时 `ChannelBuf` 空指针）。
- **桌面端并发读写与默认配置修复**（Go）
  `rpt-desktop-go` 为配置读写访问器补齐 `sync.Mutex` 锁与 `Start()` 配置切片深拷贝；`UpdateProxyConfig` 为非 `SOCKS5` 规则补全默认 `localIp` `"127.0.0.1"`。
- **TCP 超时兜底与事件循环收敛**（Java）
  纯 TCP 代理端口补齐 `IdleStateHandler` 空闲超时与建连 ACK 超时；收敛 `RegisterExecutor` 及客户端 `ConnectedExecutor` 的共享 `EventLoopGroup` 并纳入优雅停机。

## 🔧 改进

- **隧道池最少连接选路与代际隔离**（Java + Go）
  Java `TunnelPool` 改为“可写优先 + 最少活跃会话”选路并隔离旧控制会话的补连任务；Go `tunnel.Pool` 追踪单隧道活跃会话负载并按“最少连接 + 轮询”选路。
- **转发链路性能与负载精简**（Java + Go）
  全链路统一开启 `TCP_NODELAY`；`ChannelBuffer.doDrain()` 改为批量 `write` + 单次 `flush`；UDP 收发小包采用紧凑拷贝避免钉住 64KB 接收缓冲；剥离业务帧（`TYPE_DATA`、客户端 `TYPE_CONNECTED` ACK、`TYPE_DISCONNECTED`）上的冗余 `RemoteConfig`。

## ⚙️ 配置变更

| 配置项 | 位置 | 默认值 | 说明 |
|--------|------|--------|------|
| `tcpIdleTimeout` | server.yml | `600` | 纯 TCP/SOCKS5 转发通道空闲断开超时（秒） |
| `tcpConnectTimeout` | server.yml | `10` | TCP / HTTP / SOCKS5 等待客户端建连 ACK 超时（秒） |
| `udpConnectTimeout` | server.yml | `10` | UDP 虚拟会话等待客户端建连 ACK 超时（秒） |
| `udpMaxSessionsPerPort` | server.yml | `1024` | 单个 UDP 映射端口允许的最大并发会话数 |
| `udpMaxSessionsTotal` | server.yml | `4096` | 服务端全部 UDP 端口共享的最大并发会话总数 |
| `udpMaxBufferedPackets` | server.yml | `128` | 单个 UDP 会话在代理建连前的最大缓冲包数 |
| `udpMaxBufferBytesPerSession` | server.yml | `262144` | 单个 UDP 会话在代理建连前的最大缓冲字节数（256KB） |
| `udpMaxBufferBytesPerPort` | server.yml | `8388608` | 单个 UDP 端口在代理建连前的最大缓冲字节数（8MB） |
| `udpMaxBufferBytesTotal` | server.yml | `67108864` | 服务端全部 UDP 端口待建连缓冲总上限（64MB） |
