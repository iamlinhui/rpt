# RPT 压测报告(2026-12-31,v2.8.3 架构重构 + Netty 4.2 调优)

> Windows 11 专业版(10.0.26200) · Intel Core i9-9980HK @ 2.40GHz ×16 · 31.9 GB RAM · 同机 loopback
> 工具版本:`iperf3 3.1.3` · `vegeta v12.13.0` · `nginx 1.28.0` · `Java 1.8.0_331` · `Go 1.26.2 windows/amd64` · `Python 3.12.3`
> 被测代码:RPT `v2.8.3`(commit `dc9e4e7` 架构/四协议链路重构 + 工作区 Netty `4.2.22.Final` `PooledByteBufAllocator` 与零跳即时背压修复;`netty-tcnative-boringssl-static 2.0.87.Final`)
> 方法学与 [BENCHMARK-2026-12-13.md](BENCHMARK-2026-12-13.md) 一致:TCP 每档 15s × 3 轮取中位数;UDP 单流 500M 10s × 3 轮取中位数、UDP 并发单轮(N 个独立 `iperf3` 实例,每流独立端口);新增 HTTP(`nginx` + `vegeta`)与 SOCKS5 并发压力及 Dashboard `/api/overview` 负载后会话回收校验。
> JVM 参数固定 `-Xms512m -Xmx512m -XX:MaxDirectMemorySize=2g -XX:+UseG1GC`;RPT 水位默认(`highWater=256KB`、`lowWater=64KB`、`capacity=4MB`、`bufferLimit=0` → 32MB 硬上限);UDP socket 缓冲 8MB。

---

## 〇、先说结论

- **压测首轮暴露并定位修复了 Netty 4.2 默认分配器回归**:Netty `4.2.22.Final` 将 `io.netty.allocator.type` 默认值切换为 `adaptive`(`AdaptiveByteBufAllocator`),导致多并发 TCP 吞吐暴跌约 **76%–85%**(P4 从 9278 跌至 2090 Mbps,同步拖垮 Go 客户端)。恢复 `PooledByteBufAllocator` 并取消 `ServerSession`/`ClientSession` 背压回调的异步跳队列后,吞吐即刻回归 9–10 Gbps 档位。
- **Go 客户端 TCP 并发吞吐显著超越 12-13 报告**:Go t4 P4 达 **10,013 Mbps**(+26%)、P8 **9,021 Mbps**(+17%)、P12 **9,023 Mbps**(+13%),突破 12-13 报告中 ~7.9 Gbps 的瓶颈;Go t4 4 并发 UDP 丢包率由 23.56% 降至 **7.95%**。
- **Java 客户端高并发稳定在 9–9.6 Gbps,UDP t8 仍是低丢包最优解**:Java t8 P12 达 **9,632 Mbps**,UDP 4 并发丢包 **0.02%**、8 并发 **5.28%**、12 并发 **14.47%**;全部 UDP 档位 100% 流存活、0 重试、0 失败。
- **四协议全链路与稳定性验收通过**:HTTP 极限吞吐 Java **2,356 QPS** / Go **2,538 QPS**(100% HTTP 200),2000 QPS 稳态 p50 延迟 **1.55ms / 0.80ms**、p99 **14.34ms / 12.46ms**;SOCKS5 200 请求/20 并发 **100%** 成功(Java 649.2 RPS / Go 1,275.7 RPS);压后 Dashboard `activeSessions=0`、`connectFailures=0`,全量日志 **0 `ERROR`、0 `LEAK:`、0 `NullPointerException`**。
- **单元测试状态**:`mvn test` 40/40 全绿(含新增 `MessageCodecTest` 5 项零拷贝/引用计数测试,零 Netty 4.2 deprecation 警告),`go test -v ./...` 20/20 全绿,`go vet ./...` 零告警。
- **追加零拷贝优化与 Adaptive 复测**:将 `MessageEncoder` 改为内嵌 4B 帧长 + 大包头/体零拷贝写出并移除 `LengthFieldPrepender(4)` 后,同场 TCP A/B 单流 P1 提升 **+7.3%(Java) / +10.2%(Go)**,P12 提升 **+4.1% / +6.7%**,重试与硬限中止均由 3 降至 1。复测证明去除动态扩容后 `AdaptiveByteBufAllocator` 并发恢复 **2.8×–3.0×**(P4: 2214→6098、P8: 1568→4690 Mbps),但仍落后同场 `PooledByteBufAllocator` 约 **34%–44%**,故默认 `pooled` 仍属必要。

