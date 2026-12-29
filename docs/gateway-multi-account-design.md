# Yogurt 多账号 Gateway 开发设计文档

> 状态：设计稿（仅文档，尚未开始改造）
> 适用范围：`E:\project\ai-qq` 仓库中的 Yogurt / Acidify 多账号网关方案
> 设计目标：**一个对外服务入口、一个对外端口、一份 Swagger、同一套 `/api` 路径；账号由请求携带的访问 token 区分，内部自动为每个账号运行一个独立的单账号 Worker。**

---

## 1. 背景与目标

### 1.1 当前状态

当前 Yogurt 是单账号运行时：

- 一份 `config.json` 只有一组 `protocol` 配置（单个 `uin`、`os`、签名配置等）；
- `initializeBot()` 只创建一个 `Bot`，并作为唯一的 `Bot<*>` 依赖注入；
- 只有一套 `MilkyContext`、一条 `eventFlow`；
- 只监听一个 HTTP 端口，`/api`、`/event`、`/docs` 都服务于这个唯一账号；
- 登录凭据、二维码、session 保存在进程工作目录的固定文件名中：`config.json`、`session-store.json`、`qrcode.png`。

因此当前版本不能在同一进程、同一端口内登录多个 QQ 账号。

### 1.2 本次改造目标

改造后系统满足：

1. **只启动一个对外服务入口（Gateway）**，对外只监听一个端口；
2. **对外只需要访问一个网关地址**，例如 `http://GATEWAY:3000`；
3. **只提供一份 Swagger**：`/docs/` 与 `/docs/openapi.json`；
4. 客户端仍然调用标准的 Milky 路径：`POST /api/...`、`/event`，URL 中**不包含账号 ID**；
5. 账号通过请求携带的访问 token 区分：
   - HTTP API：`Authorization: Bearer <TOKEN>`；
   - WebSocket / SSE：`?access_token=<TOKEN>`（服务端客户端也可以使用 Authorization Header）；
6. Gateway 内部为每个账号自动启动、监控、重启一个**独立的单账号 Yogurt Worker**；
7. 支持“扫码登录成功后由 Gateway 签发访问 token”，之后客户端每次请求只带 token 即可操作对应账号；
8. 不同账号的 Worker 在进程、端口、目录、session、事件流上完全隔离；
9. Worker 端口只绑定 `127.0.0.1`，外部不可直接访问。

### 1.3 非目标 / 边界

- 不修改 Acidify 的 QQ 协议实现和签名实现；
- 不在单个 Yogurt 进程内实现多 `Bot`；
- 对外 URL 不再使用 `/accounts/<id>/...` 这类账号路径前缀；
- 不要求每个账号一份 Swagger；
- 不改变标准 Milky API 的输入输出结构；
- 本文档只定义设计与实现约束，不包含实施代码。

### 1.4 核心设计决策

| 决策点 | 选择 |
|---|---|
| 对外入口 | 单一 Gateway 服务、单一端口 |
| 账号隔离 | 一账号一个独立单账号 Worker 进程 / JVM |
| 账号识别方式 | Bearer Token → 内部账号/Worker 映射；URL 不带账号 ID |
| Swagger | 仅一份 `/docs/`，使用 `bearerAuth` 授权 |
| 登录方式 | `login_id`（临时登录会话）+ 扫码成功后的长期访问 token |
| Worker 端口 | 仅 `127.0.0.1` 内部端口 + Worker 内部随机 token |
| 事件流 | Gateway 按 token 将 `/event` 代理到对应 Worker |
| Worker 复用 | 直接复用现有可执行产物 `yogurt-jvm-all.jar` |

---

## 2. 术语与凭证模型

本方案中存在多种看起来都像“token”的东西，开发时必须严格区分。

| 名称 | 持有者 | 用途 | 是否对外暴露 |
|---|---|---|---|
| QQ 登录 session（`session-store.json`） | Worker 自己 | 维持 QQ 在线、自动续期；对应 QQ 协议登录态 | 否，绝不由客户端传递 |
| 临时登录凭证 `login_id` | 发起登录的客户端 | 仅用于登录阶段获取二维码、轮询登录状态、领取 token | 仅在登录期间使用，短期有效 |
| 账号访问 token | 客户端 | 后续所有 API / 事件请求的鉴权与账号路由键 | 是，敏感凭证 |
| Worker 内部 token | Gateway 与 Worker | Gateway 访问回环地址上 Worker 的 `/api`、`/event` | 否 |
| 管理员凭证（Admin token） | 运维/管理端 | 账号管理、token 吊销/轮换、Worker 控制 | 不放进公开 Swagger |

### 2.1 重要语义

1. **账号访问 token 不是 QQ 登录 session**；
2. **账号访问 token 不是签名服务的 token**（`pcLagrangeSignToken` 仍只配置在 Worker 内部）；
3. **登录成功后才签发的是“账号访问 token”**；
4. 登录进行阶段使用的是 `login_id`，不是最终的账号访问 token；
5. token 同时承担“鉴权”和“路由到哪个账号”两个职责，因此 token 泄漏等同于该账号被完全控制。

---

## 3. 总体架构

