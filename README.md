# Java HTTP Proxy

一个基于纯 Java SE 实现的轻量级 **HTTP/HTTPS 正向代理** 服务器。**零第三方依赖**，只需要 JDK 即可编译和运行。

它不仅能转发流量，还内置了一条可插拔的**规则链**，可以用来做访问控制（拦截广告/内网/云元数据地址）和透明路由重写。适合用作学习网络编程与并发设计的实践项目，也可以作为内网环境里的简易代理网关。

---

## 特性

- **双模式代理**：支持 `CONNECT` 隧道（HTTPS 必备）与普通 HTTP 请求转发
- **可插拔规则引擎**：策略模式 + 优先级链式匹配，先命中先生效
- **三种规则动作**：`ALLOW` 放行 / `BLOCK` 拦截（403）/ `ROUTE` 重写上游地址
- **SSRF 防护**：规则层拦截云元数据地址、内网网段；连接前 `AddressGuard` 解析域名校验 IP，堵住 DNS rebinding 漏洞
- **规则持久化**：管理后台的增删自动写回 `rules.conf`，重启不丢失
- **管理认证**：可选的 token 认证，口令支持从环境变量读取
- **透明路由重写**：把老域名请求悄悄转到新后端，客户端无感知
- **双线程池架构**：连接处理池与隧道转发池分离，互不拖累
- **线程安全**：读写锁保护规则链，支持运行时动态增删规则
- **资源安全**：有界队列 + 合理拒绝策略 + try-with-resources + 超时控制，避免 OOM 与连接泄漏
- **优雅关闭**：关闭监听套接字 → 等待在途任务 → 超时强制停机
- **配置化**：端口、绑定地址、线程参数和规则链全部由 `rules.conf` 驱动
- **管理后台**：内置零依赖 Web 控制台，实时查看流量统计、在线增删规则（原生 HTML/CSS/JS，无前端框架）
- **自带测试**：规则引擎、配置加载、代理转发、并发压力四类自测

---

## 目录结构

```
.
├── build.ps1                          # 构建/测试/启动脚本（仅依赖 JDK）
├── config/
│   └── rules.conf                     # 运行配置与规则链
├── src/
│   ├── main/java/com/proxy/
│   │   ├── ProxyServer.java           # 服务入口：监听、accept、生命周期
│   │   ├── ConnectionHandler.java     # 单连接处理：CONNECT 隧道 / HTTP 转发
│   │   ├── Rule.java                  # 规则接口与 Action 枚举（策略）
│   │   ├── RuleEngine.java            # 规则链匹配引擎
│   │   ├── ProxyConfig.java           # 全局配置模型
│   │   ├── RuleConfigLoader.java      # rules.conf 解析器
│   │   ├── StatsCollector.java        # 运行时统计（原子类 + 并发容器）
│   │   ├── admin/
│   │   │   └── AdminServer.java       # 管理后台 REST API（JDK HttpServer）
│   │   ├── rules/
│   │   │   ├── AllowAllRule.java      # 放行
│   │   │   ├── BlockRule.java         # 拦截（精确域名 / 后缀 / CIDR 网段）
│   │   │   └── RouteRule.java         # 正则匹配并重写上游
│   │   └── util/
│   │       ├── SimpleLogger.java      # 无依赖日志工具
│   │       ├── ThreadPoolFactory.java # 线程池工厂 + 优雅关闭
│   │       └── JsonUtil.java          # 极简 JSON 序列化/解析（零依赖）
│   ├── main/resources/web/
│   │   └── index.html                 # 管理面板单页（原生 HTML/CSS/JS）
│   └── test/java/com/proxy/
│       ├── RuleEngineTest.java        # 规则匹配、优先级、并发读写
│       ├── RuleConfigLoaderTest.java  # 配置解析、容错
│       ├── ProxyServerTest.java       # 真实 HTTP 转发、拦截、并发请求
│       └── StressTest.java            # 线程池关闭、反复启停、有界队列
└── README.md
```

---

