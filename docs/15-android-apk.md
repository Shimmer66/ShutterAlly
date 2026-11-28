# 15 Android 原生测试版

日期：2026-11-07｜Android 应用版本：0.3.0（versionCode 1）｜复用核心：0.2.3。

本版是原生 Android APK，使用 CameraX 接入设备相机。安装包为已签名 debug 测试版，未发布应用商店。

本包没有接入 AI，用户已明确其不满足 AI 相机要求；后续以 [16 纯云端重新设计方案](16-cloud-ai-camera-redesign.md) 为准。本文件记录已交付包的实际行为，不代表新的 AI 方案已经实施。

## 可用功能

- 后置相机默认取景；设备支持时可切换前置相机，点按取景区域对焦，选择关闭／自动／开启闪光灯。
- 手动快门，JPEG 质量参数 95，经 CameraX 直接写入 MediaStore 的 `Pictures/AICamera`；不在 UI 线程解码整张照片。支持查看最近保存的照片及异步加载小缩略图。
- 复用三套核心动作模板与面向拍摄者的措辞；“下一步／重看”由用户切换，不代表模型已经判断达标。默认自然表情，微笑需要显式选择。
- 辅助线、动作示范、权限拒绝与设置入口；镜头无闪光灯或只有单镜头时禁用相应按钮。拍摄中禁用重复提交及镜头切换。
- 核心 CaptureCoordinator 负责手动提交与在途状态，CameraX 回调确认保存或失败后释放；界面重建保存动作、表情、指导步骤、镜头和辅助线状态。

取景使用 PreviewView 的 COMPATIBLE 模式，修复本机 Android 16 模拟器上 SurfaceView 裁切越过顶部控件的问题；增加合成屏幕像素测试，检查取景不覆盖工具栏。本轮没有测量手机端帧率或功耗。

## 安装与构建

包名 `dev.aicamera.app`，最低 API 29（Android 10），target／compile SDK 36。APK 包含 arm64-v8a、armeabi-v7a、x86、x86_64，已检查 APK 签名、原生库 ZIP 与四个 64 位原生库 ELF 加载段的 16KiB 对齐。

把 APK 传到 Android 手机上，通过系统安装器安装。开发者也可以针对自己明确选择的设备执行：

    adb -s DEVICE_SERIAL install -r android-app/build/outputs/apk/debug/android-app-debug.apk

构建使用 Gradle 8.14.3、AGP 8.13.2、Kotlin 2.2.21、CameraX 1.5.3、Activity 1.11.0，JDK 17 或以上；本机为 Corretto 18.0.2。依赖固定版本，不要求升级到最新 Android Studio。

使用已有 Android SDK 时，在项目根目录 local.properties 中设置 `sdk.dir=/absolute/android-sdk`，安装平台 36 与 Build Tools 35.0.0。当前 Mac 环境也可以用项目本地安装脚本：

    python3 scripts/setup-android-sdk.py --accept-licenses
    ./gradlew :android-app:assembleDebug :android-app:testDebugUnitTest :android-app:lintDebug

安装脚本固定 Google command-line tools 19.0 归档并校验官方仓库指纹，工具放在 `.tooling/android-sdk`。`--accept-licenses` 表示接受标准 SDK 许可；SDK、缓存、local.properties 和签名私钥不进入源码包。

默认工程包含 Android 模块，Android Studio 可以导入项目根目录。继续进行不需要 Android SDK 的 JVM 开发：

    ./gradlew -Psdkless=true test :demo:installDist
    python3 scripts/verify-coaching.py
    python3 scripts/verify-sdkless.py --skip-build

已有 SDK-free 验证脚本已显式选择 JVM 构建图，其“不使用 SDK”结论只适用于 core／jvm-adapters／demo，不再代表整个仓库。

## 验证记录

- 4 项 Android 引导状态单元测试，覆盖默认不强制微笑、显式表情步骤、动作切换及恢复边界。
- 4 项 Android 16／API 36 arm64 模拟器测试：真实 CameraX 取景和 JPEG 保存、重复点击只有一张已发布照片、界面重建恢复引导与相机、前后镜头切换和点按对焦，以及工具栏不被预览覆盖。取景等待实际 STREAMING 状态。
- 保存测试查询 MediaStore 的 IS_PENDING 为 0，检查文件大小，并解码 JPEG 尺寸与 MIME；模拟器画面是合成场景，不是人物画质实验。
- 单独拒绝相机权限，确认权限入口可见、快门禁用；重新授权可恢复取景。
- Android lint 无 Error／Fatal；保留固定竖屏、备份规则与 KTX 风格建议等 Warning。APK 通过 apksigner 与 zipalign 检查。
- 原有 114 项 JVM 测试、13 个引导场景和 6 个媒体恢复场景通过。Android 引导单元／模拟器测试单独计数。

已连接的专用模拟器上可复现：

    ANDROID_SERIAL=emulator-5580 ./gradlew :android-app:connectedDebugAndroidTest

设备必须提供前后两路相机才能运行镜头切换测试；测试会授予该测试应用相机权限、创建合成照片。请只对明确选择的测试设备运行。本轮没有连接或安装到用户的实体手机。

## 当前边界

手机端尚未接入人体／表情推理、自动快门、JVM 暖色渲染、完整的核心资产／导出持久化恢复与组拍选片。Android 当前直接保存相机 JPEG，使用 CameraX 的存储流程；JVM 故障恢复测试不能替代 Android 进程被杀或 MediaStore 异常的完整验证。

固定竖屏是手机测试版的界面约束，平板、折叠屏与大窗口未完成适配；Android 16 在部分大屏环境会忽略方向锁定。未验证实体手机的曝光质量、姿势自然程度、实际内存峰值、快门延迟或持续发热。Debug 包用于安装试用，不等于生产发布完成。

## 官方实现依据

- [CameraX PreviewView](https://developer.android.com/media/camera/camerax/preview)
- [CameraX 拍照与文件输出](https://developer.android.com/media/camera/camerax/take-photo)
- [AGP 8.13 兼容要求](https://developer.android.com/build/releases/agp-8-13-0-release-notes)
- [CameraX 固定版本记录](https://developer.android.com/jetpack/androidx/releases/camera)