```text
外部客户端（同一 base URL，不同账号使用不同 token）
   │
   │  HTTP  : POST http://GATEWAY:3000/api/...  Authorization: Bearer TOKEN
   │  WS    : ws://GATEWAY:3000/event?access_token=TOKEN
   │  SSE   : GET http://GATEWAY:3000/event?access_token=TOKEN
   │  Docs  : GET http://GATEWAY:3000/docs/
   ▼
┌────────────────────────────────────────────────────────────┐
│ Gateway（唯一对外监听端口，例如 0.0.0.0:3000）             │
│                                                            │
│  1. Token 解析与鉴权（hash 查表）                          │
│  2. 账号路由：token → account → worker                      │
│  3. HTTP / WebSocket / SSE 反向代理                        │
│  4. 登录流程：login_id → 二维码 → 扫码 → 签发访问 token   │
│  5. Worker 生命周期管理：启动、就绪探测、重启、回收        │
│  6. 账号注册表 / token 映射持久化                          │
│  7. 单一 Swagger UI / OpenAPI                              │
└───────────────┬─────────────────────┬──────────────────────┘
                │ 127.0.0.1:<port>    │ 127.0.0.1:<port>
                ▼                     ▼
        ┌───────────────┐     ┌───────────────┐
        │ Worker A      │     │ Worker B      │
        │ 单账号 Yogurt │     │ 单账号 Yogurt │
        │ 内部 token    │     │ 内部 token    │
        └───────────────┘     └───────────────┘
          data/instances/A     data/instances/B
          config.json          config.json
          session-store.json   session-store.json
          qrcode.png           qrcode.png
          worker.log           worker.log
```

### 3.1 Gateway 与 Worker 的边界

**Gateway 负责：**

- 对外唯一端口和唯一 base URL；
- token 校验与 token → Worker 路由；
- 登录会话 `login_id`、二维码获取、状态轮询、token 签发；
- Worker 进程启动、探测、自动重启、停止和回收；
- HTTP / WebSocket / SSE 代理，保持流式和长连接；
- 单一 Swagger 以及 OpenAPI 的鉴权定义。

**Worker 负责：**

- 与 QQ 服务器建立协议连接、登录、扫码、session 持久化；
- 执行全部 Milky API 业务逻辑；
- 生成事件流；
- 自己保存 `session-store.json` 和更新二维码。

Gateway 不理解具体业务参数，只做透明代理；Worker 返回的响应和事件结构保持与当前单账号 Yogurt 完全一致。

### 3.2 为什么采用进程级 Worker

优点：

- 基本复用现有 `yogurt-jvm-all.jar` 和单账号逻辑，不改协议核心；
- 进程级故障隔离：一个账号异常不会影响其他账号；
- 独立目录、独立端口、独立日志、独立 session；
- 可单独重启/升级某个账号。

代价：

- 每个 Worker 有一个 JVM 的固定内存开销；
- Gateway 必须管理多个子进程、端口、日志和退出回收；
- Gateway 自身是单点，需要外部服务管理器守护。

---

## 4. 对外 API 契约设计

### 4.1 地址与端口

- 对外只暴露 Gateway 端口，例如 `0.0.0.0:3000`（或 `8080`，实现时确定后固定）；
- Worker 全部使用 `127.0.0.1` 上的内部端口池（例如 `31000-31999`，或由系统分配）；不得对外网暴露；
- 外部 base URL 只有一个，例如：`http://GATEWAY:3000`。

### 4.2 公开接口一览

| 方法与路径 | 是否需要 token | 说明 |
|---|---|---|
| `GET /docs/`、`GET /docs/*` | 否 | 唯一一份 Swagger UI 及静态资源 |
| `GET /docs/openapi.json` | 否 | 唯一的 OpenAPI 文档 |
| `POST /gateway/login/start` | 否 | 开始一个新的账号登录流程，创建临时 Worker 与 `login_id` |
| `GET /gateway/login/qrcode?login_id=...` | 否（凭 `login_id`） | 返回该登录会话的二维码 PNG 或二维码链接 |
| `GET /gateway/login/status?login_id=...` | 否（凭 `login_id`） | 轮询登录状态；登录成功后一次性返回账号访问 token |
| `POST /gateway/login/cancel` | 否（凭 `login_id`） | 取消登录并销毁临时 Worker |
| `POST /api/*` | 是 | Milky 标准业务接口，按 Bearer token 路由到对应 Worker |
| `GET/WS /event` | 是（Header 或 query） | 对应账号的事件流 |
| `GET /gateway/qrcode` | 是 | 已有账号 session 失效时，获取重新登录二维码 |
| `GET /gateway/status` / `GET /gateway/me` | 是 | 查询当前 token 对应账号及 Worker 在线状态 |

管理接口建议单独实现，使用管理员凭证，默认只允许监听回环或内网访问；不放进公开 Swagger，不对外部客户端暴露。

### 4.3 统一错误响应

建议 Gateway 自身的错误也尽量使用 Milky 的包裹格式，便于客户端统一处理：

```json
{
  "status": "failed",
  "retcode": -401,
  "message": "Invalid or missing access token"
}
```

与 HTTP 状态码配合使用（具体错误码表见第 10 节）：