## 快速开始

### 环境要求

- JDK 11 或更高版本（代码用到了 `try (socket)`、`String.isBlank()` 等 Java 9+/11 语法；实测环境 JDK 17）
- Windows + PowerShell（运行 `build.ps1`）；其他平台可直接用 `javac` 命令手动编译

### 编译

```powershell
.\build.ps1
```

产物输出到 `build/classes`。

### 运行自测

```powershell
.\build.ps1 test
```

会依次执行 `RuleEngineTest`、`RuleConfigLoaderTest`、`ProxyServerTest`、`StressTest`，全部通过才结束。

### 启动代理

```powershell
.\build.ps1 run --config config\rules.conf
```

也可以绕过脚本，手动指定端口：

```powershell
java -cp build\classes com.proxy.ProxyServer 9090
```

> 不传 `--config` 时，使用命令行端口（默认 8888）和一组内置的兼容规则；传了配置文件则以文件为准，命令行端口优先级更高。**传了 `--config` 但文件不存在或不可读时，服务拒绝启动并以退出码 2 结束**，不会静默退回内置默认规则（否则自定义的拦截规则没生效而用户并不知情）。

### 验证

启动后另开一个终端：

```bash
# 普通 HTTP 请求（应被放行）
curl -x http://127.0.0.1:8888 http://example.com

# HTTPS 请求（走 CONNECT 隧道）
curl -x http://127.0.0.1:8888 -v https://example.com

# 被规则拦截的目标（应返回 403 Forbidden by proxy rule）
curl -x http://127.0.0.1:8888 http://169.254.169.254/latest/meta-data/
```

把浏览器或系统的 HTTP 代理设为 `127.0.0.1:8888` 也可以直接走代理上网。

### 管理面板（可选）

启动时加 `--admin` 参数即可开启内置管理后台：

```powershell
.\build.ps1 run --config config\rules.conf --admin
# 带口令认证（推荐；口令也可放环境变量 PROXY_ADMIN_TOKEN，避免出现在命令行历史）
.\build.ps1 run --config config\rules.conf --admin --admin-token mypassword
# 换端口 / 换绑定地址（默认 127.0.0.1:8089）
.\build.ps1 run --config config\rules.conf --admin --admin-port 9000 --admin-bind 0.0.0.0
```

浏览器打开 `http://127.0.0.1:8089` 即可看到管理面板，功能包括：

- **实时统计卡片**：运行时间、总连接数、ALLOW / BLOCK / ROUTE 各动作计数（每 2 秒自动刷新）
- **规则链列表**：按顺序展示全部规则的类型、名称、描述，支持一键删除
- **最近请求**：最近 100 条请求的目标地址、命中动作和规则名
- **在线添加规则**：表单化添加 BLOCK（exact / suffix / cidr）和 ROUTE 规则，无需手写配置；新规则**自动插在兜底 ALLOW 之前**（规则链先到先赢，追加到链尾会匹配不到），删除后立即生效
- **兜底动作提示**：规则列表底部显示配置项 `default` 的兜底动作，提醒它与链尾 ALLOW 规则是两个独立机制

管理接口与面板同源，**不下发 CORS 头**：避免用户浏览器里的任意网页跨站调用本机管理接口增删规则。

REST API（也可直接用 curl 调用）：

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/api/status` | 运行统计 JSON |
| `GET` | `/api/rules` | 当前规则链 JSON |
| `POST` | `/api/rules` | 添加规则，请求体如 `{"type":"BLOCK","mode":"suffix","target":"ads.com"}` |
| `DELETE` | `/api/rules?name=xxx` | 按名称删除规则 |

启用认证后，API 请求需带 `X-Admin-Token: <口令>` 头；面板页面右上角有口令输入框。

> **安全与持久化**：管理接口默认绑定 `127.0.0.1`。改绑 `0.0.0.0` 时强烈建议同时设置 `--admin-token`。通过面板增删的规则会**自动写回 `rules.conf`**，重启后依然生效。

---

## 配置说明

配置文件 `config/rules.conf` 分两部分：全局参数用 `key=value`，规则一行一条；`#` 开头为注释。

