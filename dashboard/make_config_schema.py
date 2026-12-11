"""从 Kotlin 源码生成配置编辑器的字段元数据（schema）。

配置 JSON（`lxself-config-<账号>.json`）里只有值：

    { "modelFieldsMap": { "AntForest": { "collectEnergy": { "value": true } } } }

字段的中文名、控件类型、选项、上下限都在 Kotlin 声明里。网页无法解析 Kotlin，
所以在改动字段后重新跑一次本脚本，把元数据固化进 `sesame-config-editor.html`：

    python dashboard/make_config_schema.py

脚本只做静态解析，不编译、不联网。解析不到的字段会以字段代码兜底展示，
不会导致编辑器丢字段。
"""

from __future__ import annotations

import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "app" / "src" / "main" / "java" / "io" / "github" / "aoguai" / "sesameag"
OUT = pathlib.Path(__file__).resolve().parent / "config-schema.json"
EDITOR = pathlib.Path(__file__).resolve().parent / "sesame-config-editor.html"

SCHEMA_BEGIN = "/* BEGIN CONFIG_SCHEMA */"
SCHEMA_END = "/* END CONFIG_SCHEMA */"

# 模型展示顺序与分组，与 ModelOrder 保持一致。
MODEL_ORDER = [
    "BaseModel", "AntForest", "AntForestPatrol", "AntFarm", "AntOcean", "AntStall",
    "AntDodo", "AntCooperate", "AntMember", "YouthPrivilege", "AntSesameCredit",
    "GoldenBeanTreasure", "AntOrchard", "AntSports", "EcoProtection", "GreenFinance",
    "MyBankWelfare", "Reserve", "ManualTaskModel", "AnswerAI",
]

GROUP_NAMES = {
    "BASE": "基础", "FOREST": "森林", "FOREST_PATROL": "保护地巡护", "DODO": "神奇物种",
    "FARM": "庄园", "STALL": "新村", "ORCHARD": "农场", "GOLDEN_BEAN": "金豆夺宝",
    "SPORTS": "运动", "MEMBER": "会员", "MYBANK": "网商银行", "SESAME_CREDIT": "芝麻信用",
    "OTHER": "其他",
}

# 与 ModelGroup 枚举声明顺序一致，APP 设置页就是按这个顺序分组展示的。
GROUP_ORDER = [
    "BASE", "FOREST", "FOREST_PATROL", "DODO", "FARM", "STALL", "ORCHARD",
    "GOLDEN_BEAN", "SPORTS", "MEMBER", "MYBANK", "SESAME_CREDIT", "OTHER",
]

FIELD_KINDS = [
    "FriendSelectionGramModelField", "FriendSelectionCountModelField",
    "FriendSelectionModelField", "SelectAndCountModelField", "SelectModelField",
    "MultiplyIntegerModelField", "IntervalStringModelField", "TimePointListModelField",
    "TimeWindowListModelField", "TimeTriggerModelField", "HourOfDayModelField",
    "TimePointModelField", "ChoiceModelField", "IntegerModelField", "BooleanModelField",
    "StringModelField", "ReadOnlyTextModelField", "UrlTextModelField", "TextModelField",
    "EmptyModelField",
]

KIND_MAP = {
    "BooleanModelField": "BOOLEAN",
    "IntegerModelField": "INTEGER",
    "MultiplyIntegerModelField": "MULTIPLY_INTEGER",
    "ChoiceModelField": "CHOICE",
    "StringModelField": "STRING",
    "IntervalStringModelField": "INTERVAL_STRING",
    "TextModelField": "TEXT",
    "ReadOnlyTextModelField": "READ_TEXT",
    "UrlTextModelField": "URL_TEXT",
    "SelectModelField": "SELECT",
    "SelectAndCountModelField": "SELECT_AND_COUNT",
    "FriendSelectionModelField": "FRIEND_SELECTION",
    "FriendSelectionCountModelField": "FRIEND_SELECTION_COUNT",
    "FriendSelectionGramModelField": "FRIEND_SELECTION_COUNT",
    "TimePointModelField": "TIME_POINT",
    "TimePointListModelField": "TIME_POINT_LIST",
    "TimeWindowListModelField": "TIME_WINDOW_LIST",
    "TimeTriggerModelField": "TIME_TRIGGER",
    "HourOfDayModelField": "HOUR_OF_DAY",
    "EmptyModelField": "EMPTY",
}