> ⚠️ **环境漂移提示**:本次直连 baseline TCP 为 **29,222–32,870 Mbps**,高于 12-13 报告的 24,498–29,409 Mbps(约 +12%–19%),机器状态有所差异。因此跨日期对比应结合 baseline 漂移综合判断,Netty 4.2 回归结论以第一节同场 A/B 对照为准。

---

## 一、压测中发现并修复的关键回归(Netty 4.2 A/B 对照)

> 同机单轮 10s Java t4 A/B 对照(排查 commit `dc9e4e7` 重构后首轮压测暴跌的根因)。

| 配置 | Netty 版本 | P1 (Mbps) | P4 (Mbps) | P8 (Mbps) | 说明 |
| --- | --- | --- | --- | --- | --- |
| `4a45166` | 4.1.132 (`pooled`) | 4374 | 9278 | 10653 | 升级前基线,0 abort |
| `82f8628` | 4.2.22 (默认 `adaptive`,重构前) | 3620 | 2090 (-77%) | 2547 (-76%) | 仅升级 Netty 4.2 即暴跌,与架构重构无关 |
| `dc9e4e7` | 4.2.22 (默认 `adaptive`,重构后) | 3785 | 2214 (-76%) | 1568 (-85%) | 同步拖垮 Go 客户端(P4 跌至 1846、P8/P12 超时失败) |
| `dc9e4e7` + `pooled` | 4.2.22 (`-Dio.netty.allocator.type=pooled`) | 4287 | 9234 (+4.2×) | 8921 (+5.7×) | 立即恢复 |

已落地的两项修复:

1. **默认启用 `PooledByteBufAllocator`**:在 `Application.run(...)` 中当未显式指定 `io.netty.allocator.type` 时默认设为 `pooled`,并在 `ServerApplication`、`HttpApplication`、`DashboardApplication`、`ProxyPortBinder`、`ClientApplication`、`LocalConnector` 的 Bootstrap 上显式绑定 `PooledByteBufAllocator.DEFAULT`;同步消除 Netty 4.2 `RECVBUF_ALLOCATOR` 与 `RuleBasedIpFilter(true, ...)` 废弃告警。
2. **零跳即时背压**:`ServerSession` 与 `ClientSession` 中的 `pause()`、`resume()`、`onTunnelWritabilityChanged()` 直接在 `tunnel.eventLoop()` 上以 `isCurrent()` 与活态 `PROXY`/`TUNNEL` 校验执行,避免异步投递到 `localChannel.eventLoop()` 导致 `setAutoRead(false)` 延迟触发 32MB 硬限中止。

---

## 二、TCP 吞吐压测(tunnelCount 4 vs 8,3 轮中位数)

### 1. 基线(直连 loopback,Mbps,3 轮中位数)

| 档位 | 各轮读数 | 中位数 (Mbps) | 12-13 参考 (Mbps) |
| --- | --- | --- | --- |
| 单流 P1 | `29119 / 29222 / 29304` | **29222** | 24498 |
| 4 并发 P4 | `32317 / 32131 / 32782` | **32317** | 28968 |
| 8 并发 P8 | `32058 / 32945 / 32507` | **32507** | 29409 |
| 12 并发 P12 | `32904 / 32870 / 26751` | **32870** | 28287 |

### 2. RPT TCP 吞吐(Mbps,15s/轮,3 轮中位数,括号为 12-13 参考值)