- 缺少/非法/已吊销 token：HTTP `401`；
- 请求频率超限、待登录 Worker 达到上限：HTTP `429`；
- token 对应 Worker 正在启动/重启/暂不可用：HTTP `503`，返回 Gateway 的 `status: failed`；
- token 合法但 QQ 尚未登录：透传 Worker 的 `{"status":"failed","retcode":-403,"message":"Bot is not logged in"}`；
- Worker 已启动但业务失败：完全透传 Worker 的 `status/retcode/message`；
- 禁止在 token 无效时回退到默认账号或任意其他账号。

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
- 不建议在普通 HTTP API 的 URL query 放 token，避免被代理日志、浏览器历史记录；
- Gateway 校验通过后，将外部 token **替换**为该 Worker 的内部 token 再转发，外部 token 不进入 Worker。

**WebSocket / SSE：**

```text
ws://GATEWAY:3000/event?access_token=<ACCOUNT_TOKEN>
http://GATEWAY:3000/event?access_token=<ACCOUNT_TOKEN>
Accept: text/event-stream
```

- 浏览器原生 WebSocket / EventSource 不能设置自定义 Authorization Header，因此 `/event` 接受 `access_token` 查询参数；
- 服务端客户端也可使用 `Authorization: Bearer <token>`；
- Gateway 必须对访问日志、错误日志中的 `Authorization` 和 `access_token` 参数脱敏。

### 4.5 Token → Worker 路由逻辑

1. 从请求提取 token（Header 或 `/event` query）；
2. 计算 token 的 hash，在 token 表中查找未吊销记录；
3. 找到记录 → `account_id` → 当前 `active_worker_id` → Worker 进程/内部端口；
4. 检查 Worker 是否处于可代理状态（`STARTING/WAITING_QR/ONLINE/RECONNECTING` 分别按规则处理）；
5. 重写 `Authorization` 为 Worker 内部 token，转发到 `http://127.0.0.1:<worker_port>{原 path+query}`；
6. 流式返回响应；
7. 无记录/已吊销/空 token → 401，绝不转发。

---

## 5. 登录与 Token 生命周期

本节定义“扫码登录成功 → 获取访问 token → 后续每次请求携带 token”的完整流程，以及已有账号 session 恢复流程。

### 5.1 新账号登录流程（成功后才签发 token）

```text
客户端                           Gateway                        临时 Worker
  │ POST /gateway/login/start       │                                │
  │───────────────────────────────>│ 校验限流/并发上限              │
  │                                │ 创建 pending login + worker 配置│
  │                                │ 启动 Worker（127.0.0.1:临时端口）│
  │                                │───────────────────────────────>│
  │<── login_id, qrcode_url,       │<── 探测等待二维码就绪 ─────────│
  │    expires_at                  │                                │
  │                                │                                │
  │ GET /gateway/login/qrcode?login_id=...                          │
  │───────────────────────────────>│ 读取 qrcode.png / 二维码链接   │
  │<── image/png 或 text/uri-list  │                                │
  │                                │                                │
  │ （用户用手机 QQ 扫码并确认）    │                                │
  │                                │<── Worker 登录成功、写 session │
  │ GET /gateway/login/status?login_id=...                          │
  │───────────────────────────────>│ 探测 Worker /api/get_login_info│
  │                                │ 得到 uin/nickname、校验 uin 去重│
  │                                │ 生成高熵访问 token、存 hash    │
  │<── state=online, token, uin,   │                                │
  │    nickname（token 只返回一次） │                                │
```

详细步骤：

1. 客户端调用 `POST /gateway/login/start`，不带任何账号 token；可以携带可选的客户端提示字段（例如备注），但不包含 QQ 密码。
2. Gateway 执行限流、全局待登录并发检查，创建 `pending login` 记录和一个全新 `worker_id`（临时实例目录）。
3. Gateway 为该临时 Worker 生成配置并启动它：
   - `protocol.uin = 0`（若管理端指定了期望 uin 可填入）；
   - `milky.http.host = 127.0.0.1`，端口从内部端口池分配；
   - `milky.http.accessToken` 为随机内部 token；
   - 工作目录为独立实例目录，拥有独立 `qrcode.png`、`session-store.json`、日志。
4. Gateway 等待 Worker 启动并生成二维码；状态为 `waiting_qr`。
5. 客户端通过 `GET /gateway/login/qrcode?login_id=...` 获取二维码（推荐返回 `image/png`；也可以返回 Worker 日志中的二维码 URL，文本形式）。也可以由前端直接将返回的 PNG 展示给用户。
6. 客户端轮询 `GET /gateway/login/status?login_id=...`（轮询间隔建议 1~2 秒；不要高频暴力轮询）。
7. QQ 扫码并确认后，Worker 完成登录、写入自己的 `session-store.json`，`POST /api/get_login_info` 开始返回成功。
8. Gateway 探测到 Worker 在线后，读取 `uin/nickname`：
   - 校验该 `uin` 是否已存在其他活跃账号/Worker（见 5.4 重复账号处理）；
   - 为账号生成至少 256 bit 高熵随机的访问 token，保存其 hash 与账号、Worker 的绑定关系；
   - 状态变为 `online`。
