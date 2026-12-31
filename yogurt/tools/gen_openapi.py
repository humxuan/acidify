#!/usr/bin/env python3
"""Generate an OpenAPI 3.0.3 document from the Milky types bundled with acidify.

The source of truth is:
  acidify-milky-bridge/src/commonMain/kotlin/milky/Types.kt

Output:
  yogurt/src/jvmMain/resources/swagger/openapi.json
"""

from __future__ import annotations

import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any


ROOT = Path(__file__).resolve().parents[1]
REPO = ROOT.parent
TYPES_FILE = REPO / "acidify-milky-bridge/src/commonMain/kotlin/milky/Types.kt"
OUT_FILE = ROOT / "src/jvmMain/resources/swagger/openapi.json"


@dataclass
class Prop:
    name: str
    type: str
    serial: str
    doc: str
    has_default: bool
    default_raw: str | None


@dataclass
class ClassDef:
    name: str
    full_name: str
    indent: int
    parent: str | None
    doc: str
    serial: str
    discriminator: str | None
    is_sealed: bool
    superclass_raw: str | None
    props: list[Prop] = field(default_factory=list)


@dataclass
class Endpoint:
    name: str
    input_name: str
    output_name: str
    path: str
    doc: str


def clean_kdoc(raw: str) -> str:
    text = raw.strip()
    lines: list[str] = []
    for line in text.splitlines():
        line = line.strip()
        line = re.sub(r"^\*\s?", "", line)
        line = re.sub(r"\s*\*/$", "", line)
        line = re.sub(r"^/\*\*\s*", "", line)
        if not line or line.startswith("@"):
            continue
        lines.append(line)
    return " ".join(lines)


def split_top_level(text: str, sep: str = ",") -> list[str]:
    parts: list[str] = []
    start = 0
    depth = 0
    i = 0
    in_str = False
    in_block_comment = False
    while i < len(text):
        c = text[i]
        nxt = text[i : i + 2]
        if in_block_comment:
            if nxt == "*/":
                in_block_comment = False
                i += 2
                continue
            i += 1
            continue
        if in_str:
            if c == "\\":
                i += 2
                continue
            if c == '"':
                in_str = False
            i += 1
            continue
        if nxt == "/*":
            in_block_comment = True
            i += 2
            continue
        if nxt == "//":
            j = text.find("\n", i)
            i = len(text) if j < 0 else j
            continue
        if c == '"':
            in_str = True
            i += 1
            continue
        if c in "<([{":
            depth += 1
        elif c in ">)]}":
            depth -= 1
        elif c == sep and depth == 0:
            parts.append(text[start:i])
            start = i + 1
        i += 1
    parts.append(text[start:])
    return parts


def find_top_level_eq(text: str) -> int:
    depth = 0
    i = 0
    in_str = False
    while i < len(text):
        c = text[i]
        if in_str:
            if c == "\\":
                i += 2
                continue
            if c == '"':
                in_str = False
            i += 1
            continue
        if c == '"':
            in_str = True
        elif c in "<([{":
            depth += 1
        elif c in ">)]}":
            depth -= 1
        elif c == "=" and depth == 0:
            return i
        i += 1
    return -1


def find_matching_paren(text: str) -> int:
    depth = 0
    i = 0
    in_str = False
    in_block_comment = False
    while i < len(text):
        c = text[i]
        nxt = text[i : i + 2]
        if in_block_comment:
            if nxt == "*/":
                in_block_comment = False
                i += 2
                continue
            i += 1
            continue
        if in_str:
            if c == "\\":
                i += 2
                continue
            if c == '"':
                in_str = False
            i += 1
            continue
        if nxt == "/*":
            in_block_comment = True
            i += 2
            continue
        if c == '"':
            in_str = True
        elif c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def parse_prop(chunk: str) -> Prop | None:
    docs = re.findall(r"/\*\*(.*?)\*/", chunk, flags=re.S)
    doc = clean_kdoc(docs[0]) if docs else ""
    clean = re.sub(r"/\*.*?\*/", "", chunk, flags=re.S)
    clean = re.sub(r"@[A-Za-z_]\w*(?:\([^()]*\))?", "", clean, flags=re.S)
    m = re.search(r"\bval\s+(\w+)\s*:", clean)
    if not m:
        m = re.search(r"\bvar\s+(\w+)\s*:", clean)
    if not m:
        raise ValueError(f"cannot parse property: {chunk!r}")
    name = m.group(1)
    tail = clean[m.end() :].strip()
    eq = find_top_level_eq(tail)
    if eq >= 0:
        type_str = tail[:eq].strip()
        default_raw = tail[eq + 1 :].strip()
        has_default = True
    else:
        type_str = tail.strip()
        default_raw = None
        has_default = False
    serial_m = re.search(r'@SerialName\("((?:[^"\\]|\\.)*)"\)', chunk)
    serial = json.loads('"' + serial_m.group(1) + '"') if serial_m else name
    return Prop(name=name, type=type_str, serial=serial, doc=doc, has_default=has_default, default_raw=default_raw)


