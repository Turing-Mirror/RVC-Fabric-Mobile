# 手机版更新 v1

## 结构

手机 AudioRecord → 配对后的 WebSocket → 电脑 RVC 公共处理模块 → 音频库混音 → 手机监听／Shizuku／LSPosed。

电脑桥接独立运行，读取已安装桌面端的 Runtime、模型、index、预设、音频库；不写桌面设置或争用 `command.json`。它有独立 GPU 模型实例，与桌面同时推理时会额外占用显存。不是将桌面 Tauri 界面直接移植到手机。

`RvcEngine` 使用 `tools/realtime_block.py` 的公共处理与块几何，网络调度在外层。上一块耗时写回 `last_infer_ms`；DirectML 的 IO 缓冲放在 CPU。切换、设置和推理经单线程执行器串行运行，切换时清空旧会话缓冲。

输入／输出是 48 kHz、单声道、PCM16LE、20 ms。模型预设决定推理块长；不足 20 ms 的输出余数跨块保留，避免 250 ms 等块长持续补零造成时钟漂移。输入最多积压两秒；断线停止会话，无输入两秒自动停止推理。

文件转换暂停实时会话，完成后恢复先前的音色、设置及运行状态。输入和结果位于桌面 `User_Data/mobile/`；不自动删除用户音频。FFmpeg 从桌面安装目录或 PATH 查找，缺少时明确报错。

## 协议 1

所有入口要求 `Authorization: Bearer <配对码>`。默认 TCP 8787，可通过 `--port` 调整；局域网与 USB 网络共享使用同一协议。新协议替换早期 WS + UDP 双端口试验。

| 入口 | 内容 |
| --- | --- |
| `GET /v1/ws` | `welcome` 包含协议、音频格式、音色、预设、音频库、桌面版本；只允许一个音频会话 |
| WS 二进制 | 每帧 1920 字节，双向格式一致 |
| `select` | `voice` 稳定 ID，可选 `profile`；`__default__` 表示音色默认预设 |
| `settings` | `patch` 可含 `pitch`、`formant`、`index_rate`、`out_gain_db`、`block_time` |
| `start`／`stop` | 开始／停止；未选择真实音色不能开始 |
| `refresh` | 重读电脑音色、预设和音频库 |
| `play` | 混入库中指定 `id` 的音频片段 |
| `clip` | `id`、`action`、`value` 控制暂停、循环、音量、定位、停止；`stop_all` 停止所有片段 |
| `master_gain` | 混音总增益 0–2 |
| `POST /v1/uploads` | 上传原始文件字节，返回上传 ID；不接受客户端指定电脑路径 |
| `POST /v1/jobs` | 上传 `file`、音色 ID 列表 `voices`、`pitch`；返回任务 ID |
| `GET /v1/jobs/{id}` | 状态、进度、原声与各音色输出文件 |
| `DELETE /v1/jobs/{id}` | 请求取消，下一个音频块生效 |
| `GET /v1/files/{name}` | 仅下载本服务生成的原声或转换结果 |

`--diagnostic` 是明确标注的原声链路验证，不提供 DSP 假音色或 RVC 转换。

## 两种麦克风接入

两种方案并存，运行时选用其一，不强迫任何设备安装另一套环境。

### Shizuku，无需 root

Android 13 以上，以 Shizuku 用户服务的 shell 身份注册 AudioPolicy 注入 mix，为 VOICE_COMMUNICATION、VOICE_RECOGNITION、CAMCORDER 分别创建 AudioTrack。Binder 发送 PCM16，每个录音预设独立队列及写入线程；关闭或断开服务时释放轨道并注销策略。客户端采集使用 MIC，避免把自己的输入也改成回传。

系统必须允许 shell 注册所需策略；不兼容的 ROM 会返回实际错误。MIC／DEFAULT 和厂商私有采集路径不在当前覆盖范围。没有将参考示例的相机录音成功推导成所有应用可用。

### Magisk／LSPosed，root

APK 同时是客户端及 LSPosed 模块。Java Hook 接管指定目标的 `AudioRecord.startRecording/read/stop/release`，支持 byte、short、float、ByteBuffer，按目标采样率和单／双声道适配。通过 LSPosed 官方 `native_init` API 处理 AAudio 同步输入和回调，支持 PCM16／float。

目标进程通过 ContentProvider 查询启用状态，Provider 核对调用 UID 对应包名；PCM 抽象 Unix socket 再核对对端 UID。每个录音流独立队列、缺帧补静音。目标包名与 LSPosed 作用域都要包含目标应用；改变开关或作用域后重启目标应用。

原生 AAudio 仍由原流维持节拍，受具体系统的并发录音策略影响。OpenSL ES 直接采集、厂商私有音频路径没有声明支持。无需另外刷 HAL 或修改 SELinux。