9. 首次返回 `online` 的 `status` 响应中一次性包含明文 token、`uin`、`nickname`；之后状态查询不再返回明文 token。
10. 客户端保存 token。之后所有请求：

    ```http
    POST /api/xxx
    Authorization: Bearer <TOKEN>
    ```

    即可由 Gateway 路由到该 Worker。

### 5.2 登录状态机

`pending login` / `login_id` 建议状态：

```text
CREATED
  → STARTING_WORKER
  → WAITING_QR
  → WAITING_CONFIRM（可选，扫码待确认）
  → ONLINE -----------→ 签发 token（一次性）
  → FAILED
  → EXPIRED
  → CANCELED
```

窗口期结束或失败时，Gateway 必须销毁临时 Worker、删除临时目录/二维码，释放端口与 `login_id`。

### 5.3 已有账号/Worker 恢复流程

1. Gateway 从账号注册表读取已保存账号（`uin`、`worker_id`、token hash、启用状态）；
2. Gateway 启动/恢复对应 Worker（工作目录、配置、`session-store.json` 保持）；
3. Worker 自动加载 session 并登录 QQ：
   - 成功：状态 `ONLINE`，原访问 token 继续有效；
   - session 失效：状态变为 `LOGIN_REQUIRED` 或 `WAITING_QR`。
4. 客户端仍使用原 token 调用 `GET /gateway/qrcode`，Gateway 返回该 Worker 的新二维码；重新扫码后 Worker 更新 session，原 token 不变。
5. `GET /gateway/status`（带 token）可用于查看 `uin/nickname/worker_state/login_required`。

### 5.4 重复 QQ 号处理

同一个 QQ 号不能被两个 Worker 同时登录，否则会互相踢下线并产生 session 混乱。扫码得到 `uin` 后必须：

1. 查询账号注册表是否已有该 `uin`；
2. 如果已存在：
   - 默认拒绝本次新登录，停止并清理刚创建的临时 Worker；
   - 返回明确错误（例如 `account_exists` / `retcode=-409`）；
   - 提示客户端使用已有 token 重新扫码，或走管理员找回/吊销流程；
3. 只有该 `uin` 未注册或已明确停用/删除时，才建立新的账号记录和签发 token。

### 5.5 Token 持久性

- **Gateway 重启**：token hash 和账号→Worker 映射持久化；token 继续有效；Gateway 重新拉起 Worker；
- **Worker 重启**：token 继续有效；Gateway 通过 mapping 找到同一账号，Worker 用 session 自动恢复；无需重发 token；
- **QQ session 失效**：token 继续有效；凭 token 获取新二维码重新扫码；
- **Worker 内部端口变化**：不影响 token，因为 token 映射到账号/worker 记录，而不是端口；
- **Worker 内部 token 变化**：不影响外部 token；Gateway 每次代理时重新读取/注入当前内部 token；
- 只有主动吊销 token、账号被停用/删除或管理员轮换后，旧 token 才立即失效。

---

## 6. Gateway 数据模型与持久化

Gateway 可以使用 SQLite、JSON 文件或小型嵌入式数据库；必须持久化以下逻辑实体（字段名可按实现调整）：

### 6.1 Account / Worker 记录

```text
worker_id          内部实例 UUID（稳定，用于目录名）
account_id         内部账号 ID（例如 uin 或独立 UUID）
uin                实际登录的 QQ 号（登录成功后回填）
nickname           昵称（缓存，可选）
worker_dir         实例目录
internal_port      内部回环端口
internal_token     Worker 内部 token（只供 Gateway 使用）
state              STARTING / WAITING_QR / ONLINE / RECONNECTING / LOGIN_REQUIRED / STOPPED / FAILED
enabled            bool（停用后不自动启动）
created_at / updated_at
last_error         脱敏后的最近错误
```

### 6.2 Access Token 记录

```text
token_id
account_id / worker_id
token_hash         SHA-256/等效不可逆哈希（不存明文）
label              可选备注（客户端/设备）
created_at
last_used_at
expires_at         可选；长期 token 可为空
revoked_at         非空表示已吊销
```

### 6.3 Pending Login 记录

```text
login_id_hash      只存哈希
worker_id          本次临时 Worker
state              CREATED / STARTING_WORKER / WAITING_QR / WAITING_CONFIRM / ONLINE / FAILED / EXPIRED / CANCELED
created_at
expires_at
token_delivered_at 非空表示明文 token 已返回，之后不可再次返回
last_error
client_hint        可选备注
```

### 6.4 存储安全要求

- 所有 token 明文只在生成瞬间存在，持久化只保存不可逆 hash；
- 比较使用常量时间比较；
- 管理凭证、签名服务 token 不写入日志、不出现在公开文档；
- 账号目录和数据库文件权限限制为服务运行用户；
- 账号/Worker 删除时同步吊销/清理关联 token、session（session 是否保留可由配置决定，默认删除前先停 Worker）。

---

## 7. Worker 管理详细设计

### 7.1 目录布局

建议 Gateway 根目录：

```text
gateway/
  gateway.json 或 gateway.db       # 账号/token/状态持久化
  data/
    instances/<worker_id>/
      config.json
      session-store.json
      qrcode.png
      worker.log
```