### 全局参数

| 参数 | 默认值 | 说明 |
|---|---|---|
| `port` | `8888` | 监听端口 |
| `bind` | `0.0.0.0` | 绑定地址 |
| `default` | `allow` | 无规则命中时的默认动作（`allow` / `block`） |
| `coreThreads` | `4` | 连接处理线程池核心线程数 |
| `maxThreads` | `256` | 连接处理线程池最大线程数 |
| `queueCap` | `1024` | 有界任务队列容量 |

### 规则语法

| 语法 | 含义 |
|---|---|
| `BLOCK exact <host>` | 精确匹配域名，如 `BLOCK exact evil-site.ru` |
| `BLOCK suffix <suffix>` | 后缀匹配，如 `BLOCK suffix doubleclick.net` 也会拦 `api.doubleclick.net` |
| `BLOCK cidr <a.b.c.d/prefix>` | IPv4 网段拦截，如 `BLOCK cidr 10.0.0.0/8` |
| `ROUTE regex <pattern> <newHost> <newPort>` | 正则匹配域名后重写上游，如 `ROUTE regex old-api\.com new-api.internal 8443` |
| `ALLOW` | 放行（通常放在规则链末尾兜底） |

规则**按顺序匹配，先到先赢**。非法行只告警跳过，不会中断整个配置加载。

默认配置里已经包含：云元数据地址（`169.254.0.0/16`）拦截、常见内网网段拦截（防 SSRF）、广告域名拦截、老域名到新后端的路由示例。如果本机需要代理内网服务，把对应的 `BLOCK cidr` 行注释掉即可。

---

## 架构设计

```mermaid
flowchart LR
    C[客户端] -->|HTTP / CONNECT| P[ProxyServer<br/>accept 线程]
    P -->|提交任务| W[worker 线程池]
    W --> H[ConnectionHandler]
    H --> R{RuleEngine<br/>规则链匹配}
    R -->|BLOCK| X[403 Forbidden]
    R -->|ALLOW / ROUTE| U[目标服务器]
    H -.->|CONNECT 隧道<br/>双向转发| T[relay 线程池]
    T -.-> U
    H -.->|埋点| S[StatsCollector]
    A[管理面板 :8089] -.->|REST API| R
    A -.-> S
```

**一次请求的生命周期：**

1. `ProxyServer` 的 accept 线程接受连接，立即交给 worker 线程池
2. `ConnectionHandler` 读取请求首行，判断是 `CONNECT` 隧道还是普通 HTTP
3. 解析出目标 `host:port`，交给 `RuleEngine` 按顺序匹配规则
4. 动作是 `BLOCK` 直接返回 403；`ROUTE` 则用重写后的地址连接上游；`ALLOW` 用原地址
5. `CONNECT` 模式回 `200 Connection Established`，然后用 relay 池做双向字节转发；普通 HTTP 模式则改写请求头后转发并回传响应

**几个关键设计取舍：**

- **两套线程池**：worker 池用有界队列 + `CallerRunsPolicy`，避免任务被静默丢弃；relay 池用 `SynchronousQueue` + `AbortPolicy`，因为隧道任务一旦排队就会出现"只有单向在转发"的半开状态，宁可拒绝也不排队
- **读写锁而非 synchronized**：规则匹配是读多写少（每秒成百上千次匹配，偶尔改动），`ReentrantReadWriteLock` 吞吐量更高
- **资源释放**：所有 Socket / Stream 用 try-with-resources；设置 30 秒读写超时和 10 秒连接超时；隧道双向转发用半关闭检测让两端线程都能感知对端关闭

---

## 测试覆盖

