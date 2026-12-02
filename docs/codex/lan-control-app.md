# 任务卡：LAN Control 手机 App（RVC Fabric Mobile，第 5 步）

仓库：`F:\Dev\Turing-Mirror\RVC-Fabric-Mobile`，在 main 分支上新建 `lan-control` 分支工作。只改 `android-app/`、`tests/`（若需要）和本目录的文档。不改电脑端 `F:\Dev\Turing-Mirror\RVC-Fabric`。

## 必读

1. 方案：`F:\Dev\Turing-Mirror\RVC-Fabric\docs\lan-control-v1.md`，重点是「音频」「状态模型」「协议」「控制权」「加密」「手机 App 界面」。
2. 接口契约：`F:\Dev\Turing-Mirror\RVC-Fabric\docs\lan-control-backend-v1.md`（JSON 示例、参数白名单、错误码、帧头偏移）。以它为准；与本卡冲突时停下来问我。
3. 文案规范：`docs/COPYWRITING.md`。
4. 现有代码：`android-app/app/src/main/java/com/turingmirror/rvcmobile/` 下的 `net/`、`audio/`、`service/`、`ui/`。

## 要做的

### 连接与安全
- 接受 v2 配对载荷，保存实例 CA 公钥指纹（SPKI）。配对、`/v1/rpc`、`/v1/ws`、文件接口共用一个 TrustManager，只信任该指纹；指纹不符直接失败，不得回退到 HTTP 或系统信任。v1 载荷（旧版电脑端）仍能配对和使用旧流程。
- 控制连接走 `/v1/rpc`（JSON-RPC）：申请租约、按服务器给出的间隔续期、主动释放；写请求带 `lease`、`generation`、`requestId`、`expectedRevision`；处理 `control.lost`、接管和 `revision_conflict`（重新拉快照后再让用户操作，不自动重试写入）。
- 音频连接走 `/v1/ws` 和 `stream.attach`，按快照里的音频代次处理 v2 帧头；丢弃旧代次与重复帧。分别上报麦克风、监听、注入三项就绪状态。

### 生命周期拆分
- 录音、耳机播放、应用注入（Root/Shizuku）三段各自启停。只接收声音时不启动录音、不申请录音权限。
- 输入为手机麦克风时，断线即停止手机这一路，重连后提示已停止；输入为电脑麦克风时，断线重连后同步电脑当前状态。
- 前台服务只在确实有录音或播放时保持。

### 界面（保持现有四页底部导航和视觉）
- 实时页顶部加三段式路由条：
  1. 输入来源：点击拉起单选底部面板（电脑上的麦克风列表、这台手机的麦克风）。
  2. 引擎：当前音色名，运行时有轻微动效。
  3. 声音去向：汇总已启用项，点击拉起多选底部面板（电脑监听、电脑输出、这台手机耳机、这台手机的应用注入），每项可调增益；未授权 Root/Shizuku 的注入项禁用并标注状态。
  - 提交时一次发完整路由（`rvc.route.set`），界面显示服务器返回的实际结果。
- 开始按钮只在输入为手机麦克风时检查录音权限。
- 其他设备持有控制权时，路由条和主开关禁用，顶部显示「仅查看」并提供「接管」。
- 新文案加到全部语言的 `strings.xml`：`values`（英文）和 `values-b+zh+Hans` 填你的草稿，其余语言先填英文。把新增的键名、中文、英文列进 `docs/codex/lan-control-app-strings.md`，由我审定和翻译。`python tests/check_strings.py` 必须通过。
- 动效只用透明度和位移，时长不超过 300 毫秒；系统开启减少动画时不播放。

## 测试与完成标准

- 为租约续期、`control.lost`、`revision_conflict`、v2 帧头解析、指纹校验、生命周期拆分写单元测试。
- 在 `android-app` 目录运行 `.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` 全部通过；`python -m unittest discover -s tests -p "test_*.py" -v` 和 `python tests/check_strings.py` 通过。
- 能用模拟器的话，对着 Neptune 分支的电脑端开发版跑一次：配对、查看、申请控制、换输入来源、开关去向、被电脑收回。跑不了就写明原因。
- 提交到 `lan-control` 分支，提交信息用英文，结尾加一行 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`。不要推送，不要合并到 main，不要改版本号。
- 汇报：做完的、没做的及原因、测试结果、需要我审定的文案。