登录前临时 Worker 也使用自己的 `worker_id` 目录；扫码成功后直接将 `worker_id` 绑定到账号记录，不需要移动正在被进程打开的文件目录（Windows 下尤其避免运行中重命名目录）。

### 7.2 Worker 配置生成

Gateway 启动 Worker 前生成完整 `config.json`（当前 Yogurt 配置版本为 3，需保持兼容）：

```jsonc
{
  "configVersion": 3,
  "protocol": {
    "uin": 0,                         // 新登录为 0；已有账号填实际 uin
    "password": "",
    "os": "Linux",
    "version": "default",
    "signApiUrl": "http://47.100.130.67:8080/",
    "signApiHttpProxy": "",
    "pcLagrangeSignToken": "<签名服务 token>",
    "androidUseLegacySign": false,
    "autoRenewSession": true
  },
  "milky": {
    "http": {
      "host": "127.0.0.1",
      "port": 31001,
      "prefix": "",
      "accessToken": "<每 Worker 随机内部 token>",
      "corsOrigins": []
    },
    "webhook": { "endpoints": [] },
    "reportSelfMessage": false,
    "preloadContacts": false,
    "ffmpegPath": ""
  },
  "logging": {
    "ansiLevel": "ANSI256",
    "coreLogLevel": "INFO"
  },
  "security": { "skipOnLaunchListenAddressCheck": false },
  "debug": { "enableFaceDetailsApi": false }
}
```

注意：

- 现有 Yogurt 启动时会读取并重写 `config.json`；Gateway 不要与 Worker 同时写同一文件；
- 已有账号应配置 `protocol.uin` 为目标 QQ 号，扫码登录时 Worker 会校验实际扫码账号与配置不一致并报错，避免扫错号；
- `milky.http.accessToken` 必须是每 Worker 独立随机值，不能与外部 token 相同；
- `reportSelfMessage`、webhook、debug 功能按需配置；如开启 webhook，默认由 Worker 直接发往配置的外网 URL。

### 7.3 内部端口分配

- 网关维护回环端口池（例如 `31000-31999`）或向操作系统申请空闲端口；
- 分配前检查端口未被监听，启动后写入该 Worker 的配置；
- 端口只绑定 `127.0.0.1`，不写进公开文档、不返回给外部客户端；
- Worker 停止/删除后回收端口；重新启动可使用新端口，外部 token 不受影响。

### 7.4 启动、就绪探测与状态判断

1. Gateway 用独立工作目录启动 `java -jar yogurt-jvm-all.jar` 子进程；
2. stdout/stderr 重定向到该 Worker 的 `worker.log`，记录 PID、启动时间、退出码；
3. 轮询 Worker 的 `POST /api/get_login_info`（携带内部 token）：
   - HTTP 连接失败/超时：`STARTING` 或 `FAILED`；
   - 返回 `status:"failed", retcode:-403, message:"Bot is not logged in"`：Worker HTTP 已启动但 QQ 尚未登录 → `WAITING_QR`（新账号）或 `LOGIN_REQUIRED`（已有账号 session 失效）；
   - 返回 `status:"ok", retcode:0, data.uin/nickname`：`ONLINE`；
4. 新账号登录期间，Gateway 可读取 `qrcode.png` 或解析日志中的二维码链接；`qrcode.png` 每次新登录会变化，Gateway 应缓存/提供当前文件；
5. 可选：后续给 Worker 增加 `/health` 接口便于更精细的状态区分，但首版可直接用 `get_login_info` 探测。

### 7.5 自动启动、重启和关闭

- Gateway 启动时读取所有 `enabled=true` 的账号并自动启动对应 Worker；
- 启动应有并发上限和错峰，避免同时启动大量 JVM 或同时向签名服务发请求；
- Worker 非正常退出且账号仍启用时，按指数退避重启（例如 1s、2s、5s、10s、30s，设置最大退避和重启次数告警）；
- 手动停止/账号停用/账号删除时设置停止意图，不再自动重启；
- Gateway 关闭时先通知所有 Worker 优雅停止，超时后强制终止；确保 session 已落盘；
- Gateway 重启时需要处理孤儿 Worker：
  - 记录每个 Worker PID/启动标识；
  - Linux 使用进程组/cgroup，Windows 使用 Job Object 或 PID + 启动时间核对；
  - 不能简单再启动一份新 Worker 与孤儿 Worker 同时登录同一 QQ 号。

---

## 8. 单一 Swagger / OpenAPI 设计

### 8.1 唯一文档入口

```text
http://GATEWAY:3000/docs/
http://GATEWAY:3000/docs/openapi.json
```

只有一份 Swagger UI、一份 OpenAPI 文档；标准业务接口路径保持 `/api/...`，不出现任何账号 ID。

### 8.2 鉴权定义

- `components.securitySchemes.bearerAuth`：`type: http`, `scheme: bearer`；
- 所有 `/api/*` 与账号级 Gateway 接口使用 `security: [{"bearerAuth": []}]`（必需）；
- 登录辅助接口 `/gateway/login/start`、`/gateway/login/status`、`/gateway/login/qrcode` 标记为 `security: []`（使用 `login_id` 参数）；
- 文档描述中明确：**一份文档服务所有账号；在 Swagger UI 的 Authorize 中填入某个账号的 token，所有 Try it out 请求自动带 `Authorization: Bearer <token>`；切换账号只需更换 Authorize 中的 token。**