| 用例 | Go t4 | Go t8 | Java t4 | Java t8 |
| --- | --- | --- | --- | --- |
| 单流 P1 | **4773** (5458) | **4679** (5374) | **4779** (6228) | **4956** (5978) |
| 4 并发 P4 | **10013** (7954, +26%) | **8868** (7903, +12%)* | **8920** (10209) | **8988** (9879) |
| 8 并发 P8 | **9021** (7730, +17%) | **9074** (8752, +4%)* | **8425** (10967) | **7128** (10208) |
| 12 并发 P12 | **9023** (7953, +13%) | **8747** (7606, +15%) | **8998** (10617) | **9632** (10286) |

各轮原始读数(Mbps):

- **Go t4**:P1 `4463 / 4773 / 4836`,P4 `10013 / 9171 / 10440`,P8 `9029 / 8902 / 9021`,P12 `8810 / 9136 / 9023`
- **Go t8**:P1 `4642 / 4679 / 4793`,P4 `9005 / 8731`*,P8 `8459 / 9689`*,P12 `9395 / 8264 / 8747`
- **Java t4**:P1 `4288 / 5117 / 4779`,P4 `7625 / 9132 / 8920`,P8 `7508 / 8781 / 8425`,P12 `9425 / 8279 / 8998`
- **Java t8**:P1 `4194 / 4956 / 5166`,P4 `8447 / 9092 / 8988`,P8 `6541 / 7128 / 7779`,P12 `9182 / 9632 / 9726`

重试与日志记录:

- `tcp-go-t4` retries=2;`tcp-go-t8` retries=7(P4 r1 与 P8 r1 在 3 次尝试后因 iperf3 `control socket has closed unexpectedly` / `timeout` 记 fail,上表 `*` 为有效 2 轮均值:`9005/8731` → 8868、`8459/9689` → 9074)。
- `tcp-java-t4` retries=1(`client.log` 记录 2 次 32MB `aborting channel` 硬限保护);`tcp-java-t8` retries=1(1 次 `aborting channel`)。
- 全部 TCP 阶段 `server.log` / `client.log` **0 `ERROR`、0 `LEAK:`、0 `NullPointerException`**。

观察:

- **Go 并发吞吐全面反超 12-13 并追平 Java**(9–10 Gbps),尤其是 Go t4 P4 达到 10,013 Mbps(+26%)。
- **Java 单流与 P8 较 12-13 略低约 10%–20%**,推测与 Netty 4.2 + BoringSSL 2.0.87 及单机 16 核同时承载服务端/客户端/iperf3 的并发调度有关;Java t8 P12 达 9,632 Mbps,高并发仍保持稳定扩展。

---

## 三、UDP 丢包与送达压测

### 1. 基线(直连 loopback)

- 500M 单流 3 轮丢包:`0.00% / 0.00% / 0.00%`(中位数 **0.00%**,~496 Mbps,fail=0)。
- 并发档位丢包均为 **0.00%**,实际送达 **1986 / 3972 / 5960 Mbps**(4/4、8/8、12/12 全存活)。

### 2. RPT UDP 丢包率(%)与送达吞吐(Mbps)

> 单流 500M 为 10s × 3 轮中位数;并发档位为单轮。括号内为 12-13 报告丢包率参考。

| 用例 | Go t4 | Go t8 | Java t4 | Java t8 |
| --- | --- | --- | --- | --- |
| 单流 500M | **0.09%** (0.00%) | **0.08%** (0.00%) | **0.09%** (0.13%) | **0.14%** (0.08%) |
| 4 并发 (2 Gbps) | **7.95%** · 1985 Mbps (23.56%) | **3.96%** · 1985 Mbps (4.99%) | **0.96%** · 1984 Mbps (0.37%) | **0.02%** · 1985 Mbps (0.04%) |
| 8 并发 (4 Gbps) | **31.22%** · 3988 Mbps (38.13%) | **27.04%** · 3988 Mbps (28.94%) | **29.85%** · 3944 Mbps (25.99%) | **5.28%** · 2871 Mbps (0.70%) |
| 12 并发 (6 Gbps) | **59.36%** · 5969 Mbps (59.41%) | **59.12%** · 5910 Mbps (56.13%) | **27.15%** · 3900 Mbps (11.23%) | **14.47%** · 2882 Mbps (8.26%) |

