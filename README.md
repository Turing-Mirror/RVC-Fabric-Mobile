# RVC Fabric Mobile v4

手机采集声音，电脑使用 RVC Fabric 的真实引擎变声。手机支持耳机监听、录音转换、音色预设、音频插播，以及 Shizuku 和 Magisk／LSPosed 两种麦克风接入方式。

## 使用

1. 覆盖安装 `RVC-Fabric-Mobile-v4.apk`，电脑使用包含手机配对功能的 RVC Fabric Neptune。手机和电脑连接同一局域网，或使用 USB 网络共享。
2. 电脑打开“其他”，在顶部“手机配对”中显示二维码。手机点击“扫码配对”，也可导入二维码图片或手动粘贴配对内容。
3. 配对后在手机明确开启“手机麦克风”，选择音色和预设，再从手机或电脑 Dock 开启变声。配对和录音是两个独立操作，重连已记住电脑不会自动录音。
4. 电脑的“其他 → 手机配对”可切换输入来源、管理设备、设置电脑监听与声音输出、输入降噪和增益。电脑 Dock 显示“移动端变声中”，并保留“已配对移动端”状态。
5. 耳机监听默认关闭，连接耳机后按需要开启；不支持手机扬声器监听，避免循环回授。Root 和 Shizuku 两条路线独立保留，详见下表。

原有独立桥接继续兼容。需要连接尚未提供手机配对入口的桌面端时，可运行：

   ```powershell
   ./scripts/run_bridge.ps1 -DesktopRoot "F:\Dev\Turing-Mirror\RVC-Fabric" -InputDenoise
   ```

   将示例路径替换成自己的桌面端目录。需要 Python 3.10 及以上；首次运行会在桥接目录中安装独立的网络环境，桌面 Runtime 仅用于推理。也可以单独安装依赖：

   ```powershell
   ./scripts/setup_bridge.ps1
   ```

独立桥接使用手动填写地址和配对码。Neptune 内置连接无需另外运行 Python 网络桥接进程。

| 设备 | 接入方式 |
| --- | --- |
| 无 root，有 Shizuku | Android 13 及以上启动 Shizuku，开启应用内 Shizuku 麦克风并授权 |
| 已有 Magisk 和 LSPosed | 在 LSPosed 中启用本 APK 的模块并勾选目标应用，开启应用内 Root 麦克风，确认目标包名，重启目标应用 |

两条路线均保留。不要对本应用或系统框架启用 LSPosed Hook。具体应用兼容性需要真机验证。

电脑上的语音软件也要接收手机变声时，可添加 `--output-device "CABLE Input (VB-Audio Virtual Cable)"`；设备名以本机实际完整名称为准。

电脑直接监听可用 `--output-device "Microsoft Sound Mapper - Output, MME"`，跟随电脑默认播放设备；手机监听可保持关闭。需要电脑推理前输入降噪时添加 `--input-denoise`，不改写桌面端设置。

## 功能

v4 的配对、操作与开发说明见 [使用说明](docs/mobile-v4.md)。原有音频接入实现与设备验收边界见 [v3 审计记录](docs/audit-v3.md)。

- 四个页面：实时变声、文件转换、音频库、设置。音色、预设、目标应用和设备列表采用页码分页，支持搜索；音色支持收藏和最近使用。设置可切换界面语言与每页条数。
- 手机显示实际模型加载状态与输入电平，分别控制电脑监听、手机耳机监听和应用麦克风接入；电脑输出设备与输入降噪可以直接操作。

- 实时 RVC：复用桌面端推理、SOLA 拼接、降噪及后处理；移除早期独立 DSP 五档假音色。
- 音色与预设：读取电脑音色、绑定的 index 及 `.tmvp`；运行中切换音色、预设、音高和总音量。
- 录音与转换：应用内录音最多十分钟，文件最多 64 MiB；最多八个音色对比，支持取消、原声与结果试听、WAV 保存和分享。
- 音频插播：读取电脑音频库及裁剪范围，支持十六路混音、暂停、停止、循环与音量。
- Shizuku：shell 用户服务注册音频注入策略，无需安装 LSPosed；支持设备允许的语音通信、识别及相机采集预设。
- Root：LSPosed 的 Java AudioRecord 和原生 AAudio Hook；提供 arm64-v8a、armeabi-v7a、x86_64。

## 开发

```powershell
python -m unittest discover -s tests -p "test_*.py" -v
python tests/check_strings.py
cd android-app
.\gradlew.bat -PcompatibilitySigning=true :app:assembleRelease :app:testDebugUnitTest :app:lintRelease
```

需要 JDK 17、Android SDK 35、NDK 27.0.12077973、CMake 3.22.1。设置 `JAVA_HOME` 和 `ANDROID_HOME`，或在未入库的 `android-app/local.properties` 设置 `sdk.dir`。Gradle Wrapper 已入库。

v2 使用与验证见 [docs/mobile-v2.md](docs/mobile-v2.md)，原有协议及音频接入边界见 [docs/mobile-v1.md](docs/mobile-v1.md)。兼容签名供已有安装升级验证；公共发布需要维护独立的正式签名及迁移方案。