def read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


def strip_comments(text: str) -> str:
    """去掉块注释和行注释，避免注释里的示例代码或说明干扰参数解析。

    必须跳过字符串字面量，否则 `"https://..."` 会被当成行注释。
    """
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    out, i, in_str = [], 0, None
    while i < len(text):
        ch = text[i]
        if in_str:
            out.append(ch)
            if ch == "\\" and i + 1 < len(text):
                out.append(text[i + 1])
                i += 2
                continue
            if ch == in_str:
                in_str = None
            i += 1
            continue
        if ch in "\"'":
            in_str = ch
            out.append(ch)
            i += 1
            continue
        if ch == "/" and text.startswith("//", i):
            newline = text.find("\n", i)
            i = len(text) if newline < 0 else newline
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def eval_int(expr: str) -> int | None:
    """求值 `12 * 60` / `24 * 60` 这类纯常量算术，不执行任意代码。"""
    expr = expr.strip()
    if re.fullmatch(r"-?\d+", expr):
        return int(expr)
    if not re.fullmatch(r"[\d\s+\-*/()]+", expr):
        return None
    try:
        return int(eval(expr, {"__builtins__": {}}, {}))  # noqa: S307 - 已用白名单字符校验
    except Exception:
        return None


def balanced(text: str, start: int) -> int:
    """从 start 处的 '(' 起找到配对的 ')'，返回其下标。"""
    depth = 0
    in_str = None
    i = start
    while i < len(text):
        ch = text[i]
        if in_str:
            if ch == "\\":
                i += 2
                continue
            if ch == in_str:
                in_str = None
        elif ch in "\"'":
            in_str = ch
        elif ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def split_args(raw: str) -> list[str]:
    """按顶层逗号切分构造参数。"""
    parts, depth, buf, in_str = [], 0, [], None
    i = 0
    while i < len(raw):
        ch = raw[i]
        if in_str:
            buf.append(ch)
            if ch == "\\" and i + 1 < len(raw):
                buf.append(raw[i + 1])
                i += 2
                continue
            if ch == in_str:
                in_str = None
        elif ch in "\"'":
            in_str = ch
            buf.append(ch)
        elif ch in "([{":
            depth += 1
            buf.append(ch)
        elif ch in ")]}":
            depth -= 1
            buf.append(ch)
        elif ch == "," and depth == 0:
            parts.append("".join(buf).strip())
            buf = []
        else:
            buf.append(ch)
        i += 1
    if "".join(buf).strip():
        parts.append("".join(buf).strip())
    return parts


def parse_string_array(text: str) -> list[str]:
    return [m.group(1) for m in re.finditer(r'"([^"]*)"', text)]


def find_named_array(text: str, name: str) -> list[str]:
    """在同一段源码里查找 `val <name> = arrayOf(...)` 的字符串数组。"""
    pattern = re.compile(
        rf"val\s+{re.escape(name)}\s*(?::\s*Array\s*<[^>]*>)?\s*=\s*(?:arrayOf|listOf)\s*(?:<[^>]*>)?\s*\("
    )
    for match in pattern.finditer(text):
        open_idx = text.find("(", match.end() - 1)
        close_idx = balanced(text, open_idx)
        if close_idx < 0:
            continue
        items = parse_string_array(text[open_idx:close_idx])
        if items:
            return items
    return []


def find_owner_block(text: str, owner: str) -> str | None:
    """取 `interface Owner { ... }` / `enum class Owner(...) { ... }` / `companion object { ... }` 的块内容。"""
    pattern = re.compile(
        rf"(?:interface|enum\s+class|object)\s+{re.escape(owner)}\b[^{{]*\{{"
    )
    match = pattern.search(text)
    if not match:
        return None
    open_idx = match.end() - 1
    depth, i, in_str = 0, open_idx, None
    while i < len(text):
        ch = text[i]
        if in_str:
            if ch == "\\":
                i += 2
                continue
            if ch == in_str:
                in_str = None
        elif ch in "\"'":
            in_str = ch
        elif ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return text[open_idx:i]
        i += 1
    return None