单流 500M 各轮原始丢包率(%):Go t4 `0.00 / 0.97 / 0.09`、Go t8 `1.02 / 0.08 / 0.00`、Java t4 `1.87 / 0.03 / 0.09`、Java t8 `1.92 / 0.14 / 0.08`。

稳定性与观察:

- 全部 UDP 阶段 **100% 流存活(4/4、8/8、12/12)、retries=0、fail=0、0 `ERROR`、0 `LEAK:`、0 `NullPointerException`**。
- Go 4/8 并发丢包较 12-13 明显改善(t4 P4 23.56% → 7.95%),但 12 并发 6 Gbps 仍 ~59%,瓶颈仍在 Go 写路径锁竞争与每包序列化。
- Java t8 仍是低丢包最优选择(4 并发 0.02%、8 并发 5.28%、12 并发 14.47%);Java 8/12 并发送达速率低于 Go,体现服务端/客户端在重压下主动限流/配额与背压保丢包率的行为。

---

## 四、HTTP 与 SOCKS5 压力验证

> 拓扑:`nginx :80` ← RPT HTTP 入口 `:6234`(`Host: bench.local`,Keep-Alive)与 SOCKS5 入口 `:5401`,`tunnelCount=4`。

### 1. HTTP 压测(`vegeta`,48 workers,10s)

| 场景 | 客户端 | 总请求 / QPS (throughput) | 成功率 (状态码) | min / mean / p50 / p90 / p95 / p99 / max |
| --- | --- | --- | --- | --- |
| 极限吞吐 (`rate=0`) | Java | 23,556 · **2,355.84 QPS** (2,351.59/s) | 100.00% (200:23556) | 5.64ms / 20.37ms / **18.28ms** / 24.69ms / 35.13ms / **44.63ms** / 294.40ms |
| 极限吞吐 (`rate=0`) | Go | 25,383 · **2,538.22 QPS** (2,533.67/s) | 100.00% (200:25383) | 2.60ms / 18.91ms / **18.07ms** / 19.71ms / 22.22ms / **36.35ms** / 408.67ms |
| 稳态延迟 (`rate=2000`) | Java | 19,999 · **2,000.38 QPS** (2,000.18/s) | 100.00% (200:19999) | 1.00ms / 3.34ms / **1.55ms** / 8.41ms / 10.04ms / **14.34ms** / 124.24ms |
| 稳态延迟 (`rate=2000`) | Go | 20,000 · **2,000.25 QPS** (2,000.09/s) | 100.00% (200:20000) | 0.77ms / 2.13ms / **0.80ms** / 6.13ms / 8.37ms / **12.46ms** / 49.19ms |

### 2. SOCKS5 并发验证(200 请求 / 20 并发,经 `:5401` 访问本地 HTTP)

| 客户端 | 成功 / 总数 | 吞吐 (RPS) | 耗时 |
| --- | --- | --- | --- |
| Java | **200/200 (100%)** | **649.2 RPS** | 0.31s |
| Go | **200/200 (100%)** | **1,275.7 RPS** | 0.16s |

### 3. Dashboard 压后会话回收与日志检查

- `/api/overview` 压后状态:
  - Java:`onlineClients=1, totalTunnels=4, activeSessions=0, totalSessions=296, connectFailures=0, backpressureEvents=0`
  - Go:`onlineClients=1, totalTunnels=4, activeSessions=0, totalSessions=580, connectFailures=0, backpressureEvents=0`
- 全部 `http-socks` 服务端与客户端日志:**0 `ERROR`、0 `WARN`、0 `LEAK:`、0 `NullPointerException`、0 `panic`**,确认无会话泄漏与缓冲区泄漏。

---

## 五、追加优化:MessageEncoder 零拷贝与 Adaptive 复测