def parse_types() -> tuple[dict[str, ClassDef], dict[str, str], list[Endpoint], dict[str, str]]:
    lines = TYPES_FILE.read_text(encoding="utf-8").splitlines()
    classes: dict[str, ClassDef] = {}
    aliases: dict[str, str] = {}
    sections: dict[str, str] = {}
    stack: list[str] = []
    current_section = ""
    pending_doc = ""
    pending_annots: list[str] = []

    endpoint_marker = next(i for i, l in enumerate(lines) if l.startswith("// API Endpoint Constants"))
    type_region_start = next(i for i, l in enumerate(lines) if l.startswith("// Common Structs"))

    i = type_region_start
    while i < endpoint_marker:
        raw = lines[i]
        line = raw.strip()
        indent = len(raw) - len(raw.lstrip(" "))

        if not line:
            i += 1
            continue

        if line.startswith("// ----"):
            current_section = line.strip("/- ").strip()
            pending_doc = ""
            pending_annots = []
            i += 1
            continue

        if line.startswith("/**"):
            buf = [raw]
            while "*/" not in buf[-1]:
                i += 1
                buf.append(lines[i])
            pending_doc = clean_kdoc("\n".join(buf))
            i += 1
            continue

        if line.startswith("//"):
            i += 1
            continue

        if line.startswith("@"):
            pending_annots.append(line)
            i += 1
            continue

        m_alias = re.match(r"^(?:public\s+)?typealias\s+(\w+)\s*=\s*(\w+)", line)
        if m_alias:
            aliases[m_alias.group(1)] = m_alias.group(2)
            if current_section and indent == 0:
                sections[m_alias.group(1)] = current_section
            pending_doc = ""
            pending_annots = []
            i += 1
            continue

        m_class = re.match(
            r"^(\s*)(?:(?:public|internal|private)\s+)?(?:(?:data|sealed|open|abstract)\s+)?class\s+(\w+)",
            raw,
        )
        if m_class and "ApiEndpoint<" not in raw:
            name = m_class.group(2)
            is_sealed = "sealed class" in line
            after = raw[m_class.end() :]
            # Skip generic parameter lists on the type name (not present in the data model, but be safe).
            if after.lstrip().startswith("<"):
                depth = 0
                pos = 0
                s = after
                while pos < len(s):
                    if s[pos] == "<":
                        depth += 1
                    elif s[pos] == ">":
                        depth -= 1
                        if depth == 0:
                            break
                    pos += 1
                after = s[pos + 1 :]

            params_text: str | None = None
            remainder = after
            j = i
            if "(" in after:
                open_pos = after.index("(")
                text = after[open_pos:]
                while find_matching_paren(text) < 0:
                    j += 1
                    text += "\n" + lines[j]
                close_pos = find_matching_paren(text)
                params_text = text[1:close_pos]
                remainder = text[close_pos + 1 :]

            superclass_raw = None
            sup_m = re.search(r":\s*([A-Za-z_][\w.]*)\s*\(", remainder)
            if sup_m:
                superclass_raw = sup_m.group(1)

            while stack and indent <= classes[stack[-1]].indent:
                stack.pop()
            parent = stack[-1] if stack else None
            full_name = f"{parent}.{name}" if parent else name

            annots = "\n".join(pending_annots)
            serial_m = re.search(r'@SerialName\("([^"]*)"\)', annots)
            serial = serial_m.group(1) if serial_m else name
            disc_m = re.search(r'@JsonClassDiscriminator\("([^"]*)"\)', annots)
            discriminator = disc_m.group(1) if disc_m else None

            props: list[Prop] = []
            if params_text is not None and params_text.strip():
                for chunk in split_top_level(params_text, ","):
                    if not chunk.strip():
                        continue
                    props.append(parse_prop(chunk))

            classes[full_name] = ClassDef(
                name=name,
                full_name=full_name,
                indent=indent,
                parent=parent,
                doc=pending_doc,
                serial=serial,
                discriminator=discriminator,
                is_sealed=is_sealed,
                superclass_raw=superclass_raw,
                props=props,
            )
            if parent is None and current_section:
                sections[full_name] = current_section
            stack.append(full_name)
            pending_doc = ""
            pending_annots = []
            i = j + 1
            continue

        # Any other source line ends the annotation/doc block for the next declaration.
        pending_doc = ""
        pending_annots = []
        i += 1

    # Endpoints
    endpoints: list[Endpoint] = []
    pending_doc = ""
    i = endpoint_marker
    while i < len(lines):
        line = lines[i].strip()
        if not line or line.startswith("//"):
            i += 1
            continue
        if line.startswith("/**"):
            buf = [lines[i]]
            while "*/" not in buf[-1]:
                i += 1
                buf.append(lines[i])
            pending_doc = clean_kdoc("\n".join(buf))
            i += 1
            continue
        m = re.search(r"public object (\w+) : ApiEndpoint<(\w+),\s*(\w+)>\(\"([^\"]+)\"\)", line)
        if m:
            endpoints.append(
                Endpoint(
                    name=m.group(1),
                    input_name=m.group(2),
                    output_name=m.group(3),
                    path=m.group(4),
                    doc=pending_doc,
                )
            )
            pending_doc = ""
        i += 1

    return classes, aliases, endpoints, sections


