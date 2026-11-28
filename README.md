# ShutterAlly

ShutterAlly（照应相机）是一款 Android 相机，适合给朋友拍照时使用。你可以自己控制曝光、焦距和色调，也可以让 AI 根据取景画面给出构图、光线、姿势和表情建议。

## 功能

- **拍照**　拍照、专业、人像和夜景模式。支持点按对焦、滑动调整曝光、双指缩放、弧形变焦刻度、定时和音量键快门。
- **专业控制**　按镜头能力提供 ISO、快门、白平衡、手动对焦、直方图、水平仪和 JPEG 品质设置。HDR、夜景和人像虚化视设备是否提供对应的厂商扩展而定。
- **AI 指导与调参**　轻点 AI 分析当前画面，长按打开取景器内的输入栏。可以先看建议再应用，也可以直接指定变焦倍率或曝光补偿。支持撤销最近一次 AI 调整。
- **拍后编辑**　支持裁切、调色、预设样式、贴纸、文字水印、原片对比和另存。配置图片模型后可使用 AI 修图。

普通拍照、专业控制和明确数值的调参命令无需连接模型。不同设备开放的镜头和专业能力可能不同。当前版本为 `0.6.10-dev`，红米 Note 12 Turbo 的实际画质和性能仍待真机验证。

## 构建与运行

需要 **JDK 17 或更高版本**、**Android SDK Platform 36**。运行设备需要 **Android 10（API 29）或更高版本**。可用 Android Studio 打开项目，也可以使用自带的 Gradle Wrapper。

```sh
git clone https://github.com/Shimmer66/ShutterAlly.git
cd ShutterAlly
./gradlew :android-app:assembleDebug
```

若 Gradle 找不到 Android SDK，在项目根目录创建 `local.properties` 并设置 `sdk.dir` 为本机的 SDK 路径。Windows 上使用 `.\gradlew.bat`。

调试 APK 位于 `android-app/build/outputs/apk/debug/android-app-debug.apk`。连接已开启 USB 调试的 Android 设备，或启动模拟器后，可以直接安装。

```sh
./gradlew :android-app:installDebug
```

## 配置 AI

1. 打开相机，长按 **AI** 图标，再点 **更多 → 模型连接**。
2. 为摄影分析填写 API 基础地址、API Key 和支持图像输入的模型名称。基础地址以服务商提供的 API 根路径为准，例如 `https://api.openai.com/v1`。应用会自行拼接 `/responses`，并使用结构化输出。
3. 如需 AI 修图，启用图片模型。可以复用摄影分析的连接，也可以填写独立地址和密钥。服务端需要支持 `/images/edits`。

模型凭据由用户填写并在设备上加密保存。启用摄影分析时，应用会向你配置的服务发送取景图和拍摄要求。发送 AI 修图请求时会上传所选照片。公网连接建议使用 HTTPS。

## 测试

```sh
# JVM 模块和 Android 单元测试
./gradlew :core:test :jvm-adapters:test :demo:test :android-app:testDebugUnitTest

# 连接设备或启动模拟器后运行 Android 交互测试
./gradlew :android-app:connectedDebugAndroidTest

# 仅运行 JVM 模块，无需 Android SDK
./gradlew -Psdkless=true test
```

| 目录 | 用途 |
| --- | --- |
| [android-app](android-app) | Android 取景、拍照、相册、专业控制及 AI 界面 |
| [core](core) | 拍摄策略、摄影指导协议和本地图像处理 |
| [jvm-adapters](jvm-adapters) | JVM 文件、媒体与图像适配 |
| [demo](demo) | 命令行演示和开发回放 |
| [docs](docs) | 设计、架构与历史验证记录 |

## 许可证

ShutterAlly 采用 [MIT 许可证](LICENSE)。第三方依赖适用各自的许可证。