### 8.3 文档内容组织

建议保留现有生成器的 schema/path 生成逻辑，并补充：

- 原有 69 个业务接口 + `/event`；
- 网关登录接口（可在同一份 Swagger 中用 `登录` tag 展示）：
  - `POST /gateway/login/start`
  - `GET /gateway/login/status`
  - `GET /gateway/login/qrcode`
  - `POST /gateway/login/cancel`
  - `GET /gateway/qrcode`
  - `GET /gateway/status`
- 管理接口不放进公开 Swagger，或仅输出到独立的内网管理员文档；
- `servers` 保持 `[{"url": "/"}]`，因为外部只有同一 Gateway 地址；
- 生成器仍以 `acidify-milky-bridge/.../milky/Types.kt` 为业务 schema 来源，避免文档与协议漂移。

### 8.4 Swagger UI 限制说明

- Swagger UI 的 Authorize 同一时间只保存一个 Bearer 值；操作另一账号时需重新输入另一个 token；
- 浏览器无法为 WebSocket/SSE 设置 Authorization Header，因此事件流调试仍需用能携带 `?access_token=` 的客户端；Swagger 的 Try it out 主要用于验证 HTTP API；
- Authorize 中输入的 token 会保存在浏览器本地（如果开启 `persistAuthorization`），公开/共享电脑需注意退出时清除授权。

---

## 9. 实现分期建议

> 本节只给实施路线，不代表当前阶段已实施。

### Phase 0：现状能力验证（先验证再编码）

- 用现有 `yogurt-jvm-all.jar` 在独立工作目录、独立内部端口启动单账号 Worker；
- 验证首登二维码生成/读取、session 保存、Worker 重启自动登录；
- 验证 `POST /api/get_login_info` 在未登录/已登录状态下的返回；
- 验证 Gateway 侧 WebSocket Upgrade、SSE 流式转发、大 JSON/文件 URI 请求的代理特性；
- 验证 Gateway 重启后清理孤儿 Worker 的机制（Windows/Linux）。

### Phase 1：Gateway 核心

- Gateway 配置、账号/Worker 注册表、SQLite/JSON 持久化；
- 端口池、Worker 配置生成、启动、探测、停止、重启；
- 单一对外端口 HTTP 反向代理；
- Bearer token 解析、hash 查表、内部 token 替换；
- 基础错误码、管理鉴权、健康检查。

### Phase 2：Token 登录流程

- `login/start`、`login/qrcode`、`login/status`、`login/cancel`；
- `login_id` 过期、清理临时 Worker、限流；
- 登录成功签发访问 token（只返回一次）、token hash 持久化；
- uin 去重与已有账号处理；
- 已有账号的 token 鉴权重新扫码 `/gateway/qrcode`、`/gateway/status`。

### Phase 3：事件流与单一文档

- WebSocket `/event` 代理（token in query/header）；
- SSE `/event` 代理（流式 flush、长连接超时）；
- 单一 Swagger 与登录接口合并进同一文档；
- 更新 OpenAPI 鉴权为强制 Bearer；接入现有生成器；
- 文档脱敏与 Authorize 体验验证。

### Phase 4：稳定性与安全加固

- token 轮换/吊销/多 token、管理接口审计；
- 登录 DoS 限流、全局 pending 上限、Worker 资源上限；
- 日志脱敏、TLS/反向代理配置说明；
- 崩溃恢复、孤儿进程、端口回收、监控指标；
- 完整验收测试与故障演练。

---

## 10. 状态、错误码与边界约定

### 10.1 建议的 Gateway 错误码

| 场景 | HTTP | 建议 retcode | 说明 |
|---|---:|---:|---|
| 缺少/非法/已吊销 token | 401 | -401 | 不转发任何 Worker |
| 未登录 QQ | 200 | -403 | 透传 Worker 返回 |
| 参数错误/资源不存在 | 按 Worker | -400/-404 | 透传 Worker 返回 |
| 登录会话不存在/已过期/已取消 | 404/410 | -410 | `login_id` 失效 |
| 待登录 Worker 达到上限或频率超限 | 429 | -429 | 返回 Retry-After |
| 重复 QQ 号已存在 | 409 | -409 | 停止临时 Worker |
| Worker 正在启动/重启/暂不可用 | 503 | -503 | 可返回 Retry-After |
| Worker 内部错误 | 200 | -500 | 透传 Worker 返回 |

### 10.2 Worker 运行状态

```text
STARTING         进程已拉起，HTTP 未就绪
WAITING_QR       未登录，等待扫码（新账号/临时 Worker）
WAITING_CONFIRM  已扫码，等待手机确认（可选细分）
ONLINE           /api/get_login_info 成功
RECONNECTING     登录过但连接暂时断开，Worker 正在自动重连
LOGIN_REQUIRED   已有账号 session 失效，需要用 token 获取二维码
STOPPING         收到停止信号
STOPPED          已停止
FAILED           启动/运行失败（记录 last_error）
```