| 测试类 | 覆盖内容 |
|---|---|
| `RuleEngineTest` | 精确/后缀/CIDR 拦截、放行、路由重写、优先级、在线加规则插入位置、并发读写 |
| `RuleConfigLoaderTest` | 完整配置加载、各类规则解析、坏行容错、文件不存在、注释与空行 |
| `ProxyServerTest` | 搭建本地 echo 服务验证 HTTP 转发、CONNECT 隧道双向透传、拦截返回 403、多线程并发请求 |
| `StressTest` | 线程池关闭、反复启停服务、有界队列不 OOM、拒绝策略行为 |
| `AddressGuardTest` | IP 字面量放行、回环/不可解析域名拦截、公网域名放行、fail-closed |

另有一个**手动压测工具** `src/test/java/com/proxy/ThroughputBenchmark.java`（零依赖），用法见下一节。

---

## 性能测试（QPS）

测的是**代理本身的转发能力**，不是外网速度。因此目标是本机临时后端，并用 `config/bench-rules.conf` 放行本机地址——日常配置里的 `BLOCK cidr 127.0.0.0/8` 会把它拦掉。

### 复现步骤

```bash
# 1. 启动代理：压测配置 + 静音日志（日志 IO 会明显拉低数字）
java -cp build/classes com.proxy.ProxyServer --config config/bench-rules.conf --log-level warn

# 2. 另开终端：并发 50，每线程 200 次请求
java -cp "build/classes;build/test-classes" com.proxy.ThroughputBenchmark 18888 50 200
```

`ThroughputBenchmark` 会自动在本机 9999 端口起一个只返回 `200 OK` 的极简后端，用固定线程池并发打代理，最后输出成功率、QPS 与延迟分位数。

### 实测结果（JDK 17 / Windows，短连接）

| 并发数 | 总请求 | 耗时 | QPS | 平均延迟 | P95 | P99 | 成功率 |
|---|---|---|---|---|---|---|---|
| 10 | 1,000 | 1.04 s | 966 | 9 ms | 15 ms | 21 ms | 100% |
| 50 | 10,000 | 7.99 s | **1,252** | 39 ms | 78 ms | 86 ms | 100% |
| 100 | 20,000 | 17.03 s | 1,174 | 84 ms | 150 ms | 162 ms | 100% |
| 200 | 40,000 | 33.02 s | 1,211 | 164 ms | 288 ms | 308 ms | 100% |

**结论：**

- **峰值约 1,250 QPS**，出现在并发 50 左右；继续加到 100/200，QPS 不再增长，稳定在 1,200 上下——典型的吞吐饱和平台期。
- **延迟随并发线性上涨**：P95 从 15 ms（并发 10）涨到 288 ms（并发 200）。多出来的并发都在排队，没有转化成吞吐。
- **全程 0 失败**：有界队列 + 超时控制在饱和状态下依然稳定，不会雪崩。

**瓶颈分析：** 代理强制 `Connection: close`，每个请求要建两次 TCP 连接（客户端→代理、代理→后端）。高并发下连接建立与 TIME_WAIT 回收成为主要开销——压测后系统残留约 25,000 个 TIME_WAIT 状态连接，正是短连接模式的直接证据。改进方向：支持 Keep-Alive 复用连接、后端连接池化，或改用 NIO。

> 数字会随机器和机器负载波动，复现时在 ±10% 范围内都属正常。

---

## 已知限制

- CIDR 规则只匹配 **IPv4 字面量**；域名场景已由连接前的 `AddressGuard` 解析校验兜底（DNS rebinding 防护）。但 TOCTOU 时间差攻击（DNS 在校验后、连接前被篡改）仍无法完全避免
- 明文 HTTP 代理；HTTPS 仅做隧道透传，不解密、不检查隧道内流量
- 代理本身无身份认证；管理后台有可选 token 认证，绑定 `0.0.0.0` 时务必开启
- 规则持久化会重写 `rules.conf`，原文件中的**自定义注释会丢失**（全局配置值会保留）
- `JsonUtil` 是够用即可的极简实现，不支持 Unicode 转义序列解码；生产场景建议换 Jackson/Gson
- 日志直接输出到标准输出/错误输出，未接入日志框架