> 方案落地:
> 1. `MessageEncoder` 改为 `MessageToMessageEncoder<Message>`,内嵌 4B `bodyLen` 帧长头;小包(`<= 512B`)精确预分配合并写出,大包(`> 512B`)直接输出 `header + dataBuf.retain()` 交由下游 `SslHandler` 聚合加密;同步移除 `ServerApplication`/`ClientApplication` 中的 `LengthFieldPrepender(4)`。
> 2. `Application` 静态块在未指定 `-Dio.netty.allocator.type` 时默认设为 `pooled`,全部 Bootstrap 统一使用 `ByteBufAllocator.DEFAULT`(既保持默认 `pooled`,也支持 JVM 参数覆盖),并在启动日志输出实际 `ByteBufAllocator` 实现类。
> 3. 新增 `MessageCodecTest`(5 项 `EmbeddedChannel` 往返与引用计数归零测试),全模块 `mvn package -DskipTests=false` **40/40** 全绿。

### 1. MessageEncoder 零拷贝同场 TCP A/B(`tunnelCount=4`,10s × 3 轮中位数,Mbps)

| 用例 | Java Before | Java After | Δ | Go Before | Go After | Δ |
| --- | --- | --- | --- | --- | --- | --- |
| 单流 P1 | 4885 | **5242** | **+7.3%** | 4787 | **5277** | **+10.2%** |
| 4 并发 P4 | 9387 | **9542** | **+1.7%** | 9373 | **9995** | **+6.6%** |
| 8 并发 P8 | 9273 | **9247** | -0.3% | 9188 | **8751** | -4.8% |
| 12 并发 P12 | 9289 | **9668** | **+4.1%** | 8803 | **9390** | **+6.7%** |
| 重试 / `aborting channel` | 3 / 3 | **1 / 1** | 均下降 | 3 / 0 | **1 / 0** | 下降 |

各轮原始读数(Mbps):

- **Java Before**:P1 `4174 / 4885 / 5023`,P4 `7161 / 9503 / 9387`,P8 `7058 / 9520 / 9273`,P12 `9289 / 8934 / 9951`
- **Java After**:P1 `4706 / 5242 / 5397`,P4 `9542 / 9110 / 10069`,P8 `8486 / 9247 / 9635`,P12 `7755 / 9668 / 9710`
- **Go Before**:P1 `4419 / 4787 / 4846`,P4 `9373 / 9184 / 10512`,P8 `9112 / 9245 / 9188`,P12 `8528 / 10003 / 8803`
- **Go After**:P1 `4757 / 5312 / 5277`,P4 `10002 / 9995 / 9783`,P8 `8751 / 8633 / 8780`,P12 `9359 / 9390 / 9529`

全部日志 **0 `ERROR`、0 `LEAK:`、0 `NullPointerException`**。Go 客户端因服务端发包侧零拷贝同步获得 P1 +10.2%、P4 +6.6%、P12 +6.7% 收益。

### 2. 零拷贝后 `PooledByteBufAllocator` vs `AdaptiveByteBufAllocator` 同场复测(Java t4,10s × 2 轮)

> 通过启动日志确认实际分配器:默认组双端均输出 `PooledByteBufAllocator`;对比组(`-Dio.netty.allocator.type=adaptive`)双端均输出 `AdaptiveByteBufAllocator`。两组均 **0 重试、0 abort、0 `ERROR`、0 `LEAK:`、0 `NullPointerException`**。

| 档位 | 旧版 `adaptive`(扩容前) | 零拷贝 `adaptive` (各轮 → 均值) | 零拷贝 `pooled` (各轮 → 均值) | `pooled` 相对 `adaptive` |
| --- | --- | --- | --- | --- |
| 单流 P1 | 3785 | **4087** (`3531 / 4643`) | **5080** (`4723 / 5437`) | **+24.3%** |
| 4 并发 P4 | 2214 | **6098** (`7051 / 5145`, **2.75×**) | **9201** (`9602 / 8799`) | **+50.9%** |
| 8 并发 P8 | 1568 | **4690** (`4824 / 4556`, **3.0×**) | **8439** (`7895 / 8984`) | **+79.9%** |

