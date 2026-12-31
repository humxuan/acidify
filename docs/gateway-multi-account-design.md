# Yogurt 多账号 Gateway 开发设计文档（单进程多 Bot 版）

> 状态：**Phase 0/1 核心已落地（2026-12-31，`:acidify-milky-bridge:compileKotlinJvm` / `:yogurt:compileKotlinJvm` 通过）**。Phase 2+（登录 HTTP 流程、token 持久化/吊销、admin、webhook 三态覆盖、按账号健康检查）仍待实现。**v2**：账号区分确定为「访问 token 唯一机制」。
> 适用范围：本仓库 `yogurt/`、`acidify-milky-bridge/`、`acidify-core/`、`acidify-bot/`
> 设计目标：**一个进程、一个对外端口、一份 Swagger、同一套 `/api` 路径；进程内为每个账号运行一个独立的 `Bot` 实例（`BotSlot`），账号由请求携带的访问 token 区分。**

---

## 1. 背景与目标

### 1.1 当前状态

当前 Yogurt 是单账号运行时，且「单账号」假设是写死在**应用层**（不是协议层）的：

- `object YogurtApp` 是全局单例，`config`、`Terminal`、`createServer()` 的 host/port 全进程一份（`yogurt/src/commonMain/kotlin/YogurtApp.kt`）；
- `initializeBot()` 只创建一个 `Bot`，通过 `dependencies { provide<Bot<*>> { bot } }` 做**单一无 key** 的依赖注入，`MilkyContext`、`event.Webhook`、`api.LoginProtect` 三处都裸 `resolve<Bot<*>>()`；
- 只有一套 `MilkyContext`、一条 `eventFlow`，`/api`、`/event` 静态挂在唯一 ctx 上、只认一个 `httpAccessToken`；
- 登录凭据、二维码、session 使用**固定文件名**（相对工作目录）：`config.json`、`session-store.json`、`qrcode.png`（`Paths.kt`）。

因此当前版本不能在同一进程、同一端口内登录多个 QQ 账号。

### 1.2 本次改造目标

改造后系统满足：

1. **只启动一个服务进程、一个对外端口**，例如 `http://GATEWAY:3000`；
2. **只提供一份 Swagger**：`/docs/` 与 `/docs/openapi.json`；
3. 客户端仍调用标准 Milky 路径：`POST /api/...`、`/event`，URL 中**不含账号 ID**；
4. 账号通过请求携带的访问 token 区分：
   - HTTP API：`Authorization: Bearer <TOKEN>`；
   - WebSocket / SSE：`?access_token=<TOKEN>`（服务端客户端也可用 Authorization Header）；
5. 进程内为每个账号运行一个**独立的 `Bot` + `MilkyContext` + 独立数据目录**（`BotSlot`）；
6. 支持「扫码登录成功后签发访问 token」，之后客户端每次请求只带 token；
7. 不同账号在 **Bot 实例、eventFlow、session、数据目录**上完全隔离（**但不做进程隔离**，见第 11 节风险）；
8. **默认通过 Webhook 推送事件通知**：全局默认地址，账号可单独覆盖或取消（取消后回落默认）。

### 1.3 非目标 / 边界

- 不修改 Acidify 的 QQ 协议实现和签名实现；
- 不为每个账号开独立进程/JVM，也不使用「一账号一 jar」；
- 不引入反向代理、内部端口池、内部 token 换发、孤儿子进程回收（这些是旧的多进程方案才需要的）；
- 对外 URL 不使用 `/accounts/<id>/...` 这类账号路径前缀；
- 不要求每个账号一份 Swagger；
- 不改变标准 Milky API 的输入输出结构；
- 本文档只定义设计与实现约束，不包含实施代码。

### 1.4 核心设计决策

| 决策点 | 选择 |
|---|---|
| 对外入口 | 单进程、单端口、单个 Ktor `embeddedServer` |
| 账号隔离 | 进程内一账号一个 `BotSlot`（`Bot` + `MilkyContext` + 数据目录 + SupervisorJob） |
| 账号识别方式 | **仅** `Bearer` / `access_token` → `token hash` 查表 → `BotSlot`；URL 不带账号 ID、请求体不使用 `self_id`（理由见 §16.1） |
| 路由实现 | 鉴权插件把命中的 `BotSlot` 写入 `call.attributes`，`/api`、`/event` 处理器按 call 取 ctx（不再静态绑死单个 ctx） |
| Swagger | 仅一份 `/docs/`，使用 `bearerAuth` 授权 |
| 登录方式 | `login_id`（临时登录会话）+ 扫码成功后的长期访问 token |
| Bot 就绪判定 | 直接读 `bot.client.connectionState` / `bot.client.uin`（`MilkyContext.isBotOnline`），**不再用 HTTP 轮询** |
| 事件流 | 每个 slot 一条 `eventFlow`；`/event` 按 token 选 slot |
| 事件通知（Webhook） | 各 slot 直接外推；Gateway 维护全局默认地址，账号可覆盖/取消 |
| 隔离级别 | 协程级（每 slot 独立 SupervisorJob + 逐事件 try/catch），**非进程级** |
| scope 载体 | `slot.scope` 传给 `AcidifyClient.pc` 且 `MilkyContext by slot.scope`（**不共用 Application scope**） |
| 启动方式 | `slot.start()` 显式 `launch` 收集器，**不依赖 `ApplicationStarted`**（支持运行时扫码加号） |
| HttpClient | 进程级共享一个（`ClientConfig.httpClient`），该 client 无 cookie 状态、跨号安全 |

---

## 2. 术语与凭证模型

| 名称 | 持有者 | 用途 | 是否对外暴露 |
|---|---|---|---|
| QQ 登录 session（`session-store.json`） | `BotSlot` 自己 | 维持 QQ 在线、自动续期 | 否，绝不由客户端传递 |
| 临时登录凭证 `login_id` | 发起登录的客户端 | 登录阶段取二维码、轮询状态、领取 token | 仅登录期间，短期有效 |
| 账号访问 token | 客户端 | 后续所有 API / 事件请求的鉴权与账号路由键 | 是，敏感凭证 |
| 管理员凭证（Admin token） | 运维/管理端 | 账号管理、token 吊销/轮换、Bot 槽位控制 | 不放进公开 Swagger |

> 注意：单进程方案**没有 Worker 内部 token**了——因为不再是「Gateway 代理到一个本机 HTTP 端口」。外部 token 校验后，直接在进程内把请求交给对应 `BotSlot` 的 `MilkyContext`。

### 2.1 重要语义

1. **账号访问 token 不是 QQ 登录 session**；
2. **账号访问 token 不是签名服务的 token**（`pcLagrangeSignToken` 仍是每账号配置，只在该 slot 内使用）；
3. **登录成功后才签发的是「账号访问 token」**；
4. 登录阶段使用 `login_id`，不是最终的账号访问 token；
5. token 同时承担「鉴权」和「路由到哪个 slot」两个职责，泄漏即该账号被完全控制。

---

## 3. 总体架构

```text
外部客户端（同一 base URL，不同账号使用不同 token）
   │  HTTP  : POST http://GATEWAY:3000/api/...  Authorization: Bearer TOKEN
   │  WS    : ws://GATEWAY:3000/event?access_token=TOKEN
   │  SSE   : GET http://GATEWAY:3000/event?access_token=TOKEN
   │  Docs  : GET http://GATEWAY:3000/docs/
   ▼
┌──────────────────────────────────────────────────────────────┐
│ 单一进程 / 单一 Ktor embeddedServer（0.0.0.0:3000）           │
│                                                              │
│  install: ContentNegotiation / WebSockets / SSE / CORS        │
│                                                              │
│  ┌──────────────── TokenRouter (路由级插件) ───────────────┐  │
│  │ 1. 取 token（Header 或 /event?access_token）            │  │
│  │ 2. hash 查表 → accountId → BotSlot                       │  │
│  │ 3. slot 写入 call.attributes[BotSlotKey]                 │  │
│  │ 4. 未命中/吊销 → 401，不进入业务                         │  │
│  └──────────────────────────────────────────────────────────┘  │
│                                                              │
│  /api/*   → 逐个 BotSlot.ctx 执行业务（handler 不变）        │
│  /event   → 取 slot.ctx.eventFlow（WS / SSE）                │
│  /docs/*  → 单份 OpenAPI                                     │
│  /gateway/login/* → 登录会话（login_id）                     │
│                                                              │
│  ┌─────────────┐   ┌─────────────┐   ┌─────────────┐        │
│  │ BotSlot A   │   │ BotSlot B   │   │ BotSlot C   │        │
│  │ Bot<*>      │   │ Bot<*>      │   │ Bot<*>      │        │
│  │ MilkyContext│   │ MilkyContext│   │ MilkyContext│        │
│  │ eventFlow   │   │ eventFlow   │   │ eventFlow   │        │
│  │ Supervisor  │   │ Supervisor  │   │ Supervisor  │        │
│  └─────────────┘   └─────────────┘   └─────────────┘        │
│      │                  │                  │                 │
│  data/accounts/A   data/accounts/B    data/accounts/C        │
│  config.json       config.json        config.json            │
│  session-store.json ...               ...                    │
└──────────────────────────────────────────────────────────────┘
```

### 3.1 Gateway 与 BotSlot 的边界