### 10.3 登录状态轮询幂等性

- `GET /gateway/login/status?login_id=...` 在 `ONLINE` 前可重复调用；
- 首次进入 `ONLINE` 时生成访问 token 并记录 `token_delivered_at`，响应返回一次 `token`；
- 后续重复轮询仍返回 `state=online` 及 `uin/nickname`，但**不再包含明文 token**；
- 客户端若在首次响应丢失时未拿到 token，应通过管理端重新签发/重新登录（实现时必须定义可恢复路径，不能假设响应一定成功送达）。

---

## 11. 必须特别注意的风险与约束

以下条目是这个模式上线前必须逐项确认的“坑”，不只是可选项：

1. **Token 配错会静默串号**：URL 看不出账号，客户端拿着 A 的 token 会安全地操作 A 而不是报错。客户端保存 token 后应先调用 `/api/get_login_info` 确认 `uin/nickname`；Gateway 访问日志应记录解析出的内部账号 ID。
2. **Token 泄漏即账号失陷**：token 同时是鉴权凭证和路由键。必须使用至少 256 bit 高熵随机值，只存 hash，禁止明文写入日志/错误信息/数据库；外部访问必须走 HTTPS 或回环/内网；对 `Authorization`、`access_token` 日志脱敏；支持轮换与吊销。
3. **不要把 token 放普通 HTTP URL**：仅 WebSocket/SSE 浏览器场景使用 `access_token` query；注意反向代理访问日志、浏览器历史和 Referer；可由 Gateway 对 query 做脱敏。
4. **未登录的 login/start 是公开攻击面**：必须按 IP/全局限流、限制最大 pending Worker 数、二维码有效期和自动清理临时目录/进程/端口；否则可被刷爆内存、端口和 CPU。
5. **同一 QQ 号绝不能同时跑两个 Worker**：扫码得到 uin 后必须查重；已存在则销毁临时 Worker，告知客户端使用已有 token 重新登录或由管理员处理；否则两个 Worker 互踢且 session 互相覆盖。
6. **登录 token 只返回一次**：`login/status` 首次返回明文 token 后必须记录 `token_delivered_at`；响应丢失的恢复路径必须由管理端/重登提供；不要把 token 反复返回。
7. **Worker 是完整的本机 HTTP API**：必须绑定 `127.0.0.1` 并设置独立内部 token；防火墙禁止外部访问内部端口；Gateway 校验外部 token 后只转发授权账号的 Worker，禁止端口被直接访问。
8. **Milky 的 file:// 等 URI 能力**：拥有某账号 token 的客户端可以调用该 Worker 的 API（包括读取 Worker 本机文件风险的能力）；对外暴露前应评估客户端可信度，token 权限等同于该账号完整操作权限。
9. **长连接代理不能按普通 HTTP 处理**：WebSocket 需透传 Upgrade/Connection；SSE 必须流式 flush 且禁止代理缓冲；超时不能把 `/event` 当短请求截断；Gateway 重启/Worker 重启要正确关闭旧连接。
10. **Gateway 是单点**：用 systemd/Windows 服务/进程守护托管 Gateway，配置自动重启；Gateway 自身挂掉时整个入口不可用，需要监控与恢复。
11. **孤儿 Worker 与端口/进程冲突**：Gateway 重启必须回收或接管旧 Worker（Windows Job Object / Linux cgroup 或进程组/PID 启动时间核对）；不能重复启动同账号 Worker；端口分配后需确认未占用；Worker 退出码和日志要保留用于排障。
12. **每个 Worker 有独立 JVM 成本**：账号数增加时内存、启动时间、线程数、端口数线性增长；设置 `-Xmx` 等资源上限；设置全局最大账号数；大量账号时再评估原生二进制或单进程多 Bot。
13. **Worker 目录与配置隔离**：每 Worker 独立 `worker_id` 目录、`config.json`、`session-store.json`、`qrcode.png`、`worker.log`；不要在 Worker 运行时改写其 `config.json`（Yogurt 启动时会读写并重写配置）；不要跨 Worker 复制 session。
14. **二维码/登录超时与输入交互**：二维码过期需要刷新或重启临时 Worker；多个 pending 登录的二维码文件不能共用；PC 扫码可并行；Android/Harmony 的 stdin 验证码交互不能并发执行，需要串行或改为 Web 流程。
15. **Gateway 配置/文档与实际 Worker 必须版本对齐**：Worker 配置版本（当前 `configVersion=3`）、OpenAPI schema 来源 `Types.kt`、Worker jar 版本升级要一起管理；代理只做透明转发，不承担字段转换。
16. **客户端 token 生命周期管理**：支持每账号多 token、独立吊销、轮换宽限期；账号停用/删除时立即吊销；不要把轮换中的旧 token 继续转发；Gateway 重启后映射必须从持久化恢复。

---

## 12. 验收测试清单

### 12.1 基础功能

