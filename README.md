# Xsend

Xsend 是一个极简的局域网文件传输工具：没有账号、没有云端、没有遥测，文件只在同一局域网内的可信设备之间传输。

> Windows 10/11 x64 ↔ Windows 10/11 x64  
> Windows 10/11 x64 ↔ Android 10+  
> 不支持 LocalSend 协议，也不要求与原版 LocalSend 互传。

**开发状态：** v0.1 核心测试、Windows 构建与启动、Android APK 构建已通过；Windows ↔ Android 真机、Windows 热点和不同路由器环境的发布前联调仍待执行。

## 目前能做什么

- 同一子网自动发现设备；支持 Windows 热点
- 手动输入 IP 作为发现兜底
- 首次连接显示 6 位验证码，双方确认后保存为可信设备
- 可信设备自动接收；未知设备不能发送
- 多文件、文件夹并保留相对路径
- Windows 拖拽文件/文件夹到窗口，或使用文件选择器
- Android 系统分享入口（`ACTION_SEND` / `ACTION_SEND_MULTIPLE`）、文件和文件夹选择器
- 一次传输任务包含多个文件，顺序流式传输
- 全局 TLS 加密、证书指纹固定、SHA-256 校验
- 大文件断点续传：网络中断时自动重连并续传；发送界面再次点击发送会复用同一任务 ID
- 接收端路径安全校验、不覆盖已有文件、先写 `.part` 再原子落盘
- GitHub Releases 发布：Windows 可分发目录压缩包 + Android APK
- **v0.2 网页入口（开发中）**：原生主机可开启局域网 HTTPS 网页，让没有安装 Xsend 的浏览器上传文件到主机，或下载主机明确分享的文件

## 不在 v0.1 范围内

- LocalSend 协议兼容
- iOS、macOS、Linux
- 跨网段、NAT 穿透、中继、互联网传输
- 自动更新
- 托盘常驻、Windows 资源管理器右键菜单、Android 后台服务
- 传输历史持久化
- Android 公共 Downloads 目录选择器（当前使用应用专属接收目录，可通过“最近接收”打开或分享文件）

## 网页入口

在 Windows 或 Android 原生界面点击 **网页入口 → 启用网页入口**，应用会监听 HTTPS 5443 并显示二维码。同一局域网里的另一台电脑或手机用浏览器扫码（或复制链接打开）后，主机上会显示 6 位验证码，确认允许后浏览器即可：

- 选择多个文件或文件夹，发送到主机的 `接收目录/Web/`
- 下载主机用户明确分享给网页的文件
- 查看上传和下载进度

网页由原生应用内置提供，不加载外部 CDN，也不需要互联网。首次打开会提示自签 HTTPS 证书不受信任，确认继续即可。浏览器会话是临时的，可随时在主机断开；关闭网页入口或退出原生应用后入口立即失效。

协议和接口说明见 [docs/web-entry.md](docs/web-entry.md)。

## 使用

1. 在 Windows 和 Android 上打开 Xsend，保持应用在前台。
2. 确保两台设备位于同一子网（同一路由器或 Windows 热点）。
3. Windows 首次弹出防火墙提示时，允许“专用网络”。
4. 在两台设备上找到对方；如果没有自动发现，在“手动 IP”输入对方的 IPv4 地址并点“连接”。
5. 点击“配对这台设备”。两块屏幕都会显示同一个 6 位验证码，核对一致后由接收端确认。
6. Windows 拖入文件/文件夹，或从 Android 分享文件到 Xsend；选择已信任设备并发送。
7. 接收端会自动保存到接收目录，并校验 SHA-256 后才出现在最终路径。

### 固定端口

| 用途 | 协议 | 端口 |
|---|---|---|
| 设备发现 | UDP 广播 | 49321 |
| TLS 传输 | TCP | 49322 |

## 文件保存位置

- Windows：`%USERPROFILE%\Downloads\Xsend`
- Android：`Android/data/io.github.xsend.app/files/Download/`，可在“最近接收”中打开或分享

接收目录中的 `.xsend/incoming/` 是断点续传临时数据，不要手动删除正在重试的任务。

## 安全

- 每个安装生成 ECDSA P-256 设备证书和私钥，保存在应用数据目录
- TLS 1.2/TLS 1.3，仅允许 AEAD 密码套件；没有明文降级
- 首次配对使用双方证书指纹和随机数派生的 6 位验证码
- 已配对设备固定证书指纹，证书变化必须重新配对
- 接收文件只在 SHA-256 和长度完全匹配后移动到最终目录
- 详细协议和威胁模型见 [docs/protocol.md](docs/protocol.md) 与 [SECURITY.md](SECURITY.md)

## 开发

要求：JDK 17、Android SDK 35、Gradle Wrapper（仓库已包含）。

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-17"
$env:ANDROID_HOME = "C:\path\to\android-sdk"

# 核心测试
.\gradlew.bat :core:test

# 运行 Windows 桌面开发版
.\gradlew.bat :desktopApp:run

# 构建 Windows 可分发目录
.\gradlew.bat :desktopApp:createDistributable

# 构建 Android Debug APK
.\gradlew.bat :androidApp:assembleDebug
```

Windows 构建输出在 `desktopApp/build/compose/binaries/main/app/Xsend/`，Android APK 在 `androidApp/build/outputs/apk/`。

Windows 分发目录由 Compose 的 jpackage 任务生成，需要 WiX Toolset 3.11。通常 Gradle 会自动下载；如果网络无法访问 GitHub，可安装 WiX 3.11 后设置环境变量 `WIX_PATH` 指向其目录，并给 Gradle 加上 `-Pcompose.desktop.application.downloadWix=false`。

### GitHub Actions 发布

`.github/workflows/release.yml` 在推送 `v*` tag 或手动触发时：

1. 运行 `:core:test`
2. 构建 Windows 可分发目录和 Android APK
3. 生成 `Xsend-windows-x64.zip`、`Xsend-android.apk`、`SHA256SUMS.txt`
4. 打 tag 时创建 GitHub Release

Android 正式签名可在仓库 Secrets 中配置：

| Secret | 含义 |
|---|---|
| `XSEND_KEYSTORE_BASE64` | keystore 文件 Base64 |
| `XSEND_KEYSTORE_PASSWORD` | keystore 密码 |
| `XSEND_KEY_ALIAS` | key alias |
| `XSEND_KEY_PASSWORD` | key 密码 |

未配置时 `assembleRelease` 会回退到 debug 签名，方便本地/测试构建；正式发布请配置签名密钥，并备份 keystore。Windows 当前未签名，首次运行可能出现 SmartScreen 提示。

## 项目结构

```text
core/            共享的 Java 核心：TLS、配对、信任、协议、断点续传
desktopApp/      Compose Desktop Windows 界面
androidApp/      Android 原生 Compose 界面与系统分享入口
docs/protocol.md 协议 v1
```

## 许可证

Apache License 2.0。第三方组件声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。Xsend 是独立实现，灵感来自 LocalSend，但与 LocalSend 项目没有关联，也不使用其名称、图标或协议。