**Gateway（应用层 / `YogurtApp` 改造后）负责：**

- 唯一的 HTTP/WS/SSE 端口与 base URL；
- token 校验与 token → slot 路由；
- 登录会话 `login_id`、二维码获取、状态轮询、token 签发；
- `BotSlot` 生命周期：创建、启动、就绪判定、重启、停止、回收；
- 每 slot 的独立数据目录、独立 `YogurtConfig`、独立 session store；
- 单份 Swagger 与 OpenAPI 鉴权定义；
- Webhook 默认/覆盖配置解析并写入对应 slot 配置。

**BotSlot 负责：**

- 持有 `Bot<*>` 与 `MilkyContext`，维护 QQ 连接、登录、扫码、session 持久化；
- 执行全部 Milky API 业务逻辑（现有 69 个 handler 原样复用）；
- 生成自己的 `eventFlow`，按配置的 webhook 外推事件。

Gateway 不理解具体业务参数；业务响应与事件结构保持与当前单账号 Yogurt 完全一致。

### 3.2 为什么是进程内多 Bot，而不是多进程

**关键事实：`acidify-core` / `acidify-bot` 已支持一进程多 `Bot`。** 二者没有进程级单例或全局注册表：`TicketContext`、`PushRouter`、`PacketTransport`、`InfoSyncContext` 等全部是客户端实例内的 state；`internal object XxxService` 是无状态报文构造器，多实例共享无副作用；`Bot`、`ClientConfig`、`FaceCatalogCache` 均按 Bot 新建。唯一的全局可变物是共享 `HttpClient`（`Webhook.kt`、`ResourceUtils.kt`）与统计常量，均可安全共享。

因此单进程多 Bot 的改造面**只在应用层**（`YogurtApp` + `MilkyContext` + 路由 + `Paths`），不触碰协议核心。

优点（相对多进程方案）：

- 无需子进程管理、端口池、内部 token 换发、WS/SSE Upgrade 反向代理、孤儿进程回收；
- 一个端口、一份文档、一套日志，天然满足「单入口」；
- 就绪判定从 HTTP 轮询 `get_login_info` 变成直接读 `connectionState`，更快更准；
- 内存只有一份 JVM 固定开销。

代价（见第 11 节逐条展开）：

- **没有进程级故障隔离**：一个 slot 的 OOM 或不可恢复异常会拖垮整个进程；
- 无法按账号独立升级 acidify 版本或单独换 jar；
- Android/Harmony 首登用进程级 stdin（`readln()`），多号并发登录会互相阻塞，必须串行或改 Web 流程；
- 内存预算从「每 Worker `-Xmx`」变成「全进程 `-Xmx` 按账号数分摊」。

---

## 4. 对外 API 契约设计

### 4.1 地址与端口

- 对外只暴露一个端口，例如 `0.0.0.0:3000`（或 `8080`，实现时固定）；
- 进程内不存在「Bot 端口」；
- 外部 base URL 只有一个，例如 `http://GATEWAY:3000`。

### 4.2 公开接口一览

| 方法与路径 | 是否需要 token | 说明 |
|---|---|---|
| `GET /docs/`、`GET /docs/*` | 否 | 唯一一份 Swagger UI 及静态资源 |
| `GET /docs/openapi.json` | 否 | 唯一的 OpenAPI 文档 |
| `POST /gateway/login/start` | 否 | 开始一个新的账号登录流程，创建临时 `BotSlot` 与 `login_id` |
| `GET /gateway/login/qrcode?login_id=...` | 否（凭 `login_id`） | 返回该登录会话的二维码 PNG 或二维码链接 |
| `GET /gateway/login/status?login_id=...` | 否（凭 `login_id`） | 轮询登录状态；成功后一次性返回账号访问 token |
| `POST /gateway/login/cancel` | 否（凭 `login_id`） | 取消登录并销毁临时 slot |
| `POST /api/*` | 是 | Milky 标准业务接口，按 token 路由到对应 slot |
| `GET/WS /event` | 是（Header 或 query） | 对应账号的事件流 |
| `GET /gateway/qrcode` | 是 | 已有账号 session 失效时，获取重新登录二维码 |
| `GET /gateway/status` / `GET /gateway/me` | 是 | 查询当前 token 对应账号及 slot 在线状态 |

管理接口使用管理员凭证，默认仅监听回环/内网，不放进公开 Swagger。Webhook 配置管理接口同属管理接口，见第 14 节。

### 4.3 统一错误响应

Gateway 自身的错误也使用 Milky 包裹格式：

```json
{ "status": "failed", "retcode": -401, "message": "Invalid or missing access token" }
```

与 HTTP 状态码配合（错误码表见第 10 节）：

- 缺少/非法/已吊销 token：HTTP `401`；
- 请求频率超限、待登录 slot 达到上限：HTTP `429`；
- slot 正在启动/重连/暂不可用：HTTP `503`；
- token 合法但 QQ 尚未登录：`{"status":"failed","retcode":-403,"message":"Bot is not logged in"}`；
- 业务失败：完全透传该 slot 的 `status/retcode/message`；
- **禁止 token 无效时回退到默认账号或任意其他账号。**

### 4.4 Token 携带规则

**HTTP API：**

```http
POST /api/send_group_message HTTP/1.1
Host: GATEWAY:3000
Authorization: Bearer <ACCOUNT_TOKEN>
Content-Type: application/json

{"group_id": 123456, "message": [{"type":"text","data":{"text":"hi"}}]}
```

- `/api/*` 只接受 `Authorization: Bearer <token>`；
- 不在普通 HTTP API 的 URL query 放 token；
- token 校验通过后**不换发**任何 token，直接在该进程内把请求交给命中的 `BotSlot`；外部 token 不写日志。

**WebSocket / SSE：**

```text
ws://GATEWAY:3000/event?access_token=<ACCOUNT_TOKEN>
http://GATEWAY:3000/event?access_token=<ACCOUNT_TOKEN>
Accept: text/event-stream
```

- 浏览器原生 WebSocket / EventSource 不能设自定义 Header，故 `/event` 接受 `access_token` query；
- 服务端客户端也可用 `Authorization: Bearer <token>`；
- 必须对访问日志、错误日志中的 `Authorization` 与 `access_token` 脱敏。

### 4.5 Token → BotSlot 路由逻辑

1. 从请求提取 token（Header，或 `/event` 的 query）；
2. 计算 token 的 hash，在 token 表查找未吊销记录；
3. 命中 → `account_id` → `BotSlot`（进程内对象引用）；
4. 检查 slot 状态（`STARTING/WAITING_QR/ONLINE/RECONNECTING` 分别按规则处理）；
5. 把 slot 放入 `call.attributes[BotSlotKey]`，进入 `/api` 或 `/event` 处理器；
6. 处理器用 `slot.ctx` 作为 `MilkyContext` receiver 执行业务 / 订阅 `slot.ctx.eventFlow`；
7. 无记录/已吊销/空 token → 401，不进入任何 handler。

> 与旧方案的区别：这里第 5~6 步是**同一个进程内的对象分派**，不是 HTTP 反向代理，因此不需要内部 token、不需要重写 `Authorization`、没有长连接 Upgrade 透传问题。

---

## 5. 登录与 Token 生命周期

### 5.1 新账号登录流程（成功后才签发 token）

```text
客户端                        Gateway                                  临时 BotSlot
  │ POST /gateway/login/start    │                                          │
  │─────────────────────────────>│ 限流/并发上限校验                        │
  │                              │ 建临时 slot（uin=0, 独立临时目录）       │
  │                              │ 启动 Bot，pcBot.login(onQrCode=...)       │
  │                              │─────────────────────────────────────────>│
  │<── login_id, qrcode_url,     │<── 首个 onQrCode 回调，写入 qrcode.png ──│
  │    expires_at                │                                          │
  │                              │                                          │
  │ GET /gateway/login/qrcode?login_id=...                                │
  │─────────────────────────────>│ 读 slot 目录的 qrcode.png / 二维码链接   │
  │<── image/png 或 text/uri-list│                                          │
  │                              │                                          │
  │ （手机 QQ 扫码并确认）        │<── 登录成功，Bot 写 session-store.json ──│
  │ GET /gateway/login/status?login_id=...                                │
  │─────────────────────────────>│ 读 slot.bot.client.connectionState / uin │
  │                              │ 校验 uin 去重                            │
  │                              │ 生成高熵访问 token、存 hash              │
  │<── state=online, token, uin, │                                          │
  │    nickname（token 只返回一次）│                                        │
```

详细步骤：

1. 客户端调用 `POST /gateway/login/start`，不带账号 token；可带可选备注，不含 QQ 密码。
2. Gateway 执行限流、全局待登录并发检查，创建 `pending login` 记录与一个临时 `slot_id`（临时实例目录）。
3. Gateway 为该临时 slot 生成 `YogurtConfig` 并启动 `Bot`：
   - `protocol.uin = 0`（若管理端指定期望 uin 则填入）；
   - 数据目录为独立实例目录，拥有独立 `qrcode.png`、`session-store.json`、日志；
   - **不再有 `milky.http.host/port/accessToken`**（进程内无内部 HTTP 端口）。
