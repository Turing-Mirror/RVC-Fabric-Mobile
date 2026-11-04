# 手机版 v3

## 安装与启动

覆盖安装 `RVC-Fabric-Mobile-v3.apk`。应用名称、包名、设置和 LSPosed 作用域延续原安装；安装完成后重新打开应用，并重启启用了模块的目标应用。

电脑桥接需要 Windows、Python 3.10 及以上，以及完整的 RVC Fabric 桌面目录。首次运行：

```powershell
./scripts/run_bridge.ps1 -DesktopRoot "F:\Dev\Turing-Mirror\RVC-Fabric" -InputDenoise
```

脚本在桥接目录的 `.local/bridge-venv/` 中安装网络服务依赖，桌面 `Runtime` 保持原样。推理通过独立的桌面 Runtime 进程完成。Python 不在 PATH 时使用 `-Python "C:\Python313\python.exe"`。仅安装依赖可运行 `scripts/setup_bridge.ps1`。

手机填写电脑局域网地址、端口和启动窗口的配对码。默认端口为 8787，配对码保存在 `.local/pairing.token`，重启后沿用。选择音色并等待加载完成，再开启变声。电脑监听由手机单独开启并选择播放设备。手机监听默认关闭，只允许已连接的耳机。

Root 用户在 LSPosed 中启用本应用模块，选择目标应用，再在手机版设置中选择 Root 麦克风与目标应用。切换接入方式后重新启动目标应用。Shizuku 路线独立保留，要求 Android 13 及以上及相应授权。

## 行为变化

- 模型选择先完成预热，再报告加载完成。旧连接的迟到回调不会覆盖新连接；连接和操作均有超时。
- 文件转换完成后保持实时变声停止，用户按需重新开启。试听文件前等待停止确认。
- 文件导入、结果下载与录音采用流式读写。每个文件最多 64 MiB，解码音频最长 10 分钟。转换分块写入结果，取消或失败时清理未完成结果。
- 转换记录在界面重建后恢复；重新连接同一桥接实例时继续查询任务。上传失败的本地临时文件保留，可在重连时重试。桥接重启后清除旧远端任务引用。
- 原生音频回调从独立线程的缓冲中读取，不在回调内等待套接字。Java AudioRecord 支持阻塞／非阻塞读取，并处理数组、直接缓冲区及采样率转换。
- 页码、每页条数、搜索、收藏、最近使用和四页结构保持不变。换页回到列表顶部；开关具有可访问性名称。

## 运维

网络服务使用 aiohttp 3.14.5，推理依赖继续由桌面 Runtime 提供。`requirements-lock.txt` 记录验证过的 Windows x64 / Python 3.13 依赖；`requirements.txt` 为其他受支持 Python 版本选择兼容依赖。支持携带配对凭据的 `GET /v1/health` 检查版本、连接状态和后台任务存活情况。

默认 HTTP 模式用于受信任的局域网。跨网络部署需要配置 `--tls-cert` 和 `--tls-key`，手机使用具有有效证书的 HTTPS 地址。不要直接将默认 HTTP 端口映射到公网。

上传与转换缓存位于桌面 `User_Data/mobile/`；启动时清理超过七天、符合桥接生成命名规则的缓存文件。正式项目的构建、工具、日志和模拟器数据放在 `.local/`，交付包放在 `dist/`，均被 Git 忽略。

## 构建

```powershell
cd android-app
./gradlew.bat -PcompatibilitySigning=true :app:assembleRelease :app:testDebugUnitTest :app:lintRelease
cd ..
./scripts/package.ps1
```

兼容构建使用本机原有开发签名，生成非调试 APK，可覆盖此前 v2。签名私钥不随源码或桥接包分发。正式公共渠道签名及旧安装迁移需要发布方另行确定；本次不自动替换签名身份。

验证详情与未完成的设备验收见 [v3 审计记录](audit-v3.md)。