def resolve_class_name(raw: str, context: str, classes: dict[str, ClassDef], aliases: dict[str, str]) -> str:
    raw = raw.strip()
    if raw in aliases:
        raw = aliases[raw]
    if raw in classes:
        # Prefer the lexically nearest nested type first.
        pass
    parts = context.split(".")
    for i in range(len(parts), -1, -1):
        cand = ".".join(parts[:i] + [raw])
        if cand in classes:
            return cand
    raise KeyError(f"unknown type {raw!r} in context {context!r}")


def parse_default(raw: str | None) -> Any:
    if raw is None:
        return None
    s = raw.strip()
    if s in ("null",):
        return None
    if s in ("true", "false"):
        return s == "true"
    if s == "emptyList()":
        return []
    if s == "emptyMap()":
        return {}
    if re.fullmatch(r"-?\d+[lL]?", s):
        return int(s.rstrip("lL"))
    if re.fullmatch(r"-?\d+\.\d+[fFdD]?", s):
        return float(s.rstrip("fFdD"))
    if s.startswith('"') and s.endswith('"'):
        try:
            return json.loads(s)
        except Exception:
            return s[1:-1]
    return None


class SchemaBuilder:
    def __init__(self, classes: dict[str, ClassDef], aliases: dict[str, str]):
        self.classes = classes
        self.aliases = aliases
        self.refs: dict[str, str] = {}
        self._building: set[str] = set()

    def class_schema(self, name: str) -> dict[str, Any]:
        if name not in self.refs:
            self.refs[name] = f"#/components/schemas/{name}"
        return {"$ref": self.refs[name]}

    def type_schema(self, raw_type: str, context: str) -> dict[str, Any]:
        t = raw_type.strip()
        nullable = False
        if t.endswith("?"):
            nullable = True
            t = t[:-1].strip()

        def with_nullable(schema: dict[str, Any]) -> dict[str, Any]:
            if not nullable:
                return schema
            if "$ref" in schema:
                return {"allOf": [schema], "nullable": True}
            out = dict(schema)
            out["nullable"] = True
            return out

        if t.startswith("List<") and t.endswith(">"):
            inner = t[len("List<") : -1].strip()
            return with_nullable({"type": "array", "items": self.type_schema(inner, context)})
        if t.startswith("Map<") and t.endswith(">"):
            inner = t[len("Map<") : -1].strip()
            args = split_top_level(inner, ",")
            value_type = args[1].strip() if len(args) > 1 else "JsonElement"
            return with_nullable({"type": "object", "additionalProperties": self.type_schema(value_type, context)})

        primitive = {
            "String": {"type": "string"},
            "Long": {"type": "integer", "format": "int64"},
            "Int": {"type": "integer", "format": "int32"},
            "Short": {"type": "integer", "format": "int32"},
            "Byte": {"type": "integer", "format": "int32"},
            "Float": {"type": "number", "format": "float"},
            "Double": {"type": "number", "format": "double"},
            "Boolean": {"type": "boolean"},
            "ByteArray": {"type": "string", "format": "byte"},
            "Unit": {"type": "object"},
            "JsonElement": {},
            "Any": {},
        }
        if t in primitive:
            return with_nullable(dict(primitive[t]))

        resolved = resolve_class_name(t, context, self.classes, self.aliases)
        return with_nullable(self.class_schema(resolved))

    def build(self) -> dict[str, Any]:
        schemas: dict[str, Any] = {}

        children: dict[str, list[ClassDef]] = {}
        for cls in self.classes.values():
            if cls.superclass_raw:
                parent = resolve_class_name(cls.superclass_raw, cls.full_name, self.classes, self.aliases)
                children.setdefault(parent, []).append(cls)

        for name, cls in self.classes.items():
            if cls.is_sealed:
                kids = sorted(children.get(name, []), key=lambda c: c.serial)
                schema: dict[str, Any] = {
                    "oneOf": [self.class_schema(k.full_name) for k in kids],
                }
                if cls.discriminator:
                    schema["discriminator"] = {
                        "propertyName": cls.discriminator,
                        "mapping": {k.serial: self.refs[k.full_name] for k in kids},
                    }
                if cls.doc:
                    schema["description"] = cls.doc
                schemas[name] = schema
                continue

            props: dict[str, Any] = {}
            required: list[str] = []

            if cls.superclass_raw:
                parent_name = resolve_class_name(cls.superclass_raw, cls.full_name, self.classes, self.aliases)
                parent = self.classes.get(parent_name)
                if parent and parent.discriminator:
                    props[parent.discriminator] = {
                        "type": "string",
                        "enum": [cls.serial],
                        "description": f"{parent.discriminator}，固定为 {cls.serial}",
                    }
                    required.append(parent.discriminator)

            for prop in cls.props:
                ps = self.type_schema(prop.type, cls.full_name)
                if prop.doc:
                    ps = dict(ps)
                    ps["description"] = prop.doc
                if prop.has_default:
                    dv = parse_default(prop.default_raw)
                    if dv is not None and "$ref" not in ps and "allOf" not in ps:
                        ps = dict(ps)
                        ps["default"] = dv
                props[prop.serial] = ps
                if not prop.has_default:
                    required.append(prop.serial)

            schema = {"type": "object", "properties": props}
            if required:
                schema["required"] = required
            if cls.full_name == "ApiEmptyStruct":
                schema = {"type": "object", "properties": {}, "additionalProperties": False}
            if cls.doc:
                schema["description"] = cls.doc
            schemas[name] = schema

        self.schemas = schemas
        return schemas