- [ ] 只启动 Gateway 一个对外服务，检查监听端口只有 Gateway 的对外端口；Worker 端口只监听 `127.0.0.1`；
- [ ] Gateway 启动后自动拉起所有启用账号的 Worker，状态可查询；
- [ ] 新账号通过 `/gateway/login/start` 获取二维码并扫码成功，`login/status` 返回 `online` 及一次性 token；
- [ ] 同一个 `login_id` 第二次轮询不再返回明文 token；
- [ ] 使用该 token 调用 `/api/get_login_info` 返回正确 `uin/nickname`；
- [ ] 使用该 token 调用 `/api/send_group_message` 实际从对应 QQ 号发出；
- [ ] 通过 `/event?access_token=TOKEN` 只收到该账号的事件，`self_id` 与该账号一致；
- [ ] 两个账号使用各自 token 在同一 Gateway、同一端口并行操作，互不串号；
- [ ] 只有一份 `/docs/` 和一份 `/docs/openapi.json`，没有任何账号路径段。

### 12.2 认证与安全

- [ ] 无 token、错误 token、已吊销 token 均返回 401，不转发到任何 Worker；
- [ ] 同一账号可吊销旧 token 并轮换新 token；旧 token 立即失效，新 token 不影响 Worker；
- [ ] 日志中看不到任何完整 token（Header/query/错误信息均已脱敏）；
- [ ] 外部无法直连 Worker 内部端口；本机其他进程没有内部 token 也无法调用 Worker；
- [ ] `POST /gateway/login/start` 超过频率/待登录上限返回 429，超时 Worker 被清理；
- [ ] 重复扫描已有 QQ 号时临时 Worker 被停止，不产生两个同号 Worker。

### 12.3 生命周期与故障恢复

- [ ] Worker 被 kill 后 Gateway 自动重启；session 有效时自动恢复在线，原 token 继续可用；
- [ ] session 失效后用原 token 调 `/gateway/qrcode` 获取新二维码，重新扫码后 token 不变；
- [ ] Gateway 重启后账号映射、token hash、Worker 目录恢复；旧孤儿 Worker 不被重复启动；
- [ ] 多个账号同时登录/同时发送消息/同时连接 WebSocket 与 SSE，无串事件、无串请求；
- [ ] 大请求体/文件上传流式代理正常，无明显截断；
- [ ] SSE 事件实时到达（无整包缓冲）；WebSocket 长连接稳定性通过测试。

### 12.4 文档

- [ ] Swagger `/docs/` 可以加载唯一的 `openapi.json`；
- [ ] Authorize 填入某账号 token 后，Try it out 自动附带 `Authorization: Bearer`；
- [ ] 切换 Authorize token 后，Try it out 路由到另一账号；
- [ ] 登录辅助接口在文档中有清晰说明（无 Bearer、使用 `login_id`）；
- [ ] 公开文档不包含管理员接口、不包含任何真实 token。

---

## 13. 待实现时确认的开放问题

这些不阻塞设计，但开发前/中需要拍板：

1. Gateway 技术栈：建议选能直接处理 HTTP 流式代理、WebSocket、SSE、子进程管理的方案（如独立 Go 服务或独立进程管理模块；不建议塞进 Worker JVM 内部）。
2. `login_id` 轮询是否也提供 WebSocket/SSE 登录进度通道，或仅 HTTP 轮询（首版 HTTP 轮询足够）。
3. Gateway 自身持久化用 SQLite 还是 JSON 文件（账号数少时 JSON + 文件锁也可，但需原子写入）。
4. 管理员接口的鉴权方式与监听范围（仅本机/内网 + admin token）。
5. 已登录账号默认是否强制重新扫码（首版建议已有 session 自动恢复，session 失效才重新扫码）。
6. 是否需要聚合事件流（不建议首版做，`/event` 分 token 直连各账号 Worker 更简单）。
7. Worker JVM 参数（`-Xmx`、日志级别、启动并发）与最大账号数策略。

---

## 14. 附：现有可复用资产与参考文件

- Worker 可执行包：`E:\project\ai-qq\yogurt-jvm\build\libs\yogurt-jvm-all.jar`
- 现有单账号启动与路由：`yogurt/src/commonMain/kotlin/YogurtApp.kt`、`BotBootstrap.kt`、`Paths.kt`
- 配置模型：`yogurt/src/commonMain/kotlin/config/*.kt`
- Milky API 与事件类型（OpenAPI 的 schema 来源）：`acidify-milky-bridge/src/commonMain/kotlin/milky/Types.kt`
- Milky 路由挂载：`acidify-milky-bridge/src/commonMain/kotlin/Configure.kt`
- Milky 鉴权/事件流：`acidify-milky-bridge/src/commonMain/kotlin/api/Auth.kt`、`event/Auth.kt`、`event/WebSocket.kt`、`event/SSE.kt`
- 单一 Swagger 现有生成器：`yogurt/tools/gen_openapi.py`
- 现有 Swagger 资源：`yogurt/src/jvmMain/resources/swagger/`
- 当前已实测可用的单账号 API / 文档：
  - API：`http://127.0.0.1:3000/api/...`
  - 文档：`http://127.0.0.1:3000/docs/`

> 文档结束。再次强调：当前仅产出设计文档，尚未开始改造；后续实施前请按第 9 节 Phase 0 先验证当前 Worker 的二维码、session 重启、探测和长连接代理行为。