def find_enum_names(text: str, enum_name: str) -> list[str]:
    """枚举取常量名顺序（`entries.map { it.displayName }` 无法静态取值时的兜底）。"""
    block = find_owner_block(text, enum_name)
    if not block:
        return []
    names = re.findall(r"^\s{4}([A-Z][A-Z0-9_]*)\s*[,(]", block, re.M)
    return names


def pick_options(arg: str, local_text: str, all_sources: dict[str, str]) -> list[str] | None:
    """把选项参数还原成字符串数组：字面量数组、作用域内的具名数组，或枚举常量。

    解析顺序很关键：先在本模型的源码里找，再限定到 `Owner.xxx` 的类/接口块内，
    最后才跨文件兜底——否则各模块里同名的 `nickNames` 会互相污染。
    """
    arg = arg.strip()
    if "arrayOf" in arg or "listOf" in arg:
        items = parse_string_array(arg)
        return items or None
    if not re.fullmatch(r"[A-Za-z_][\w.]*", arg):
        return None

    parts = arg.split(".")
    # `Owner.CONSTANT.field` 是值引用，不是选项数组；继续按枚举兜底会得到常量名。
    if len(parts) > 2:
        return None
    field_name = parts[-1]
    owner = parts[0] if len(parts) > 1 else None

    if owner:
        block = find_owner_block(local_text, owner)
        if block:
            items = find_named_array(block, field_name)
            if items:
                return items
            names = find_enum_names(local_text, owner)
            if names:
                return names

    items = find_named_array(local_text, field_name)
    if items:
        return items

    for text in all_sources.values():
        if owner:
            block = find_owner_block(text, owner)
            if block:
                items = find_named_array(block, field_name)
                if items:
                    return items
                names = find_enum_names(text, owner)
                if names:
                    return names
    return None


def expand_template(raw: str, constants: dict[str, str]) -> str:
    """展开 Kotlin 字符串模板里的 `${CONST}` / `$CONST`。

    源码里大量字段名写成 `"${FIELD_PREFIX}任务"`（如网商银行），
    只取引号内的字面量会把模板原样带给页面，用户看到的就是 `${FIELD_PREFIX}任务`。
    解析不到的占位符保持原样，便于在页面上发现漏网常量。
    """

    def replace(match: re.Match) -> str:
        name = match.group(1) or match.group(2)
        return constants.get(name, match.group(0))

    return re.sub(r"\$\{(\w+)\}|\$(\w+)", replace, raw)


def pick_literal(arg: str, constants: dict[str, str] | None = None):
    """把构造参数还原成 JSON 字面量；识别不了就返回 None。"""
    arg = arg.strip()
    if not arg:
        return None
    if re.fullmatch(r'"(?:[^"\\]|\\.)*"', arg):
        value = json.loads(arg)
        return expand_template(value, constants) if constants else value
    if re.fullmatch(r"true|false", arg):
        return arg == "true"
    if arg == "null":
        return None
    number = eval_int(arg)
    if number is not None:
        return number
    return None


FIELD_CALL = re.compile(
    r"\b(" + "|".join(FIELD_KINDS) + r")\s*(?:<[^>]*>)?\s*\("
)