4. 走 PC 登录路径 `pcBot.login(onQrCode = { qr -> 写入 slot 目录 qrcode.png })`；状态 `WAITING_QR`。
5. 客户端 `GET /gateway/login/qrcode?login_id=...` 获取二维码（推荐 `image/png`）。
6. 客户端轮询 `GET /gateway/login/status?login_id=...`（间隔 1~2 秒）。
7. 扫码确认后，`Bot` 完成登录、写入 slot 目录的 `session-store.json`，`bot.client.connectionState` 变为 `Online`。
8. Gateway 读到在线后，读取 `uin/nickname`：
   - 校验该 `uin` 是否已存在其他活跃 slot（5.4 重复账号处理）；
   - 生成 ≥256 bit 高熵 token，保存 hash 与账号/slot 绑定；
   - 状态 `ONLINE`。
9. 首次返回 `online` 的 `status` 响应一次性包含明文 token、`uin`、`nickname`；之后不再返回明文。
10. 客户端保存 token，之后所有请求带 `Authorization: Bearer <TOKEN>`。

### 5.2 登录状态机

```text
CREATED
  → STARTING_BOT
  → WAITING_QR
  → WAITING_CONFIRM（可选）
  → ONLINE -----------→ 签发 token（一次性）
  → FAILED
  → EXPIRED
  → CANCELED
```

窗口期结束或失败时，Gateway 必须 `slot.bot.shutdown()`、销毁临时目录/二维码、释放 `login_id` 与并发额度。

### 5.3 已有账号 / Slot 恢复流程

1. Gateway 从账号注册表读取 `enabled=true` 的账号（`uin`、`slot_id`、token hash）；
2. 为每个账号 `BotSlot.start()`：用该账号目录的 `config.json` + `session-store.json` 新建 `Bot`；
3. `ReconnectPolicy(enabled = true)` 让 `Bot` 自动加载 session 并登录：
   - 成功：`ONLINE`，原 token 继续有效；
   - session 失效：`WAITING_QR` / `LOGIN_REQUIRED`。
4. 客户端仍用原 token 调 `GET /gateway/qrcode`，Gateway 返回该 slot 的新二维码；重扫后 session 更新，token 不变。
5. `GET /gateway/status`（带 token）返回 `uin/nickname/slot_state/login_required`。

### 5.4 重复 QQ 号处理

同一 QQ 号不能被两个 `Bot` 同时登录（即使同进程也不行，会互踢 + session 互相覆盖）。扫码得到 `uin` 后必须：

1. 查账号注册表是否已有该 `uin`；
2. 已存在：拒绝本次登录，`slot.bot.shutdown()` 并清理临时目录，返回 `account_exists` / `retcode=-409`，提示用已有 token 重扫或走管理员找回/吊销；
3. 只有未注册或已明确停用/删除时，才建立新账号记录并签发 token。

### 5.5 Token 持久性

- **Gateway 重启**：token hash 与账号→slot 映射持久化；token 继续有效；重新为各账号建 slot；
- **Bot/slot 重启**：token 继续有效；用同目录 session 自动恢复；
- **QQ session 失效**：token 继续有效；凭 token 取新二维码重扫；
- **slot 对象重建/换号重登**：不影响 token，因为 token 映射到账号记录，不是对象地址；
- 只有主动吊销、账号停用/删除或管理员轮换后，旧 token 才立即失效。

---

## 6. Gateway 数据模型与持久化

持久化可用 SQLite 或 JSON（小规模时 JSON + 原子写 + 文件锁即可）。需持久化以下逻辑实体：

### 6.1 Account / Slot 记录

```text
slot_id            内部实例 UUID（稳定，用于目录名）
account_id         内部账号 ID（例如 uin 或独立 UUID）
uin                实际登录的 QQ 号（登录成功后回填）
nickname           昵称（缓存，可选）
data_dir           实例目录
state              STARTING / WAITING_QR / ONLINE / RECONNECTING / LOGIN_REQUIRED / STOPPED / FAILED
enabled            bool（停用后不自动启动）
created_at / updated_at
last_error         脱敏后的最近错误
webhook_mode       inherit / override / disabled（缺省 inherit）
webhook_url        仅 override 时有效
webhook_access_token  仅 override 时有效；加密存储、展示脱敏
```

### 6.2 Access Token 记录

```text
token_id
account_id / slot_id
token_hash         SHA-256/等效不可逆哈希（不存明文）
label              可选备注（客户端/设备）
created_at / last_used_at
expires_at         可选；长期 token 可为空
revoked_at         非空表示已吊销
```

### 6.3 Pending Login 记录

```text
login_id_hash      只存哈希
slot_id            本次临时 slot
state              CREATED / STARTING_BOT / WAITING_QR / WAITING_CONFIRM / ONLINE / FAILED / EXPIRED / CANCELED
created_at / expires_at
token_delivered_at 非空表示明文 token 已返回，之后不可再次返回
last_error
client_hint        可选备注
```

### 6.4 存储安全要求

- token 明文只在生成瞬间存在，持久化只存不可逆 hash；
- 比较使用**常量时间比较**（注意：现有 `api/Auth.kt`、`event/Auth.kt` 用 `!=` 字符串比较，改造时应换成常量时间比较）；
- 管理凭证、签名服务 token 不写日志、不进公开文档；
- 账号目录与数据库权限限制为服务运行用户；
- 账号/slot 删除时同步吊销/清理关联 token、session（是否保留 session 由配置决定，默认先停 slot 再删）。

---

## 7. 进程内 BotSlot 管理详细设计

### 7.1 目录布局

```text
gateway/
  gateway.json 或 gateway.db        # 账号/token/状态持久化
  data/
    accounts/<slot_id>/
      config.json
      session-store.json
      session-store-android.json    # 仅 Android 协议
      qrcode.png
      slot.log
```

登录前的临时 slot 也用自己的 `slot_id` 目录；扫码成功后直接把 `slot_id` 绑定到账号记录，**不需要移动目录**。因为 `Paths` 目前是固定文件名的 `object`，改造时须改为按目录实例化（见 9.1）。

### 7.2 每 slot 的 YogurtConfig 生成

Gateway 为每个 slot 生成独立 `config.json`（当前 `configVersion = 3`，需保持兼容）。相对旧方案的差异：**去掉 `milky.http.host/port/accessToken` 的作用**，其余保留：

```jsonc
{
  "configVersion": 3,
  "protocol": {
    "uin": 0,
    "password": "",
    "os": "Linux",
    "version": "default",
    "signApiUrl": "http://SIGN_API:8080/",
    "signApiHttpProxy": "",
    "pcLagrangeSignToken": "<每账号签名 token>",
    "androidUseLegacySign": false,
    "autoRenewSession": true
  },
  "milky": {
    "webhook": { "endpoints": [] },
    "reportSelfMessage": false,
    "preloadContacts": false,
    "ffmpegPath": ""
  },
  "logging": { "ansiLevel": "ANSI256", "coreLogLevel": "INFO" },
  "security": { "skipOnLaunchListenAddressCheck": true },
  "debug": { "enableFaceDetailsApi": false }
}
```

注意：

- 现有 Yogurt 启动时会读取并**回写** `config.json`；改造后 `YogurtConfig.load(path)` 只读，`config.json` 由 **Gateway 独占写入/重写**，避免与 Bot 启动回写冲突；每 slot 只读写自己的目录，绝不共用；
- `protocol.signApiUrl` 为空时**不得 `halt(1)`**：置该 slot `FAILED` + `last_error`，其它 slot 继续（共享进程禁 `halt`）；
- 已有账号应配置 `protocol.uin` 为目标 QQ 号，`login()` 会校验实际扫码账号，避免扫错号（`UnexpectedUinException`）；
- `milky.webhook.endpoints` 由 Gateway 按「生效推送配置」生成（第 14 节）；
- `security.skipOnLaunchListenAddressCheck` 可置 true，因为进程内不存在把 Worker 端口暴露公网的风险（但对外端口仍需自行控制访问）。

### 7.3 BotSlot 结构（概念）

```kotlin
class BotSlot(
    val slotId: String,
    val dataDir: Paths,                 // 实例化后的 Paths(dir)
    val config: YogurtConfig,           // 从 dataDir/config.json 加载（只读）
    val scope: CoroutineScope,          // SupervisorJob + 账号级 CoroutineExceptionHandler（隔离载体）
) {
    lateinit var bot: Bot<*>
    lateinit var ctx: MilkyContext       // 构造时注入 bot，并 by slot.scope
    var state: SlotState = STARTING
    val eventConnections = mutableSetOf<ConnectionHandle>()  // 该 slot 的 /event WS/SSE

    suspend fun start() {
        bot = buildBot(this, sharedHttpClient)          // AcidifyClient.pc(scope = scope)
        ctx = MilkyContext(..., injectedBot = bot, scope = scope)
        ctx.startCollectors()                           // 显式启动事件收集/webhook，不等 ApplicationStarted
        // 登录 / session 自动恢复
    }
    suspend fun stop() {
        eventConnections.forEach { it.close() }         // 断旧 /event 连接
        bot.shutdown()                                  // 落盘 session
    }
}
```

要点：`scope` 是**每 slot 独立 SupervisorJob**，同时作为 `AcidifyClient` 的协程载体和 `MilkyContext` 的委托目标——这是隔离真正生效的关键（见 7.5 / 9.5）。