参考：[LSPosed Native Hook](https://github.com/LSPosed/LSPosed/wiki/Native-Hook)、[Android AudioPolicy 注入示例及其限制](https://github.com/yume-chan/MicInjector)。

## 验证情况

2026-10-19：

- Debug APK 及 arm64-v8a、armeabi-v7a、x86_64 原生库可构建；Android Lint 无错误。
- 八语言结构、占位符与引用校验通过。
- Python 回归覆盖预设／index、混音、暂停／循环／停止、鉴权、上传访问、单会话及 WS 音频回传；在 Python 3.13／aiohttp 3.12 和桌面 Python 3.9／aiohttp 3.8.3 分别验证。
- 真实桌面 Runtime 加载 Serika 音色，调用公共处理模块，输出长度和数值检查通过。
- `tests/live_workflow.py` 验证真实 RVC 的 WS 音频回传、上传、两音色转换、结果 WAV 下载与原音色恢复。
- `adb devices -l` 没有连接设备。Android 安装操作、后台采集、Shizuku 策略注册、LSPosed 注入、QQ／微信／游戏通话、USB 链路和端到端延迟均尚未真机验收。

代码构建与 PC 验证不等于手机通话验收。Debug APK 使用开发签名；正式发布签名私钥不入库。

### 2026-10-19 真机故障修复

随后接入 PJF110（Android 15）真机。原版确认处于运行状态、MIC 未被系统静音，但界面为 `0.0 ms processing, 2000.0 ms buffer`。桥接日志确认 Python 3.9 报错 `got Future attached to a different loop`：CLI 在 `web.run_app` 前创建音频队列，队列绑定到非服务事件循环，导致音频任务退出。

音频队列改在 aiohttp startup 内创建；新增同步构造、另一事件循环启动并回传音频的回归测试。断线写入异常不再终止音频／状态任务；后台任务异常写入完整日志并停止运行状态。Android 在重连前清除旧 ERROR，避免新建前台服务被旧错误立即停止。真机重连还发现 Root broker 的阻塞 accept 在 close 后仍占用抽象 socket 地址，报 `Address already in use`；停止时先唤醒 accept、等待线程退出，释放地址后再重连。APK 保留原包名及签名，versionCode 为 4，支持保留数据覆盖安装。

桌面 Python 3.9／aiohttp 3.8.3 与 Python 3.13 均通过 9 项回归；APK 构建及 Lint 通过。真机连接原局域网地址、选择 amitaro、开启实时变声后，界面实测处理耗时约 31 ms、缓冲 0 ms；连续三次断开、重连无需重启进程，未再出现地址占用错误。此数值是电脑单块处理耗时，不是手机端到端延迟；本次不据此声明 QQ、微信或游戏的 Root 注入已经验收。

### 2026-10-19 手机外放回授修复

用户报告撕裂炸音、无限重复，并确认使用手机外放。AudioPolicy 可用输出只有 Speaker、Earpiece、Telephony Tx，媒体路由为 speaker，未识别到耳机。旧版“耳机监听”直接播放到默认媒体输出，未确认实际输出设备，外放被 MIC 再次采集后循环变声。此前仅凭处理耗时和缓冲恢复正常宣布完成，没有完成声音验收。

监听改为显式选择已连接的有线／USB／蓝牙耳机类设备；没有设备时保持关闭并提示连接耳机。播放前核对实际路由与选定设备一致，尚未建立路由时只送静音；设备移除或路由改变时关闭监听、暂停并清空 AudioTrack 和待播放队列，UI 开关同步关闭。启动连接不再直接启动播放轨道，监听默认关闭；处理 AudioTrack 短写，避免丢弃未写完的样本。依据 [Android AudioRouting](https://developer.android.com/reference/android/media/AudioRouting) 区分 preferred 与 routed device，并按 [AudioTrack flush](https://developer.android.com/reference/android/media/AudioTrack#flush()) 要求先暂停再清空。

versionCode 5 保留原包名、签名和设置，已覆盖安装到同一台 PJF110。构建、Lint、两项 Android 路由单元测试和八语言 49 条校验通过。真机无耳机状态点击监听后，显示连接耳机提示、开关保持关闭，AudioTrack 为 idle，变声处理继续运行；测试没有开启外放。实际耳机播放质量、耳机拔出与第三方应用 Root 注入尚未完成真机验收，不将运行状态视为音质通过。

### 电脑监听与输入降噪

`--input-denoise` 在 RVC 推理前启用桌面公共引擎的 `I_noise_reduce`，对当前桥接会话和后续切换的音色生效，不写桌面配置。真实 Runtime 的 amitaro 三块推理验证降噪字段确实启用、输出长度正确且数值有限；不能仅凭该测试断言嘶哑或撕裂已消除。

电脑监听改为独立 sounddevice 回调和有界 PCM FIFO，不在推理循环等待声卡写入。原同步写入在低缓冲设备上导致手机输入积压到两秒；播放设备失效曾报 `AUDCLNT_E_DEVICE_INVALIDATED`，现在只关闭电脑监听并报错，不让手机音频任务一同退出。FIFO 回归覆盖分段读取、读完补静音而不重复旧音频、积压上限及切换／停止清空。配置 `--output-device "Microsoft Sound Mapper - Output, MME"` 使用电脑默认播放链路；手机监听仍关闭。