def parse_field(
    call_type: str,
    args: list[str],
    local_text: str,
    all_sources: dict[str, str],
    constants: dict[str, str],
) -> dict | None:
    if len(args) < 2:
        return None
    code = pick_literal(args[0], constants)
    name = pick_literal(args[1], constants)
    if not isinstance(code, str) or not isinstance(name, str):
        return None

    kind = KIND_MAP.get(call_type, "STRING")
    meta: dict = {"code": code, "name": name, "type": kind}

    # 只取位置参数（`allowDisable = true` 之类单独处理），保持声明顺序。
    positional: list = []
    named: dict = {}
    for arg in args[2:]:
        arg = arg.strip()
        named_match = re.fullmatch(r"([A-Za-z_]\w*)\s*=\s*(.+)", arg, re.S)
        if named_match:
            value = pick_literal(named_match.group(2), constants)
            if value is not None or named_match.group(2).strip() == "null":
                named[named_match.group(1)] = value
            continue
        value = pick_literal(arg, constants)
        if value is not None or arg == "null":
            positional.append(value)

    if kind == "BOOLEAN" and positional:
        meta["default"] = bool(positional[0])
    elif kind in ("INTEGER", "CHOICE", "MULTIPLY_INTEGER") and positional:
        meta["default"] = positional[0]
    elif kind in ("STRING", "TEXT", "READ_TEXT", "URL_TEXT") and positional:
        meta["default"] = positional[0]
    elif kind in ("TIME_POINT", "TIME_POINT_LIST", "TIME_WINDOW_LIST", "TIME_TRIGGER",
                  "HOUR_OF_DAY") and positional:
        meta["default"] = positional[0]
        # 时间字段的第 4 个位置参数就是 allowDisable（意识不到的写法会漏掉“可关闭”能力）
        if len(positional) > 1 and isinstance(positional[1], bool):
            meta["allowDisable"] = positional[1]
        if len(positional) > 2 and isinstance(positional[2], bool):
            meta["allowSeconds"] = positional[2]
    elif kind == "INTERVAL_STRING" and positional:
        meta["default"] = positional[0]

    ints = [v for v in positional if isinstance(v, int)]
    if call_type == "MultiplyIntegerModelField" and len(ints) >= 3:
        meta["min"], meta["max"], meta["multiple"] = ints[1], ints[2], ints[3] if len(ints) > 3 else None
    elif call_type == "IntegerModelField" and len(ints) >= 2:
        meta["min"] = ints[1]
        if len(ints) >= 3:
            meta["max"] = ints[2]
    elif call_type == "IntervalStringModelField" and len(ints) >= 2:
        meta["min"], meta["max"] = ints[0], ints[1]
    elif call_type == "ChoiceModelField":
        for arg in args[2:]:
            if re.fullmatch(r"[A-Za-z_]\w*\s*=.*", arg.strip(), re.S):
                continue
            options = pick_options(arg, local_text, all_sources)
            if options:
                meta["options"] = options
                break

    for key, value in named.items():
        if key.startswith("allow") and isinstance(value, bool):
            meta[key] = value

    return meta


def resolve_constants(text: str) -> dict[str, str]:
    """收集 `const val X = "..."` 形式的字符串常量，供 getName() 间接引用。"""
    result = {}
    for match in re.finditer(r'\bconst\s+val\s+(\w+)\s*(?::\s*String)?\s*=\s*"([^"]*)"', text):
        result.setdefault(match.group(1), match.group(2))
    return result