### 7.4 启动、就绪判定与状态

1. `BotSlot.start()`：`Paths(dataDir)` + `YogurtConfig.load(dataDir/config.json)` 构造 `Bot`（复用 `BotBootstrap` 的 PC/Android 分支逻辑，但 `config` 来自 slot 而非全局 `YogurtApp.config`）；`AcidifyClient.pc(..., scope = slot.scope, config = ClientConfig(httpClient = sharedHttpClient, ...))`；
2. 构造 `MilkyContext` 时**注入 `bot` 与 `scope`**（见 9.4 的 DI 策略：显式注入、不用 keyed DI），per-slot 路径不再 `resolve<Bot<*>>()`；
3. **显式启动收集器**：调用 `ctx.startCollectors()`，内部用 `slot.scope.launch` 订阅 `bot.events` 并启动 webhook 收集。**这是硬性要求**：原来的 `application.monitor.subscribe(ApplicationStarted)` 只触发一次，运行时 `login/start` 新建的 slot 永远等不到该事件，会导致 `_bot` 未初始化、`eventFlow` 不 collect、webhook 不跑（见 9.5 A1）；
4. 就绪判定**直接读对象状态**，不再 HTTP 轮询：
   - `!::bot.isInitialized` → `STARTING`；
   - `connectionState.value is Online` → `ONLINE`；
   - 未登录但 Bot 存活 → `WAITING_QR`（新号）或 `LOGIN_REQUIRED`（session 失效）；
   - `ReconnectPolicy` 已在断线时自动重连 → `RECONNECTING`；
   - 启动抛 `UnexpectedUinException` / `WtLoginException` 等 → `FAILED`（记 `last_error`）。
5. 新号登录二维码：`pcBot.login(onQrCode = { qr -> QrCodeUtils 写 qrcode.png })` 直接写 slot 目录，Gateway 缓存该文件路径供 `login/qrcode` 读取。

### 7.5 自动启动、重启、关闭与隔离

- Gateway 启动时读取所有 `enabled=true` 账号并**并发上限内错峰** `start()`；
- 单账号异常退出（`Bot` 内部 LoginException / 事件处理异常）不自动重启整个进程，而是：
  - 若为 `Bot` 连接级异常 → 交给 `ReconnectPolicy`；连续失败超阈值再 `slot.stop(); slot.restart()`（指数退避 1s/2s/5s/10s/30s）；
- **协程隔离**：每个 slot 独立 `SupervisorJob` scope，**该 scope 必须传给 `AcidifyClient.pc(scope=...)`**（`transport`/push-decoder/heartbeat 都跑在它上面，见 `AcidifyClient.kt`），并作为 `MilkyContext by slot.scope` 的委托目标；**禁止传 `Application` scope**，否则一个 bot 异常/取消会波及整进程。事件收集的逐事件 try/catch 由 `MilkyContext` 提供；
- **slot 重启断连**：`slot.stop()` 必须关闭该 slot 名下所有 `/event` WS/SSE 连接（维护 slot↔连接映射），避免旧连接挂在已停止 slot 的 `eventFlow` 上变成僵死流；
- **`eventFlow` 语义**：`MutableSharedFlow(extraBufferCapacity=100, DROP_OLDEST)`、**无 replay**；晚连接的 `/event` 客户端收不到历史事件；webhook 与 `/event` 是同一 flow 的广播消费者，互不阻塞（见 9.5 C）；
- **禁止 `halt`**：共享进程里任何 slot 路径都不得 `halt()`；故障一律置该 slot `FAILED` + `last_error`（见 7.2 / 9.5 B3B4）；
- **内存预算**：单 JVM 一个 `-Xmx`，按 `基础 + 账号数 × 单号估算` 设置；设置全局最大账号数；大量账号（如 >20）再评估是否回退多进程；
- Gateway 关闭：对所有 slot `stop()`（优雅关连接 + 落盘 session），再 `server.stop()`；
- **无孤儿进程问题**：所有 Bot 都在本进程内，进程退出即全部回收。

---

## 8. 单一 Swagger / OpenAPI 设计

### 8.1 唯一文档入口

```text
http://GATEWAY:3000/docs/
http://GATEWAY:3000/docs/openapi.json
```

一份 Swagger、一份 OpenAPI；标准业务路径保持 `/api/...`，不出现账号 ID。

### 8.2 鉴权定义

- `components.securitySchemes.bearerAuth`：`type: http`, `scheme: bearer`；
- 所有 `/api/*` 与账号级 Gateway 接口 `security: [{"bearerAuth": []}]`；
- 登录辅助接口 `/gateway/login/*` 标记 `security: []`（用 `login_id` 参数）；
- 文档明确：**一份文档服务所有账号；在 Authorize 填入某账号 token，所有 Try it out 自动带 `Authorization: Bearer <token>`；切换账号只需换 token。**

### 8.3 文档内容组织

- 原有 69 个业务接口 + `/event` 不变；
- 网关登录接口（`登录` tag）：`/gateway/login/start|qrcode|status|cancel`、`/gateway/qrcode`、`/gateway/status`；
- 管理接口不进公开 Swagger；
- `servers` 保持 `[{"url": "/"}]`；
- 生成器仍以 `acidify-milky-bridge/src/commonMain/kotlin/milky/Types.kt` 为 schema 来源（`yogurt/tools/gen_openapi.py`）。

### 8.4 Swagger UI 限制

- Authorize 同一时间只存一个 Bearer；切账号需重填；
- 浏览器无法为 WS/SSE 设 Header，事件流调试仍需能带 `?access_token=` 的客户端；
- `persistAuthorization` 会存浏览器本地，共享机器需注意清除。

---

## 9. 代码改造清单（落到本仓）

这是本方案相对旧方案**唯一新增的复杂度**：把应用层「单账号」假设改成「多 slot」。协议层（`acidify-core`/`acidify-bot`）不动。

### 9.1 必改点（按依赖顺序）

| # | 文件 | 现状 | 改造 |
|---|---|---|---|
| 1 | `yogurt/.../Paths.kt` | `object Paths` 固定文件名（相对 CWD） | 改为 `class Paths(val dir: Path)`，config/qrCode/sessionStore 均基于 `dir` 计算；保留一个默认实例兼容单号启动 |
| 2 | `yogurt/.../config/YogurtConfig.kt` | `loadOrCreate()` 读固定 `config.json`，缺文件时 `readlnOrNull()` 阻塞并回写 | 增加 `YogurtConfig.load(path)`：按 slot 目录**只读**加载，**去掉交互式 `readln`**；加载失败由调用方置该 slot `FAILED`（不 `halt`）；config 由 Gateway 独占写入 |
| 3 | `yogurt/.../BotBootstrap.kt` | `initializeBot()` 用全局 `config`，`AcidifyClient.pc(..., this /* Application */, ...)`，`dependencies { provide<Bot<*>> }` 单例注入 | 拆出 `buildBot(slot, sharedHttpClient): Bot<*>`：`scope` 传 **`slot.scope`**（非 `Application`），`ClientConfig(httpClient = sharedHttpClient)`；不再往全局 DI 提供单例 |
| 4 | `acidify-milky-bridge/.../MilkyContext.kt` | `init` 里 `dependencies.resolve<Bot<*>>()`，且靠 `application.monitor.subscribe(ApplicationStarted)` 才开始收集 | 改为**构造函数注入 `bot` + `scope`**（`injectedBot`/`scope` 可空以兼容单号旧行为）；新增 `startCollectors()` 由 `slot.start()` 显式调用，把 `ApplicationStarted` 订阅换成 `slot.scope.launch`；`by slot.scope` 而非 `by application`。详见 9.4 / 9.5 |
| 5 | `acidify-milky-bridge/.../Configure.kt` | `context(ctx) { route("/api"){...} route("/event"){...} }` 绑死单 ctx | 改为运行时按 `call` 取 ctx：`route(prefix) { apiRoutes() }` 由 `serve()` 内部解析 slot.ctx；`/event` 同理从 `call.attributes` 取 slot。`with(application){ eventWebhook() }` 改为每 slot 显式启动 |
| 6 | `acidify-milky-bridge/.../api/Auth.kt` | 比较 `== "Bearer ${ctx.httpAccessToken}"` | 改为：解析 token → `TokenRegistry.lookup(hash)` → 命中则 `call.attributes[BotSlotKey] = slot` 并放行，否则 401；用常量时间比较 |
| 7 | `acidify-milky-bridge/.../api/HttpRoutes.kt` | `serve()` 用 route 级 `ctx`（仅取 logger / receiver） | `serve()` 内 `val slot = call.attributes[BotSlotKey]`，用 `context(slot.ctx){ withMediaSourceScope { handler.handleRaw(raw) } }`（**必须用 `context(expr){ }` 引入 ctx 上下文接收者；`with(expr){ }` 只设 extension receiver，不满足 `handleRaw` 的 `context(ctx: MilkyContext)` 形参**）；logger 用 `slot.ctx.bot.client.createLogger(...)`。**69 个 handler 不动** |
| 8 | `acidify-milky-bridge/.../api/LoginProtect.kt` | `application.dependencies.resolve<Bot<*>>()` | 改为从 `call.attributes` 取 slot 判断 `isOnline` |
| 9 | `acidify-milky-bridge/.../event/Auth.kt` | 比较单个 `ctx.httpAccessToken` | 同 #6：token → slot，写 attributes |
| 10 | `acidify-milky-bridge/.../event/Webhook.kt` | `dependencies.resolve<Bot<*>>()`，且靠 `ApplicationStarted` 订阅 | 改为 `slot.start()` 里用 `slot.scope.launch` 起收集器，订阅 `slot.ctx.eventFlow`、用 `slot.bot` + `slot.ctx.webhookEndpoints`（去掉全局 resolve 与 `ApplicationStarted` 依赖） |
| 11 | `yogurt/.../YogurtApp.kt` | `object` 单例 + `createServer()` 里 `initializeBot()` 一次 | 去单例化：`createServer()` 只装插件与路由；启动所有 slot、挂 `TokenRouter`；port/host 来自 gateway 级配置 |
| 12 | `yogurt/.../util/SessionStoreUtils.kt` | `configureSessionStoreAutoSave()` 全局固定文件 + 内部 `resolve<Bot<*>>()` | 改签名为 `configureSessionStoreAutoSave(bot: Bot<*>)`，按 slot 目录注册保存，**去掉内部 resolve** |
| 13 | `yogurt/.../util/LoggingUtils.kt` | `configureEventLogging()` 全局 + 内部 `resolve<Bot<*>>()` | 改签名为 `configureEventLogging(bot: Bot<*>)`，加账号 tag（`slotId/uin`），**去掉内部 resolve** |
| 14 | 新增 `gateway/` 模块 | 无 | TokenRegistry、SlotManager、登录流程、持久化、admin 接口、`/gateway/*` 路由 |

