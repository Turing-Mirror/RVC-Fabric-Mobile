# Shizuku 虚拟麦克风接入方案（POC-1 调研纪要）

本文件保留早期调研记录。v1 已新增独立 Shizuku shell 用户服务，并同时保留 Magisk／LSPosed root 路线；当前实现与限制以 [mobile-v1.md](mobile-v1.md) 为准，两种方案均待真机验收。

## 目标

让 QQ、微信、游戏等第三方应用在录音时，采到的是"电脑回传的变声后音频"，而非手机真实麦克风。全程免 root。

## 候选路径

### 路径 A：VirtualDeviceManager 虚拟音频（Android 13+，优先验证）

- 依据：`yume-chan/MicInjector` 展示 Android 13+ 的 shell AudioPolicy 注入，仅验证了部分应用及 CAMCORDER 预设；不能据此宣称可路由给任意应用。其约 100ms 数字不是本项目实测。
- 要点：
  - shell 身份持有创建虚拟设备的权限入口；Shizuku 以 shell uid 运行代码，可复用同一机制。
  - 需要处理采集预设（CAMCORDER / VOICE_COMMUNICATION / DEFAULT）差异，QQ 与游戏多走 VOICE_COMMUNICATION。
- 风险：API 属半公开，各 ROM 实现差异需实测矩阵。

### 路径 B：AudioPolicy 层虚拟输入设备注册（Android 11+）

- 依据：`suer781/MaidMic` 标注"Shizuku AAudio 非 root 推荐方案"；`papergray/MicUp` 的 Shizuku 档位。
- 要点：以 shell 身份通过 binder 向 audio 服务注册输入源，将本 App 的 AudioTrack 流映射为系统可见的输入。
- 风险：binder 接口未文档化，ROM 更新可能失效。

### 路径 C：LSPosed/Zygisk 注入（兜底，仅 root 设备）

- hook 目标进程 `AudioRecord.read()` / AAudio 回调，替换缓冲区。
- 反作弊风险高，仅作为高级用户选项，不进入默认宣传。

## 验证清单

1. 测试机三台以上（建议：小米 HyperOS、华为 HarmonyOS 兼容层、原生 Pixel）。
2. 在每台机器上分别验证路径 A/B：QQ 实时通话、QQ 语音消息、王者荣耀组队语音、和平精英语音。
3. 记录：能否被目标应用枚举为可选输入、实际采样率与声道、重启后恢复流程耗时。
4. 输出兼容性矩阵，决定最低支持版本与降级策略。

## 参考实现

| 项目 | 地址 | 借鉴点 |
|---|---|---|
| MicInjector | github.com/yume-chan/MicInjector | shell 权限创建虚拟麦的最小示例 |
| GlassMic | github.com/lm060719/io.mo.glassmic | AudioRecord/AAudio 双路拦截 + PCM 管道 |
| MaidMic | github.com/suer781/MaidMic | Root/Shizuku/无障碍三级降级结构 |