def build_openapi() -> dict[str, Any]:
    classes, aliases, endpoints, sections = parse_types()
    builder = SchemaBuilder(classes, aliases)
    schemas = builder.build()

    # Per-output response envelopes.
    response_names: dict[str, str] = {}
    for ep in endpoints:
        out = ep.output_name
        resp_name = f"ApiResponse_{out}"
        response_names[out] = resp_name
        if resp_name in schemas:
            continue
        target = aliases.get(out, out)
        data_schema = builder.class_schema(target)
        schemas[resp_name] = {
            "type": "object",
            "description": "Milky HTTP API 的统一响应包裹。HTTP 状态码通常为 200，业务是否成功由 status/retcode 判断。",
            "properties": {
                "status": {
                    "type": "string",
                    "enum": ["ok", "failed"],
                    "description": "ok 表示调用成功，failed 表示业务失败",
                },
                "retcode": {
                    "type": "integer",
                    "format": "int32",
                    "description": "0 表示成功；失败时为错误码（如 -400 参数错误、-403 未登录、-404 未找到、-500 内部错误）",
                },
                "data": data_schema,
                "message": {
                    "type": "string",
                    "nullable": True,
                    "description": "失败时的错误说明；成功响应中通常省略",
                },
            },
            "required": ["status", "retcode"],
        }

    tag_order: list[str] = []
    for sec in ["系统 API", "消息 API", "好友 API", "群聊 API", "文件 API"]:
        if sec:
            tag_order.append(sec)
    tag_order.append("事件")

    paths: dict[str, Any] = {}
    for ep in endpoints:
        tag = sections.get(ep.input_name) or sections.get(ep.output_name) or "其他"
        if tag not in tag_order:
            tag_order.append(tag)
        in_type = aliases.get(ep.input_name, ep.input_name)
        out_type = aliases.get(ep.output_name, ep.output_name)
        operation: dict[str, Any] = {
            "tags": [tag],
            "summary": ep.doc or ep.name,
            "operationId": ep.name,
            "requestBody": {
                "required": True,
                "content": {
                    "application/json": {
                        "schema": builder.class_schema(in_type),
                    }
                },
            },
            "responses": {
                "200": {
                    "description": "统一 JSON 响应包裹；检查 status == \"ok\" 且 retcode == 0 后再读取 data",
                    "content": {
                        "application/json": {
                            "schema": builder.class_schema(response_names[ep.output_name])
                        }
                    },
                },
                "401": {
                    "description": "配置了 milky.http.accessToken 时，缺少或错误的 Authorization: Bearer <accessToken> 会返回 HTTP 401"
                },
            },
        }
        paths[f"/api{ep.path}"] = {"post": operation}

    paths["/event"] = {
        "get": {
            "tags": ["事件"],
            "summary": "事件推送流（WebSocket 或 SSE）",
            "operationId": "SubscribeEvents",
            "description": (
                "同一个地址支持两种方式：\n\n"
                "- **WebSocket**：连接 `ws://127.0.0.1:3000/event`（若用 HTTPS 则 `wss://`），服务端逐条推送 `Event` JSON 对象。\n"
                "- **SSE**：GET 本地址并设置 `Accept: text/event-stream`，每个事件的 SSE event 名为 `milky_event`，data 为 `Event` JSON。\n\n"
                "若配置了 `milky.http.accessToken`：WebSocket/SSE 可使用请求头 `Authorization: Bearer <accessToken>`，"
                "或在 URL 上附加 `?access_token=<accessToken>`。\n\n"
                "事件通过 `event_type` 区分，例如 `message_receive` 对应 `Event.MessageReceive`。"
            ),
            "responses": {
                "101": {
                    "description": "WebSocket 升级成功，随后接收 Event JSON 文本帧（Swagger UI 的 Try it out 不支持 WebSocket，请用 websocat / 浏览器 / Node 等客户端）"
                },
                "200": {
                    "description": "SSE 长连接。每条消息格式：`event: milky_event` + `data: <Event JSON>`",
                    "content": {
                        "text/event-stream": {
                            "schema": {"type": "string"},
                        }
                    },
                },
                "401": {"description": "配置了 accessToken 且未正确携带时返回 HTTP 401"},
            },
            "x-event-schema": builder.class_schema("Event"),
        }
    }

    # ---- 网关：登录 / Webhook 管理（Bearer token 决定账号）----
    for gt in ("网关", "网关登录", "网关 Webhook"):
        if gt not in tag_order:
            tag_order.append(gt)

    def _json_resp(desc: str) -> dict[str, Any]:
        return {"description": desc, "content": {"application/json": {"schema": {"type": "object"}}}}

    paths["/healthz"] = {
        "get": {
            "tags": ["网关"],
            "summary": "健康检查",
            "operationId": "Healthz",
            "security": [],
            "responses": {"200": _json_resp("status=ok，accounts=已注册账号数")},
        }
    }

    paths["/gateway/status"] = {
        "get": {
            "tags": ["网关"],
            "summary": "当前 token 对应账号的状态",
            "operationId": "GatewayStatus",
            "security": [{"bearerAuth": []}],
            "responses": {
                "200": _json_resp("uin、online"),
                "401": {"description": "缺少或错误的 Authorization: Bearer <账号token>"},
            },
        }
    }

    paths["/gateway/qrcode"] = {
        "get": {
            "tags": ["网关"],
            "summary": "重新获取当前账号二维码 PNG（session 失效时重登用，需 token）",
            "operationId": "GatewayQrcode",
            "security": [{"bearerAuth": []}],
            "responses": {
                "200": {"description": "image/png 二维码", "content": {"image/png": {"schema": {"type": "string", "format": "binary"}}}},
                "401": {"description": "缺少或错误的 Authorization: Bearer <账号token>"},
                "403": {"description": "已在线，无需扫码"},
                "503": {"description": "未能生成二维码"},
            },
        }
    }

    paths["/gateway/login/start"] = {
        "post": {
            "tags": ["网关登录"],
            "summary": "开始一次扫码登录（引导式，无需 token）",
            "operationId": "GatewayLoginStart",
            "description": "创建一个临时登录会话并开始扫码，返回 login_id 与二维码/轮询地址；登录成功后由 status 一次性返回签发的账号 token。",
            "security": [],
            "responses": {
                "200": _json_resp("login_id、state、qrcode_url、poll_url"),
                "400": {"description": "未配置签名服务 signApiUrl"},
            },
        }
    }

    paths["/gateway/login/qrcode"] = {
        "get": {
            "tags": ["网关登录"],
            "summary": "登录二维码 PNG（无需 token，凭 login_id）",
            "operationId": "GatewayLoginQrcode",
            "security": [],
            "parameters": [
                {"name": "login_id", "in": "query", "required": True, "schema": {"type": "string"}},
            ],
            "responses": {
                "200": {"description": "image/png 二维码", "content": {"image/png": {"schema": {"type": "string", "format": "binary"}}}},
                "404": {"description": "login_id 不存在或已过期"},
                "425": {"description": "二维码尚未就绪（state 仍在等待）"},
            },
        }
    }

    paths["/gateway/login/status"] = {
        "get": {
            "tags": ["网关登录"],
            "summary": "轮询登录状态；online 时一次性返回账号 token（无需 token，凭 login_id）",
            "operationId": "GatewayLoginStatus",
            "security": [],
            "parameters": [
                {"name": "login_id", "in": "query", "required": True, "schema": {"type": "string"}},
            ],
            "responses": {
                "200": _json_resp("state、uin?、nickname?、token?（仅 online 首次返回一次）、qrcode_url"),
                "404": {"description": "login_id 不存在或已过期"},
            },
        }
    }

    paths["/gateway/login/cancel"] = {
        "post": {
            "tags": ["网关登录"],
            "summary": "取消登录（无需 token，凭 login_id）",
            "operationId": "GatewayLoginCancel",
            "security": [],
            "parameters": [
                {"name": "login_id", "in": "query", "required": True, "schema": {"type": "string"}},
            ],
            "responses": {
                "200": _json_resp("state=CANCELED"),
                "404": {"description": "login_id 不存在或已过期"},
            },
        }
    }

    paths["/gateway/webhook"] = {
        "get": {
            "tags": ["网关 Webhook"],
            "summary": "读取当前账号的 webhook 配置（账号覆盖 / 全局默认 / 生效值）",
            "operationId": "GetGatewayWebhook",
            "security": [{"bearerAuth": []}],
            "responses": {
                "200": _json_resp("account_override / global_default / effective 三个数组，元素为 {url, accessToken}"),
                "401": {"description": "缺少或错误的 Authorization: Bearer <账号token>"},
            },
        },
        "put": {
            "tags": ["网关 Webhook"],
            "summary": "设置当前账号的 webhook 覆盖（持久化到 config.json，重启后生效）",
            "operationId": "PutGatewayWebhook",
            "security": [{"bearerAuth": []}],
            "requestBody": {
                "required": True,
                "content": {"application/json": {"schema": {
                    "type": "object",
                    "properties": {
                        "url": {"type": "string", "description": "接收 Milky Event JSON 的 HTTP(S) 地址"},
                        "accessToken": {"type": "string", "description": "可选，非空时以 Authorization: Bearer 发送"},
                    },
                    "required": ["url"],
                }}},
            },
            "responses": {
                "200": _json_resp("status=saved，restart_required=true"),
                "400": {"description": "url 为空"},
                "401": {"description": "缺少或错误的 Authorization: Bearer <账号token>"},
            },
        },
        "delete": {
            "tags": ["网关 Webhook"],
            "summary": "清除当前账号的 webhook 覆盖，回落到全局默认（持久化，重启后生效）",
            "operationId": "DeleteGatewayWebhook",
            "security": [{"bearerAuth": []}],
            "responses": {
                "200": _json_resp("status=cleared，restart_required=true"),
                "401": {"description": "缺少或错误的 Authorization: Bearer <账号token>"},
            },
        },
    }

    openapi: dict[str, Any] = {
        "openapi": "3.0.3",
        "info": {
            "title": "Yogurt / Milky API",
            "version": "1.4.0-rc.1",
            "description": (
                "由 acidify-milky-bridge 的 Milky 1.4 类型定义自动生成的接口文档（当前实例：Yogurt 0.2.0）。\n\n"
                "**HTTP API**：所有业务接口均为 `POST /api/<endpoint>`，请求体与响应体均为 JSON。"
                "响应统一为 `{status, retcode, data?, message?}`，`status == \"ok\"` 且 `retcode == 0` 表示成功。\n\n"
                "**鉴权**：当前实例 `milky.http.accessToken` 为空时，`/api` 与 `/event` 无需鉴权；"
                "设置后，`/api` 必须携带 `Authorization: Bearer <accessToken>`。\n\n"
                "**事件**：`GET /event` 支持 WebSocket 升级和 SSE，事件类型及字段见 `Event` 等 schema。\n\n"
                "**在线调试**：在本文档中点击 Authorize 可填入 Milky 的 accessToken；点击接口的 Try it out 即可直接请求当前实例。"
            ),
        },
        "servers": [
            {"url": "/", "description": "当前 Yogurt 实例（与文档同源，默认 http://127.0.0.1:3000）"}
        ],
        "tags": [
            {"name": name, "description": None}
            for name in tag_order
        ],
        "security": [{"bearerAuth": []}, {}],
        "paths": paths,
        "components": {
            "securitySchemes": {
                "bearerAuth": {
                    "type": "http",
                    "scheme": "bearer",
                    "description": "milky.http.accessToken。当前实例未设置 accessToken 时可留空直接调试。",
                }
            },
            "schemas": {k: schemas[k] for k in sorted(schemas)},
        },
    }
    for tag in openapi["tags"]:
        if tag["description"] is None:
            tag.pop("description")
    return openapi


def main() -> int:
    doc = build_openapi()
    OUT_FILE.parent.mkdir(parents=True, exist_ok=True)
    OUT_FILE.write_text(json.dumps(doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUT_FILE}")
    print(f"paths={len(doc['paths'])} schemas={len(doc['components']['schemas'])}")
    # Basic self-check: every local $ref resolves.
    names = set(doc["components"]["schemas"])
    missing: list[str] = []
    def walk(v: Any) -> None:
        if isinstance(v, dict):
            if "$ref" in v:
                ref = v["$ref"]
                if ref.startswith("#/components/schemas/"):
                    n = ref[len("#/components/schemas/") :]
                    if n not in names:
                        missing.append(n)
            for x in v.values():
                walk(x)
        elif isinstance(v, list):
            for x in v:
                walk(x)
    walk(doc)
    if missing:
        print("unresolved refs:", sorted(set(missing)), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