### 9.2 不需要改的

- `acidify-milky-bridge/.../api/handler/*.kt`（69 个业务 handler）—— 全是 `MilkyContext.(T) -> R`，靠 receiver，不直接引全局；
- `acidify-core` / `acidify-bot`；
- `milky/Types.kt`、`transform/*`；
- `yogurt/tools/gen_openapi.py`（仅在补登录接口时追加 path）。

### 9.3 关键实现约束

- `MilkyContext` 的 `eventFlow` 已是 per-instance（`extraBufferCapacity=100`, `DROP_OLDEST`），多 slot 天然各自一条，不串事件；
- 路由分派必须在**进入 handler 之前**完成 token→slot 解析，未命中的请求不得触碰任何 slot 的 `bot`;
- `AcidifyClient.pc/android` 的第 4 参是 `CoroutineScope`（并非 `Application` 专用）；单号版传 `this`(Application)，多号版**必须传 `slot.scope`**，`MilkyContext` 也 `by slot.scope`。一个 `embeddedServer` 仍只需一个 `Application`，无需多 server。

### 9.4 per-slot 依赖注入策略（已定：显式注入，不用 keyed DI）

**决策：** per-slot 的 `Bot` / `MilkyContext` 一律**显式构造注入**，`acidify-milky-bridge` 与 yogurt 内部不再从 Ktor DI 解析 `Bot<*>`；Ktor DI 仅保留给**进程级单例**（`TokenRegistry`、`SlotManager`、共享 `HttpClient`、gateway 配置）。

**为什么不走 Ktor 的 keyed / `@Named` DI：**

1. Ktor DI 容器挂在 `Application` 上（`application.dependencies`），多 slot 共用同一个 `embeddedServer`/`Application`，把 N 个 bot 塞进去本质仍是「进程全局表」——作用域正是本方案要消灭的，只是把单例换成「全局 keyed map」。
2. `resolve<Bot<*>>()` 全仓有 **7 处**调用点（见下表）；keyed DI 要为每处补一个 key，而 key 只能从 `call.attributes[slot]` 再解析出来，绕一圈回到「传 slot」，纯增样板。
3. 显式注入把「一个 ctx 只属于一个 bot」变成**编译期事实**；keyed DI 把它降级为运行时字符串匹配，key 传错即静默串号（§11 #1）。为少改 7 个签名把最危险的不变量交给运行时，不划算。

**7 处 `resolve<Bot<*>>()` 的处置（目标：全仓归零，仅 MilkyContext 单号兼容回退保留）：**

| 文件 | 现状 | 改为 |
|---|---|---|
| `acidify-milky-bridge/.../MilkyContext.kt` | `init` 内 `resolve<Bot<*>>()` | 构造函数注入 `bot`；`bot` getter 优先返回注入值（仅单号兼容路径回退 DI） |
| `acidify-milky-bridge/.../event/Webhook.kt` | `dependencies.resolve<Bot<*>>()` | `ctx.bot`（`MilkyContext` 已暴露 `bot` getter） |
| `acidify-milky-bridge/.../api/LoginProtect.kt` | `application.dependencies.resolve<Bot<*>>()` | `call.attributes[BotSlotKey].ctx.bot` 或 `slot.ctx.isBotOnline` |
| `yogurt/.../util/SessionStoreUtils.kt` | `dependencies.resolve<Bot<*>>()` | 改为收参 `configureSessionStoreAutoSave(bot: Bot<*>)` |
| `yogurt/.../util/LoggingUtils.kt` | `dependencies.resolve<Bot<*>>()` | 改为收参 `configureEventLogging(bot: Bot<*>)` |
| `yogurt/.../debug/FaceDetails.kt` | `application.dependencies.resolve<Bot<*>>()` | 改为收参 `configureDebugFaceDetailsApi(ctx: MilkyContext)`（每 slot 各自挂载或全局关闭） |
| `yogurt/.../BotBootstrap.kt` | `runBotLogin()` 内 `resolve<Bot<*>>()` | 本就在 slot 内，直接用局部 `bot` 变量 |

**迁移顺序（配合 9.1 依赖序）：** 先 `Paths` 实例化 + `YogurtConfig.load(path)`，再 `buildBot(slot)`，再给 `MilkyContext` 加注入参数并切 test，最后逐一把上表 7 处 `resolve` 清掉；收尾用 `grep -rn "resolve<Bot" .` 断言只剩 `MilkyContext` 单号兼容那一处。

**时序注意：** `MilkyContext.init` 里的 `resolve` 原本在 `ApplicationStarted` 事件时才执行；改为注入后不再依赖该时序。但**单号兼容回退分支**仍走 DI，需在 Phase 0 确认没有在 `ApplicationStarted` 之前访问 `ctx.bot` 的调用点，否则会拿到未初始化的 `lateinit`。

### 9.5 关键实现决策记录（已定，均为 A 方案）

以下 8 项已拍板，实现时不得再改回 B 方案。

| 编号 | 决策点 | 选择 | 落点 |
|---|---|---|---|
| A1 | 收集器启动方式 | `slot.start()` 显式 `launch`，**删除 `ApplicationStarted` 依赖**，支持运行时扫码加号 | 9.1 #4/#10、7.4 步骤 3 |
| A2 | 协程 scope | 每 slot 独立 `SupervisorJob`，传给 `AcidifyClient.pc(scope=...)` 且 `MilkyContext by slot.scope` | 9.1 #3/#4、7.5 |
| B1 | HttpClient | 进程级共享一个（`ClientConfig.httpClient`），该 client 无 cookie 状态、跨号安全 | 9.1 #3、7.5 |
| B2 | 配置加载 | `YogurtConfig.load(path)` 只读、去交互式 `readln`、load 内不 `halt` | 9.1 #2 |
| B3B4 | 全局副作用 | `halt`/banner/10s 延迟/`signApiUrl` 校验下沉 per-slot，故障置 `FAILED`+`last_error`，禁 `halt` | 7.2、7.5、9.1 #11 |
| B5 | slot 重启 | `slot.stop()` 主动关闭该 slot 名下 `/event` WS/SSE 连接 | 7.3、7.5 |
| B6 | 插件短路 | Phase 0 先实测 401 是否短路后续插件；不断路则合并为单一 Authorize 插件 | 9.1 #6、12.2 待补 |
| C | eventFlow replay | 保持无 replay，仅文档写明「晚连丢历史、webhook 与 `/event` 广播互不阻塞」 | 7.5、9.3 |

> 建议在 12.2 增一条验收：**正确/错误 token 下 `/api` 只经过一次 `respond`，不出现二次响应错误**（验证 B6）。

---

## 10. 状态、错误码与边界约定

### 10.1 Gateway 错误码

| 场景 | HTTP | 建议 retcode | 说明 |
|---|---:|---:|---|
| 缺少/非法/已吊销 token | 401 | -401 | 不进入任何 handler |
| 未登录 QQ | 200 | -403 | 透传 slot 返回 |
| 参数错误/资源不存在 | 按业务 | -400/-404 | 透传 slot 返回 |
| 登录会话不存在/过期/取消 | 404/410 | -410 | `login_id` 失效 |
| 待登录 slot 达上限/频率超限 | 429 | -429 | 返回 Retry-After |
| 重复 QQ 号已存在 | 409 | -409 | 停止临时 slot |
| slot 正在启动/重连/暂不可用 | 503 | -503 | 可带 Retry-After |
| slot 内部错误 | 200 | -500 | 透传 slot 返回 |

### 10.2 Slot 运行状态

