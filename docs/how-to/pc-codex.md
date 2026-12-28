# 电脑 Codex 路径

投影仪由原厂 AIUI 识别遥控器语音。无输入框时，电脑 Codex 路径把转写和最近两轮助手对话发到电脑的 Magpie。插件在后台启动原生 Codex CLI，投影仪轮询结果，再用原厂 TTS 播报。Codex 每轮独立运行，通过最近对话理解追问。

## 电脑端配置

1. 确认 Magpie 本机网关的 `/v1/responses` 可调用 `group/global-voice-helper`，且电脑安装了原生 Codex CLI 和 Android Platform Tools。插件默认使用本机 Magpie 的默认端口。
2. 给启动 Magpie 的 Windows 用户设置 `VOICE_CODEX_PROJECTOR_SERIAL`，值取自电脑上 `adb devices` 列出的目标投影仪。可用 `VOICE_CODEX_EXECUTABLE` 指定原生 Codex 可执行文件，用 `VOICE_CODEX_ADB_DIR` 指定 Platform Tools 目录。Magpie 需重新启动才能继承新的用户环境变量。
   如果已启动的 Magpie 桌面进程没有继承新的用户环境变量，也可在 `~/.config/magpie/plugin-work/voice-codex/projector.env` 写入 `VOICE_CODEX_PROJECTOR_SERIAL=<投影仪序列号>`；插件进程环境变量优先，配置文件作为兜底，重启 Magpie 后生效。
3. 将下面命令中的 `magpie` 换成正在使用的 Magpie CLI（Windows 可使用 `magpie.com`）。在稳定 checkout 根目录执行。

```powershell
magpie plugin add (Resolve-Path .\pc\voice-codex).Path
magpie plugin builtin on tools
```

4. 创建专用 Gateway Key。用生成的 ID 替换下面的占位值，先限制模型，再限制 MCP 工具。Key 只填入受信任设备的设置页。

```powershell
magpie gateway-key add VoiceCodex
$voiceKeyId = '<生成的 Key ID>'
magpie gateway-key models $voiceKeyId none
magpie gateway-key mcp $voiceKeyId magpie-tools/voice-codex_voice_codex_start magpie-tools/voice-codex_voice_codex_get magpie-tools/voice-codex_voice_codex_cancel
```

限制 Magpie 网关的入站访问范围，允许投影仪连接。HTTP 会明文传输令牌，仅在受信任的隔离局域网使用。插件默认采用 `workspace-write` 沙箱，并在 Windows 上使用非提权模式。用一个普通问题验收问答，再用“打开设置”验收 ADB，按设备实际界面判定成功。

## 投影仪端设置

在“助手执行路径”选择“电脑 Codex”，填写电脑 Magpie 地址（也可填完整的 `/mcp/magpie/tools` 地址）和 MCP 专用令牌。点“测试电脑连接”，确认网关能列出三个工具后，再点“保存并切换”。连接测试只检查网关和工具，即使成功也要实际问一次来验证 Codex 启动。

返回键会请求电脑取消当前任务。网关不可达时取消可能无法送达。失败直接提示，切换回“当前模型接口”即可恢复原有本地快速命令和 Responses API。输入框听写继续使用原厂 AIUI。
