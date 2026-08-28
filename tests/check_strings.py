"""语言包硬校验：八份 strings.xml 的结构与占位符必须一致，且不许有死条目。

桌面端那五个仓都有一份等价的 `check_i18n.mjs`，起因是 26.8 的一次事故：
新文案只写了一种语言就发布，其余语言下界面上直接显示字面 `{v0}`。
Android 这边的坑更深一层 —— 少一条 `<string>` 不会报错，构建照过，
`stringResource` 在运行时静默回落到默认语言，也就是**中文界面里混着英文**，
只有真机跑到那一屏才看得见。

四道：

1. 结构：每个语言包的 name 集合必须与默认包完全一致。
2. 占位符：`%1$s` 这类记号的集合必须与默认包一致 —— 多一个少一个都是
   运行时的 `IllegalFormatException`（崩溃），不是显示错。
3. 引用的 `R.string.x` 在语言包里必须真的有。少一条是编译错，但
   `getIdentifier` 之类的动态取用编译期查不出来，这里一并兜住。
4. 语言包里没人引用的条目不许留着。

用法：`python3 tests/check_strings.py`，返回码非 0 即失败。
"""

from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / "android-app" / "app" / "src" / "main" / "res"
SRC = ROOT / "android-app" / "app" / "src" / "main" / "java"
MANIFEST = ROOT / "android-app" / "app" / "src" / "main" / "AndroidManifest.xml"

#: 默认包。设备语言没有对应目录时落在它身上，所以它同时是基准。
BASE_DIR = "values"

TOKEN = re.compile(r"%(?:\d+\$)?[sdf]")
#: Kotlin/Java 侧的取用点。`R.string.x` 和 Compose 的 `stringResource(R.string.x)`
#: 都是这一个形状。
REF = re.compile(r"\bR\.string\.(\w+)")
#: 清单和布局里的 `@string/x`。
XML_REF = re.compile(r"@string/(\w+)")

#: 只有系统读、代码里不会出现的条目。加之前先确认它真的被平台按名字取用。
PLATFORM_OWNED = {"app_name"}

#: 界面还没做出来、文案先写好了的条目。
#:
#: 放在这里而不是删掉，是因为这几句是定稿的文案，删了下次要重写一遍；但也不能
#: 让它们混在正常条目里 —— 「这条还在用吗」永远要人肉判断，正是桌面端积下 163
#: 条死文案的原因。所以列在这儿，每一条写清楚等哪个东西落地。落地之后从这里
#: 划掉，第四道校验自然接管。
PENDING = {
    # vm/ShizukuVirtualMic.kt 现在是空壳（start() 里就一个 TODO），
    # 也没有任何界面调用它。等虚拟麦克风那一屏做出来。
    "shizuku_title",
    "shizuku_description",
    "shizuku_action_setup",
    # 遥测授权与关注引导：一行代码都还没有，连询问的时机都没定。
    "telemetry_request",
    "telemetry_accept",
    "telemetry_decline",
    "follow_request",
}


def load(path: Path) -> dict[str, str]:
    root = ET.parse(path).getroot()
    return {e.get("name", ""): (e.text or "") for e in root.findall("string")}


def tokens(s: str) -> str:
    return "|".join(sorted(TOKEN.findall(s)))


def main() -> int:
    packs = {
        d.name: load(d / "strings.xml")
        for d in sorted(RES.iterdir())
        if d.is_dir() and (d / "strings.xml").exists()
    }
    if BASE_DIR not in packs:
        print(f"找不到默认语言包 {RES / BASE_DIR / 'strings.xml'}")
        return 1

    base = packs[BASE_DIR]
    problems: list[str] = []

    for name, pack in packs.items():
        if name == BASE_DIR:
            continue
        for k in base:
            if k not in pack:
                problems.append(f"{name}: 缺 <string name=\"{k}\">")
                continue
            a, b = tokens(base[k]), tokens(pack[k])
            if a != b:
                problems.append(
                    f"{name}: 「{k}」占位符不一致\n"
                    f"    {BASE_DIR}: {a or '（无）'}\n"
                    f"    {name}: {b or '（无）'}"
                )
        for k in pack:
            if k not in base:
                problems.append(f"{name}: 多出默认包没有的 <string name=\"{k}\">")

    refs: dict[str, Path] = {}
    sources = [p for p in SRC.rglob("*") if p.suffix in {".kt", ".java"}]
    for path in sources:
        for m in REF.finditer(path.read_text(encoding="utf-8")):
            refs.setdefault(m.group(1), path)
    xml_files = [MANIFEST, *RES.rglob("*.xml")]
    for path in xml_files:
        if not path.exists() or path.name == "strings.xml":
            continue
        for m in XML_REF.finditer(path.read_text(encoding="utf-8")):
            refs.setdefault(m.group(1), path)

    for key, path in refs.items():
        if key not in base:
            rel = path.relative_to(ROOT)
            problems.append(f"{BASE_DIR}: 代码引用了不存在的 R.string.{key}（{rel}）")

    for key in base:
        if key in PLATFORM_OWNED or key in PENDING or key in refs:
            continue
        problems.append(f"{BASE_DIR}: 没有任何地方引用「{key}」（删掉，或把它接回界面）")

    # 反过来也要管：接上了却还留在名单里，名单就开始骗人了。
    for key in sorted(PENDING & refs.keys()):
        problems.append(
            f"{BASE_DIR}: 「{key}」已经被界面取用了，请把它从 PENDING 名单里划掉"
        )

    if problems:
        print(f"语言包校验失败，共 {len(problems)} 处：\n")
        for p in problems:
            print(f"  - {p}")
        return 1

    print(
        f"语言包校验通过：{len(packs)} 份 × {len(base)} 条，结构与占位符一致；"
        f"引用的 {len(refs)} 个条目全部有着落，包里也没有无人引用的死文案"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