```text
STARTING         已建 Bot，未登录/未就绪
WAITING_QR       未登录，等待扫码（新号/临时 slot）
WAITING_CONFIRM  已扫码，等待手机确认（可选细分）
ONLINE           connectionState == Online
RECONNECTING     登录过但暂时断开，ReconnectPolicy 自动重连中
LOGIN_REQUIRED   已有账号 session 失效，需 token 取二维码
STOPPING         收到停止信号
STOPPED          已停止
FAILED           启动/运行失败（记录 last_error）
```

### 10.3 登录状态轮询幂等性

- `ONLINE` 前可重复轮询；
- 首次进入 `ONLINE` 生成 token 并记 `token_delivered_at`，响应返回一次 `token`；
- 之后重复轮询仍 `state=online` + `uin/nickname`，但**不含明文 token**；
- 客户端首次响应丢失时，通过管理端重新签发/重新登录恢复（必须定义可恢复路径）。

---

## 11. 风险与约束（逐项确认）

1. **Token 配错会静默串号**：URL 看不出账号，拿 A 的 token 会安全操作 A。客户端保存 token 后应先调 `/api/get_login_info` 确认 `uin/nickname`；访问日志记录解析出的 account_id。
2. **Token 泄漏即账号失陷**：≥256 bit 高熵、只存 hash、禁止明文入日志/错误/DB、强制 HTTPS 或内网、对 `Authorization`/`access_token` 脱敏、支持轮换吊销。
3. **不要把 token 放普通 HTTP URL**：仅 WS/SSE 浏览器场景用 `access_token` query；注意反代日志、浏览器历史、Referer；Gateway 对 query 脱敏。
4. **未登录的 login/start 是公开攻击面**：按 IP/全局限流、限制最大 pending slot、二维码有效期、自动清理临时目录 + `bot.shutdown()`；否则可被刷爆内存/CPU。
5. **同一 QQ 号绝不能同时两个 Bot**：扫码后查 uin 去重，已存在则销毁临时 slot，告知用已有 token 或管理员处理。
6. **登录 token 只返回一次**：记 `token_delivered_at`；响应丢失的恢复路径由管理端/重登提供。
7. **进程内 token 权限等同完整账号操作**：Milky 的 `file://` 等 URI 能力意味着持有某账号 token 可读该进程可读文件；对外暴露前评估客户端可信度。
8. **没有进程级隔离（本方案最大风险）**：
   - 一个 slot 的 `OutOfMemoryError` 或不可恢复的 native/协议崩溃会拖垮**整个进程、所有账号**；
   - 缓解：严格 `-Xmx` 预算 + 全局最大账号数 + 每 slot 独立 `SupervisorJob` + 逐事件 try/catch + 监控单号内存；
   - 若业务要求「一个号崩不影响其他号」的强隔离，应回到多进程方案。
9. **长连接同进程内共享事件循环**：`/event` 的 WS/SSE 与所有 slot 共用同一 Ktor engine 的 IO/协程池；单个慢消费者或大量 SSE 连接可能影响其他账号。缓解：限制每账号事件连接数、SSE 流控、超时；不再需要「反代不缓冲」这类问题（因为不经过反代）。
10. **单进程本身就是单点**：进程挂 = 所有账号不可用，需 systemd/Windows 服务守护 + 监控；比多进程方案的「Gateway 单点」更集中。
11. **无法按账号独立升级/换 jar**：所有账号绑定同一份代码与同一 acidify 版本；多进程方案可单号升级。
12. **Android/Harmony 首登 stdin 串行**：`readln()` 是进程级 stdin，多号并发验证码必然错乱；必须把 Android 首登串行化，或改 Web 流程（推荐）。
13. **内存线性增长但无独立上限**：每个 Bot 的缓存、连接、线程叠加在同一 JVM；账号多时需实测并对上限做硬门槛。
14. **目录/配置隔离**：每 slot 独立 `slot_id` 目录、`config.json`、`session-store*.json`、`qrcode.png`、`slot.log`；不要跨 slot 复制 session；不要在 Bot 运行时改写其 `config.json`（Yogurt 启动会读写并重写）。
15. **二维码/登录超时**：多 pending 登录的 `qrcode.png` 不能共用（每 slot 独立目录）；PC 扫码可并行，Android 见 #12。
16. **配置/文档/版本对齐**：`configVersion`、OpenAPI schema 来源 `Types.kt`、acidify 版本统一管理；路由只做分派，不承担字段转换。
17. **客户端 token 生命周期**：支持每账号多 token、独立吊销、轮换宽限期；停用/删除立即吊销；重启后从持久化恢复映射。
18. **Webhook 出站是 SSRF 面**：限 `http/https`，默认禁回环/内网/链路本地，确需内网接收时白名单；外部强制 HTTPS。
19. **Webhook 外发含敏感正文**：接收端必须可信；`accessToken` 加密存储、日志/接口脱敏；禁止打印完整 URL query。
20. **Webhook 投递不保证送达**：至多一次、无重试、背压丢最旧；关键通知需接收端去重/补偿。
21. **巡检不能只看进程存活**：需按账号暴露 `uin/nickname/connectionState/最近错误/内存`，否则「进程活着但某号掉线」不可见。
22. **收集器启动不依赖 `ApplicationStarted`（A1）**：运行时 `login/start` 新建 slot 必须由 `slot.start()` 显式 `launch` 收集器，否则新号收不到事件、`bot` 未初始化。
23. **scope 必须 per-slot（A2）**：`AcidifyClient.pc(scope=slot.scope)`、`MilkyContext by slot.scope`，禁止传 `Application` scope，否则单号异常波及整进程。
24. **共享 HttpClient 的前提（B1）**：现 `HttpClient` 只装 `ContentNegotiation`、无 cookie 状态才可跨号共享；将来若加入 per-account cookie/认证态，须改回每 slot 独立。
25. **共享进程禁 `halt`（B3B4）**：任何 slot 故障置 `FAILED`+`last_error`，不得 `halt()`；`signApiUrl` 缺失只影响该号。
26. **slot 重启必须断旧 `/event`（B5）**：否则旧连接挂在停止的 slot 上变成僵死流；需维护 slot↔连接映射。
27. **插件短路待验证（B6）**：`apiAuth`/`apiLoginProtect` 401 后是否短路后续插件需 Phase 0 实测，必要时合并为单一 Authorize 插件，避免二次 `respond`。

---

## 12. 验收测试清单

### 12.1 基础功能

- [ ] 只启动一个进程、一个对外端口；不存在任何「Worker 端口」；
- [ ] Gateway 启动后自动拉起所有 `enabled=true` 账号 slot，状态可查询；
- [ ] 新账号 `/gateway/login/start` → 取二维码 → 扫码成功，`login/status` 返回 `online` 及一次性 token；
- [ ] 同一 `login_id` 第二次轮询不再返回明文 token；
- [ ] 用该 token 调 `/api/get_login_info` 返回正确 `uin/nickname`；
- [ ] 用该 token 调 `/api/send_group_message` 从对应 QQ 号实际发出；
- [ ] `/event?access_token=TOKEN` 只收到该账号事件，`self_id` 一致；
- [ ] 两个账号各自 token 在同一进程同一端口并行操作，互不串号；
- [ ] 只有一份 `/docs/` 与一份 `/docs/openapi.json`，无任何账号路径段。

### 12.2 认证与安全

- [ ] 无/错误/已吊销 token 均 401，不进入任何 handler；
- [ ] 同账号可吊销旧 token 轮换新 token，旧 token 立即失效；
- [ ] 日志中看不到任何完整 token（Header/query/错误均已脱敏）；
- [ ] `POST /gateway/login/start` 超频率/待登录上限返回 429，超时 slot 被 `shutdown()` 并清理目录；
- [ ] 重复扫描已有 QQ 号时临时 slot 被停止，不产生两个同号 Bot。
- [ ] 正确/错误 token 下 `/api` 只经过一次 `respond`，无二次响应错误（验证 B6 插件短路）。

### 12.3 隔离与故障恢复

- [ ] 让某个 slot 触发异常/停止，其他 slot 的 `/api` 与 `/event` 不受影响（协程隔离有效）；
- [ ] **运行时** `/gateway/login/start` 新建的 slot 能立即收到 `/event` 并向 webhook 推送（验证 A1：不依赖 `ApplicationStarted`）；
- [ ] slot 重启后，其旧 `/event` WS/SSE 连接被主动关闭，客户端重连后拿到新 slot 的流（验证 B5）；
- [ ] 单 slot 重启后 session 有效则自动恢复在线，原 token 继续可用；
- [ ] session 失效后用原 token 调 `/gateway/qrcode` 取新码，重扫后 token 不变；
- [ ] Gateway 重启后账号映射、token hash、数据目录恢复；
- [ ] 多账号同时登录/发消息/连 WS+SSE，无串事件、无串请求；
- [ ] 大请求体/文件上传正常，无明显截断；
- [ ] SSE 实时到达（无整包缓冲）；WS 长连接稳定；
- [ ] 压测下记录单进程内存曲线，确认 `-Xmx` 预算足够、未出现跨 slot 拖垮。

### 12.4 文档

- [ ] `/docs/` 加载唯一 `openapi.json`；
- [ ] Authorize 填 token 后 Try it out 自动带 `Authorization: Bearer`；
- [ ] 切 token 后路由到另一账号；
- [ ] 登录辅助接口说明清晰（无 Bearer、用 `login_id`）；
- [ ] 公开文档不含管理员接口、不含真实 token。

