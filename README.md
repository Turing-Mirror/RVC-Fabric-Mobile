# RVC Fabric Mobile

手机连接电脑 RVC Fabric，电脑完成推理变声，手机端采集与回放。目标形态：在 QQ、游戏语音中直接使用变声后的声音（免 root 路线依赖 Shizuku 虚拟麦克风，方案见 `docs/SHIZUKU.md`）。

## 仓库结构

```
pc_bridge/          PC 端桥接服务（Python）
tests/              链路验证客户端（模拟手机）
android-app/        Android 客户端（Kotlin + Compose）
docs/COPYWRITING.md 文案规范
docs/SHIZUKU.md     虚拟麦克风技术方案
```

## 架构

```
手机 App                                电脑
┌──────────────────────┐              ┌────────────────────────┐
│ AudioRecord 采集      │   UDP 音频    │ BridgeServer            │
│   ↓ 20ms 帧          │ ──────────→  │   抖动环形缓冲           │
│ WebSocket 控制        │              │   ↓ 120ms 分块调度       │
│ （配对码鉴权/音色切换） │ ←──────────  │   变声引擎（DSP/RVC）    │
│ AudioTrack 回放       │   UDP 音频    │   ↓ 帧化                │
│ Shizuku 虚拟麦克风    │ ←──────────  │ （后续对接 RVC 推理管线） │
└──────────────────────┘              └────────────────────────┘
```

## 当前状态

| 模块 | 状态 |
|---|---|
| PC 桥接服务（控制面 + 数据面 + DSP 引擎） | 已实现，本机端到端验证通过 |
| 变声引擎 | DSP 引擎可用（原声/女声/男声/萝莉/机械音）；RVC 模型引擎适配中 |
| Android App | 工程骨架完成（连接、采集回放、音色切换、状态显示），需 Android Studio 构建 |
| Shizuku 虚拟麦克风 | 方案调研完成，待真机验证 |
| 有线连接（USB 网络共享） | 协议层天然支持，待真机验证 |

## 运行 PC 端

```bash
pip install -r requirements.txt
python -m pc_bridge.server --token TEST1234
```

启动后窗口显示本机地址与配对码。机器上有多张网卡（VPN、Docker、虚拟机、
USB 网络共享）时会把候选地址全列出来并标出默认出口 —— 填手机和电脑在同一
网段的那个。

## 本机链路自检（无需手机）

```bash
python tests/simulate_phone.py --token TEST1234 --voice loli --duration 4
```

预期输出：丢帧率 0%，输入/输出主频差约 +7 半音，判定"通过"。转换结果保存在 `tests/out/converted.wav` 可试听。

想拿一段真实录音当输入（而不是内置扫频音）时加 `--wav <路径>`，那条路径需要额外装 `soundfile`。

## 构建 Android 端

1. 用 Android Studio 打开 `android-app/`（首次打开自动生成 Gradle Wrapper）。
2. 连接手机，运行 `app`。
3. 填入电脑地址与配对码 → 连接 → 选择音色 → 开启变声。
   当前阶段变声结果通过耳机回放监听；写入 QQ/游戏需待虚拟麦克风功能就绪。

## 参数

| 参数 | 默认值 | 说明 |
|---|---|---|
| `--control-port` | 8787 | WebSocket 控制端口 |
| `--data-port` | 8788 | UDP 数据端口 |
| `--block-ms` | 120 | 处理块时长，影响延迟与负载平衡 |
| `--token` | 随机 | 配对码 |

## 与 RVC-Fabric 主工程的对接计划

1. 引擎替换：`engine_rvc.py` 对接主工程 `infer/lib/rtrvc.py`，复用 CUDA Graph、热换模型等既有优化；DSP 引擎保留为无显卡机器的降级路径。
2. 音色同步：接入主工程音色库（`configs/dsp_presets` 与已下载音色包），手机端音色列表改为实时拉取。
3. 发布：随桌面版分发 bridge 入口，或独立提供 `RVC Fabric Mobile 服务` 安装项；OTA 方案按 CNB 制品库清单执行（版本清单 JSON + SHA256 校验 + 强制最低版本）。