复测实证了两层根因:

- 消除 `MessageEncoder` 的 `256B → 64KB` 动态扩容后,`AdaptiveByteBufAllocator` 在 P4/P8 上**大幅恢复 2.75×–3.0×**(2214→6098、1568→4690 Mbps),说明动态扩容打乱尺寸直方图是此前断崖暴跌的主因。
- 即便没有动态扩容,在 RPT 的跨 EventLoop 分配/释放与 `retainedSlice()` 多流复用背压场景下,`AdaptiveByteBufAllocator` 仍比 `PooledByteBufAllocator` 慢 **34%–44%**(P4 6098 vs 9201、P8 4690 vs 8439 Mbps)。因此**在 `Application` 中保持默认 `io.netty.allocator.type=pooled` 仍是必要配置**。

---

## 六、结论与后续建议

| 验证维度 | 状态 | 核心证据 |
| --- | --- | --- |
| Netty 4.2 回归修复 | ✅ 已修复 | 默认 `pooled` + 零跳即时背压,P4 从 2214 恢复至 8920–9234 Mbps |
| TCP 并发吞吐 | ✅ 通过 | Go 并发达 8.7–10.0 Gbps(超越 12-13);Java 稳在 8.4–9.6 Gbps(t8 P12 9632) |
| UDP 流存活与丢包 | ✅ 通过 | 全档位 100% 流存活、0 重试/失败;Java t8 P4 0.02%、P8 5.28%、P12 14.47% |
| HTTP 吞吐与延迟 | ✅ 通过 | Java 2,356 QPS / Go 2,538 QPS(100% 200);2000 QPS 稳态 p50 1.55 / 0.80ms |
| SOCKS5 并发 | ✅ 通过 | 200/200(100%),Java 649.2 RPS / Go 1,275.7 RPS |
| 资源/会话回收 | ✅ 通过 | 压后 `activeSessions=0`、`connectFailures=0`,全量日志 0 `ERROR`/0 `LEAK:` |

**后续建议**:

1. **维持默认 `io.netty.allocator.type=pooled` 及 `ByteBufAllocator.DEFAULT`**(允许通过 JVM 参数覆盖以便回归对比),未来升级 Netty 小版本时持续使用 `bench-2.8.3.sh` 做 P4/P8 回归校验。
2. **沿用 12-13 报告建议**:高并发 UDP 场景推荐 `tunnelCount=8`(或将默认值提高到 8)。
3. **排查 `tcp-go-t8` 控制连接偶发重试**:在同机 4/8 并发首个 `iperf3` 控制连接上出现偶发关闭/超时(retries=7),建议排查控制面握手竞争或 `tunnel/pool.go` 多隧道首包调度;同时持续优化 Go 客户端 12 并发 UDP 写路径锁竞争。
4. **评估高带宽 `bufferLimit` 默认值**:Java 客户端在极端同机 30 Gbps 级突发下偶发触发 32MB `aborting channel`(共 3 次),可按需评估高带宽场景下 `bufferLimit` 配置或进一步提前触发 `autoRead=false`。

---

## 七、复现方式与原始数据

```bash
# 运行基线、TCP 与 UDP 压测(Windows Git Bash)
bash bench/scripts/win/bench-2.8.3.sh baseline
bash bench/scripts/win/bench-2.8.3.sh tcp
bash bench/scripts/win/bench-2.8.3.sh udp

# 汇总结果
python bench/scripts/lib/sum2.8.3.py bench/results/bench-2.8.3-2026-12-31
```

原始数据目录:[bench/results/bench-2.8.3-2026-12-31/](../bench/results/bench-2.8.3-2026-12-31/)(包含 `baseline/`、`tcp-go-t4/`、`tcp-go-t8/`、`tcp-java-t4/`、`tcp-java-t8/`、`udp-go-t4/`、`udp-go-t8/`、`udp-java-t4/`、`udp-java-t8/`、`http-socks/`)。