### 12.5 Webhook 事件推送

- [ ] 默认地址配置后，`inherit` 账号事件推到默认地址；
- [ ] 未配置任何有效地址时安静跳过、不报错；
- [ ] 账号 `override` 后仅推账号地址，不再推默认；
- [ ] `DELETE .../webhook` 后回落默认；
- [ ] 账号 `disabled` 后即使默认启用也不推；
- [ ] 多账号共用默认地址时，接收端按 `self_id` 区分；
- [ ] `accessToken` 非空时请求头带 `Authorization: Bearer`，日志无明文；
- [ ] 接收端不可达/超时仅记日志，不影响其他账号推送与本地 `/event`。

---

## 13. 实现分期建议

> 不代表当前已实施。

### Phase 0：能力验证（先验证再编码）

- 在**同一 JVM** 内 new 两个 `Bot` 分别登录两个号，验证：互不串事件、session 各自落盘、`connectionState` 独立、内存叠加符合预期；
- 验证 `MilkyContext` 注入 bot 的兼容改法（构造参数 + 回退 DI）；
- 验证路由级插件把 slot 写入 `call.attributes` 后，`serve()` 用 slot.ctx 执行正确；
- 验证 WS/SSE 按 token 选 `eventFlow` 可行；
- 验证 Android 首登 stdin 串行的实际阻塞行为。

### Phase 1：BotSlot 核心

- `Paths` 实例化、`YogurtConfig.load(path)`、`buildBot(slot)`；
- `SlotManager`：创建/启动/就绪判定/停止/重启/退避/并发上限；
- 单端口 server + `TokenRouter` 插件 + slot 注册表；
- 基础错误码、管理鉴权、健康检查（按账号）。

### Phase 2：Token 登录流程

- `login/start|qrcode|status|cancel`；`login_id` 过期清理；
- 登录成功签发一次性 token、hash 持久化；uin 去重；
- 已有账号 token 鉴权重新扫码 `/gateway/qrcode`、`/gateway/status`。

### Phase 3：事件流与单一文档

- `/event` WS/SSE 按 token 选 slot.eventFlow；
- 单份 Swagger 与登录接口合并；
- OpenAPI 强制 Bearer；更新生成器。

### Phase 4：稳定性与安全加固

- token 轮换/吊销/多 token、admin 审计；
- 登录限流、pending 上限、账号数上限、内存监控；
- 日志脱敏、TLS/反代说明、崩溃恢复；
- 完整验收与故障演练（含单 slot 崩溃不扩散验证）。

---

## 14. Webhook 事件推送设计

### 14.1 目标与范围

在不改变现有 Milky 事件结构的前提下，**默认通过 Webhook 推送事件**：把某账号事件（消息接收、撤回、群/好友变更、离线等）以 HTTP POST 推送到外部服务。`/event`（WS/SSE）仍保留给需实时直连的客户端，不是默认通知路径。配置两层：

- **全局默认推送地址**：网关级唯一，所有「跟随默认」账号共用；
- **账号级覆盖**：账号可单独设自己的地址，设置后仅推该账号；取消后回落默认。

> 复用现有 slot 侧 webhook 能力（`milky.webhook.endpoints` + `event/Webhook.kt`）。Gateway 只负责「默认/覆盖」解析与下发，不新增事件转发链路。

### 14.2 配置模型

全局默认配置（`gateway.json` / `gateway.db`）：

```jsonc
{ "webhook": { "enabled": true, "url": "", "accessToken": "" } }
```

账号覆盖字段（并入 Account 记录，见 6.1）：

```text
webhook_mode          inherit | override | disabled   // 缺省 inherit
webhook_url           仅 override 有效
webhook_access_token  仅 override 有效
```

三态语义：

| webhook_mode | 生效推送地址 | 说明 |
|---|---|---|
| `inherit`（默认） | 全局默认（默认 `enabled` 且 `url` 非空） | 跟随默认；默认未启用则本账号不推送 |
| `override` | 账号 `webhook_url` | 忽略默认 |
| `disabled` | 无 | 显式关闭；默认启用也不推 |

「取消设置」＝ 账号改回 `inherit` 并清空覆盖字段，生效地址回落默认。

### 14.3 生效配置解析

```text
resolve(account):
  if account.webhook_mode == disabled: return none
  if account.webhook_mode == override and account.webhook_url != "":
      return { url: account.webhook_url, accessToken: account.webhook_access_token, source: "account" }
  if default.enabled and default.url != "":
      return { url: default.url, accessToken: default.accessToken, source: "default" }
  return none
```

结果附带 `source`（`account` / `default` / `none`）便于排障。

### 14.4 下发到 slot

Gateway 生成/更新某账号 slot 的 `config.json` 时写入：

```jsonc
"milky": { "webhook": { "endpoints": [ { "url": "<生效 url>", "accessToken": "<生效 token>" } ] } }
```

- 生效地址存在 → 写单项 `endpoints`；不存在 → `"endpoints": []`；
- slot 内 `event/Webhook.kt` 订阅**自己的** `ctx.eventFlow`，把每个事件 POST 到该 URL，`accessToken` 非空时附加 `Authorization: Bearer`；
- **生效时机**：webhook 配置在 slot 的 `config.json`，修改默认/覆盖后须 `slot.stop()` → 重写 config → `slot.start()` 生效；严禁在 Bot 运行时并发改写其 `config.json`。可选优化：仅当生效地址实际变化时才重启该 slot。

### 14.5 推送报文格式

请求：`POST <webhook.url>`，头 `Content-Type: application/json`，可选 `Authorization: Bearer <accessToken>`。

报文体＝与 `/event` 完全一致的 Milky `Event` JSON（`event_type` 判别，含 `time`、`self_id`、`data`）：

```json
{
  "event_type": "message_receive",
  "time": 1735600000,
  "self_id": 10001,
  "data": { "...": "同 /event 的 IncomingMessage 结构，字段不变" }
}
```

- 多账号共用默认地址时接收端用 `self_id` 区分；
- 字段与 `/event`、SSE、WS 完全一致，接收端复用同一套解析。

### 14.6 投递语义（沿用现有实现）

`event/Webhook.kt` 现有行为：

- 每 endpoint 独立收集器，慢接收端不阻塞其他 endpoint；
- 每 endpoint 最多 16 并发在途（`WEBHOOK_MAX_IN_FLIGHT_PER_ENDPOINT = 16`），达上限收集器挂起、`eventFlow` 按 `DROP_OLDEST` 丢最旧；
- 连接超时 5s、请求超时 15s；
- 发送失败仅记日志、**不重试**；整体**至多一次、尽力而为**。

普通通知可用；「不能丢」的关键业务需接收端去重/补偿，或后续加可靠队列。

### 14.7 管理接口（不进公开 Swagger）

| 方法与路径 | 说明 |
|---|---|
| `GET /gateway/admin/webhook/default` | 读全局默认 |
| `PUT /gateway/admin/webhook/default` | 设/改全局默认 |
| `GET /gateway/admin/accounts/{account_id}/webhook` | 读账号覆盖及生效结果（含 `source`） |
| `PUT /gateway/admin/accounts/{account_id}/webhook` | 设账号覆盖 |
| `DELETE /gateway/admin/accounts/{account_id}/webhook` | 取消覆盖，回落默认 |

变更后按 14.4 重建并重启受影响 slot；响应体返回 `effective { url, source }`。

### 14.8 安全与风险

- **敏感内容默认外发**：默认启用即主动外发事件正文，接收端必须可信；外部地址强制 HTTPS；不需要时显式 `disabled` 或清空默认 `url`；
- **SSRF**：限 `http/https`，默认禁回环/内网/链路本地，确需内网时白名单；
- **accessToken 保密**：加密存储、日志/接口脱敏，禁止打印完整 URL query；
- **配置即代码**：默认/覆盖写入 slot `config.json`，注意权限、不与 Bot 并发写；
- **投递不保证**：至多一次、无重试、背压丢最旧。

---

## 15. 附：现有可复用资产与参考文件

- 单账号启动与路由：`yogurt/src/commonMain/kotlin/YogurtApp.kt`、`BotBootstrap.kt`、`Paths.kt`、`Main.kt`
- 配置模型：`yogurt/src/commonMain/kotlin/config/*.kt`（`YogurtConfig.kt`、`ProtocolConfig.kt`、`MilkyConfig.kt`、`WebhookConfig.kt` 等）
- session / 日志 / 平台工具：`yogurt/src/commonMain/kotlin/util/SessionStoreUtils.kt`、`LoggingUtils.kt`、`PlatformUtils.kt`
- Milky API 与事件类型（OpenAPI schema 来源）：`acidify-milky-bridge/src/commonMain/kotlin/milky/Types.kt`
- Milky 路由挂载与 ctx：`acidify-milky-bridge/src/commonMain/kotlin/Configure.kt`、`MilkyContext.kt`
- Milky 业务 handler（69 个，均 `MilkyContext.(T)->R`，不改）：`acidify-milky-bridge/src/commonMain/kotlin/api/handler/*.kt`、`api/HttpRoutes.kt`
- Milky 鉴权/事件流：`acidify-milky-bridge/src/commonMain/kotlin/api/Auth.kt`、`api/LoginProtect.kt`、`event/Auth.kt`、`event/WebSocket.kt`、`event/SSE.kt`、`event/Webhook.kt`
- 单一 Swagger 生成器与资源：`yogurt/tools/gen_openapi.py`、`yogurt/src/jvmMain/resources/swagger/`
- 协议与 Bot 运行时（多实例安全，无需改）：`acidify-core/`、`acidify-bot/`