def parse_model(text: str, sources: dict[str, str]) -> dict | None:
    text = strip_comments(text)
    constants = resolve_constants(text)

    name_match = re.search(r'override fun getName\(\)\s*:\s*String\s*=\s*"([^"]*)"', text)
    if not name_match:
        name_match = re.search(r'override fun getName\(\)[^{]*\{[^}]*return\s*"([^"]*)"', text)
    if name_match:
        label = name_match.group(1)
    else:
        # getName() = DISPLAY_NAME 这类常量引用
        ref = re.search(r"override fun getName\(\)\s*:\s*String\s*=\s*(\w+)", text)
        label = constants.get(ref.group(1), "") if ref else ""

    group_match = re.search(r"override fun getGroup\(\)[^=]*=\s*ModelGroup\.(\w+)", text)
    if not group_match:
        group_match = re.search(r"override fun getGroup\(\)[^{]*\{[^}]*ModelGroup\.(\w+)", text)
    group = group_match.group(1) if group_match else "OTHER"

    enable_match = re.search(
        r'override\s+val\s+enableFieldName\b[^\n]*\n?\s*get\(\)\s*=\s*"([^"]*)"',
        text,
    )
    # Model 基类默认是「开启<模块名>」，只有 override 的模块才用自带文案。
    enable_label = enable_match.group(1) if enable_match else f"开启{label}"

    fields: dict[str, dict] = {}
    for match in FIELD_CALL.finditer(text):
        open_idx = match.end() - 1
        close_idx = balanced(text, open_idx)
        if close_idx < 0:
            continue
        args = split_args(text[open_idx + 1:close_idx])
        meta = parse_field(match.group(1), args, text, sources, constants)
        if not meta:
            continue
        # 同一字段可能被重复声明（companion 里定义、getFields 里引用），保留首次
        if meta["code"] not in fields:
            # 描述必须属于本次构造：窗口只到下一个 addField / 下一个 val 声明为止，
            # 否则会串到相邻字段上。
            tail = text[close_idx + 1:close_idx + 1200]
            boundary = re.search(
                r"\n\s*(?:modelFields\.addField|fields\.addField|val\s|private\s+val\s|internal\s+val\s)",
                tail,
            )
            chain = tail[:boundary.start()] if boundary else tail
            desc_match = re.search(r'\.withDesc\(\s*((?:"[^"]*"\s*\+?\s*)+)\)', chain)
            if desc_match:
                parts = re.findall(r'"([^"]*)"', desc_match.group(1))
                if parts:
                    meta["desc"] = expand_template("".join(parts), constants)
            if re.search(r"\.asSwitch\(", chain):
                meta["asSwitch"] = True
            fields[meta["code"]] = meta

    if not fields:
        return None

    return {
        "code": "",
        "name": label,
        "group": group,
        "groupName": GROUP_NAMES.get(group, group),
        "enableField": {"code": "enable", "name": enable_label},
        "fields": fields,
    }


def inject_into_editor(schema_json: str) -> None:
    """把 schema 内嵌进编辑器页面，页面保持单文件、可 file:// 直接打开。"""
    if not EDITOR.exists():
        print(f"提示：{EDITOR.name} 不存在，跳过内嵌", file=sys.stderr)
        return
    html = EDITOR.read_text(encoding="utf-8")
    begin = html.find(SCHEMA_BEGIN)
    end = html.find(SCHEMA_END)
    if begin < 0 or end < 0:
        print(f"提示：{EDITOR.name} 里找不到 schema 标记，跳过内嵌", file=sys.stderr)
        return
    block = f"{SCHEMA_BEGIN}\nconst CONFIG_SCHEMA = {schema_json};\n{SCHEMA_END}"
    updated = html[:begin] + block + html[end + len(SCHEMA_END):]
    if updated != html:
        EDITOR.write_text(updated, encoding="utf-8")
        print(f"已内嵌 schema 到 {EDITOR.name}")


def main() -> int:
    if not SRC.is_dir():
        print(f"找不到源码目录: {SRC}", file=sys.stderr)
        return 1

    sources: dict[str, str] = {}
    for path in SRC.rglob("*.kt"):
        sources[str(path.relative_to(SRC))] = read(path)

    models: list[dict] = []
    for model_code in MODEL_ORDER:
        path = next(
            (p for rel, p in ((r, SRC / r) for r in sources) if p.stem == model_code),
            None,
        )
        if path is None:
            print(f"警告：找不到模型 {model_code}", file=sys.stderr)
            continue
        parsed = parse_model(read(path), sources)
        if not parsed:
            print(f"警告：{model_code} 未解析到字段", file=sys.stderr)
            continue
        parsed["code"] = model_code
        models.append(parsed)

    schema = {
        "generatedBy": "dashboard/make_config_schema.py",
        "groupOrder": GROUP_ORDER,
        "models": models,
    }
    schema_json = json.dumps(schema, ensure_ascii=False, indent=1)
    OUT.write_text(schema_json, encoding="utf-8")
    inject_into_editor(schema_json)

    total = sum(len(m["fields"]) for m in models)
    print(f"已写入 {OUT.name}：{len(models)} 个模型 / {total} 个字段")
    for model in models:
        print(f"  {model['code']:<20} {model['name']:<8} {len(model['fields']):>3} 字段")
    return 0


if __name__ == "__main__":
    sys.exit(main())