---

## 16. v2 修订：账号区分为「访问 token 唯一机制」与实现落点核对

> 本节为 v2 修订新增，用于（1）把「按 token 区分账号」定为唯一方案，（2）记录对照代码后的实现落点与关键骨架。协议核心（`acidify-core` / `acidify-bot`）与 69 个业务 handler 均不改。

### 16.1 为什么只能用 token，而不是 `self_id` 或 URL 账号路径

1. **Milky 1.4 的 API 请求体没有 `self_id` 字段**：`milky/Types.kt` 里 `self_id` 只出现在 `Event` 各子类型（如 `Event.MessageReceive.selfId`），而所有 `ApiEndpoint.*Input`（如 `SendGroupMessageInput` 仅含 `group_id` / `message`）都不含账号标识。因此「客户端在请求体里带 `self_id`」在本仓协议 DTO 上并不存在，除非篡改自动生成的类型，不可取。
2. **`self_id` 只能路由、不能认证**：即便另加一个 `X-Self-Id` 头，它也证明不了调用者对该账号有权限——任何人填别人的 uin 都能冒充。token 同时承担「认证 + 路由」双职责，天然堵住串号；`self_id` 放行等于把越权当默认。
3. **URL 账号路径（`/accounts/<id>/...`）** 与「单端口、单 base URL、单份 Swagger」目标冲突，且把账号暴露在访问日志与浏览器历史里。

**结论（收敛决议）：** 入站唯一用 `Authorization: Bearer <token>`（HTTP）与 `?access_token=<token>`（WS / SSE）区分账号；`self_id` 只作为**出站事件**里的账号标识，**绝不作为入站路由依据**。此前讨论的 `X-Self-Id` 请求头方案作废。

### 16.2 实现落点核对（对照当前代码，2026-12-31）

| 项 | 文档旧述 | 代码实况（已核对） |
|---|---|---|
| 业务 handler 数 | 69 | ✅ `api/HttpRoutes.kt` 的 `apiHandlers` 恰为 69 项 |
| `resolve<Bot<*>>()` 调用点 | 7 处 | ✅ 7 处：`MilkyContext.kt:50`、`api/LoginProtect.kt:14`、`event/Webhook.kt:37`、`debug/FaceDetails.kt:10`、`util/LoggingUtils.kt:117`、`util/SessionStoreUtils.kt:45`、`BotBootstrap.kt:85` |
| 当前 token 比较 | `!=` 字符串比较 | ✅ `api/Auth.kt:14`、`event/Auth.kt:15-16` 均为 `!= "Bearer ${ctx.httpAccessToken}"` / `!= ctx.httpAccessToken`（应改哈希查表 + 常量时间比较） |
| `Paths` | 固定文件名 object | ✅ `Paths.kt:5` `object Paths`，`config.json` / `session-store.json` / `qrcode.png` 相对 CWD |
| Bot 在线判定 | 未知 | ✅ 可直接读 `Bot.isOnline`（`Bot.kt:82`）与 `client.connectionState`（`AcidifyClient.kt:81`），无需 HTTP 轮询 |
| 上下文接收者载体 | — | ✅ 仓库已用 `context(expr){ }` 引入上下文（`YogurtApp.kt:121`、`MediaSourceScope.kt:43`），多 slot 分派可直接复用 |

### 16.3 关键代码骨架（token → BotSlot）

> 以下为落地骨架，接口名以仓库现状为准；正式实现时按 §9 顺序落文件，并保持 69 个 handler 与 `Types.kt` 不变。

**(a) 路由属性键与 slot（`acidify-milky-bridge`）**

```kotlin
package org.ntqqrev.acidify.milky

import io.ktor.util.AttributeKey
import org.ntqqrev.acidify.bot.Bot

/** 每个在册账号一个实例：Bot + 自己的 MilkyContext + 独立 scope。 */
public class BotSlot(
    public val accountId: Long,
    public val bot: Bot<*>,
    public val ctx: MilkyContext,
)

public val BotSlotKey: AttributeKey<BotSlot> = AttributeKey("acidify.BotSlot")
```

**(b) token 注册表（进程级；只存 hash，不存明文）**

```kotlin
public class TokenRegistry(
    private val byHash: MutableMap<String, BotSlot> = mutableMapOf(),
) {
    public fun bind(token: String, slot: BotSlot) { byHash[sha256Hex(token)] = slot }
    public fun revoke(token: String) { byHash.remove(sha256Hex(token)) }
    /** 未命中返回 null —— 调用方必须 401，禁止回落默认账号。 */
    public fun lookup(token: String): BotSlot? = byHash[sha256Hex(token)]
}
```

`sha256Hex` 用仓库既有 hash（`internal.crypto.hash.SHA256`）或 KMP 等价实现；查表用哈希等值匹配（哈希本身不暴露 token，如要求严格常量时间，再对哈希做 constant-time 比较）。

**(c) 鉴权 + 路由插件（替换 `api/Auth.kt` / `event/Auth.kt` 的 `!=` 比较）**

```kotlin
// /api：只认 Authorization: Bearer
val raw = call.request.headers["Authorization"]?.removePrefix("Bearer ")?.trim().orEmpty()
// /event：Header 或 ?access_token=（浏览器 WS/SSE 不能设 Header）
val token = raw.ifEmpty { call.request.queryParameters["access_token"].orEmpty() }
val slot = registry.lookup(token)
    ?: return@onCall call.respond(HttpStatusCode.Unauthorized) // 不写日志明文 token
val _ = call.attributes.put(BotSlotKey, slot)
```

**(d) `serve()` 用 `slot.ctx` 执行业务（handler 不动）**

```kotlin
val slot = call.attributes[BotSlotKey]                 // 由 TokenRouter 写入
if (slot.bot.connectionState.value !is ConnectionState.Online) {
    return@post call.respond(ApiGeneralResponse("failed", -403, "Bot is not logged in"))
}
result = context(slot.ctx) {                            // 引入 MilkyContext 上下文接收者
    withMediaSourceScope(onDisposeFailure = { s, e ->
        slot.ctx.bot.client.createLogger("HttpModule").e(e) { "释放 $s 失败" }
    }) {
        handler.handleRaw(rawPayload)                   // receiver = slot.ctx，69 个 handler 原样
    }
}
```

**(e) `MilkyContext` 支持显式注入 bot + scope（去掉 `ApplicationStarted` 依赖）**

```kotlin
public open class MilkyContext(
    /* 现有参数 application/implName/... 保留 */
    injectedBot: Bot<*>? = null,
    scope: CoroutineScope? = null,
) : CoroutineScope by (scope ?: application) {
    private var _bot: Bot<*>? = injectedBot
    public val bot: Bot<*> get() = _bot ?: error("MilkyContext.bot 尚未注入")
    /** 由 slot.start() 显式调用；运行时扫码新建的 slot 不再等 ApplicationStarted。 */
    public fun startCollectors(onEvent: suspend (org.ntqqrev.milky.Event) -> Unit) {
        val b = bot
        launch { b.events.collect { transformBotEvent(b, it)?.let { e -> onEvent(e) } } }
    }
}
```

### 16.4 收敛清单

- **账号区分**：仅 token（`Bearer` / `access_token`）→ 进程内 `BotSlot`；`self_id` 仅用于出站事件标识。
- **不引入**：`X-Self-Id` 请求头、`/accounts/<id>/` 路径前缀、内部 Worker token、反向代理。
- **不改变**：Milky API 输入输出结构、`milky/Types.kt`、69 个 handler、`acidify-core` / `acidify-bot`。

---

## 修订记录

| 版本 | 日期 | 变更 |
|---|---|---|
| v1 | — | 初版设计稿（单进程多 Bot、token 路由）。 |
| v2 | 2026-12-31 | 明确「访问 token 为账号区分唯一机制」，废弃 `X-Self-Id` 请求头方案；新增 §16 代码落点核对与骨架；修正 §9.1 #7 的 ctx 注入写法为 `context(slot.ctx){ ... }`。 |
| v3 | 2026-12-31 | 落地 Phase 0/1：`Paths` 实例化、`GatewayConfig`（accounts + 每账号 token）、`BotSlot`/`TokenRegistry`/`BotSlotKey`、`MilkyContext` 注入 bot+scope+`startCollectors()`、`apiAuth`/`eventAuth` 按 token 写 `call.attributes`、`serve` 用 `context(slot.ctx)` 分派、per-slot session/日志/webhook；`:acidify-milky-bridge:compileKotlinJvm`、`:yogurt:compileKotlinJvm`、`:yogurt-jvm:compileKotlin` 均通过。 |

> 文档结束。当前仅产出设计文档，尚未开始改造；实施前请按第 9 节、第 13 节 Phase 0 先在单 JVM 内验证「多 Bot 并行登录 + 路由分派 + 事件隔离 + 内存预算」再进入编码。
