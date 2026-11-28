# 09 SDK-free 核心实现与运行

实施日期：2026-11-04｜修复日期：2026-11-05｜代码版本：0.1.1｜设计基线：v0.3。
2026-11-06 已增补 0.2.0 摆姿表情核心与离线模型适配器，当前运行与验证见 [12](12-coaching-implementation.md)；本文保留 0.1.1 的实施记录。
本轮遵循“先不使用 Android SDK”：只使用 Kotlin/JVM、JDK 和 Gradle，没有 Android 插件、android.jar、相机权限或 APK 构建。

## 1. 已实现的可运行部分

| 模块 | 具体实现 | Android 后续接入边界 |
|---|---|---|
| [core](../core/src/main/kotlin/dev/aicamera/core) | SubmitFence／取消与在途结果、令牌到期、组与额度、独立大图所有权、构图时效与稳定、逻辑导出族、删除／发布协调、重存能力、事件契约校验 | 使用平台无关的模型和端口，不在此层引入 Android View／CameraX |
| [jvm-adapters](../jvm-adapters/src/main/kotlin/dev/aicamera/jvm) | 原片逐张日志与孤立文件认领、带 checksum 的原子 JSON 状态、进程写锁、文件相册、CPU 暖色／中性参考效果、EXIF 1～8 方向处理 | java.awt／ImageIO 仅用于桌面参考，Android 需独立图像／存储适配器 |
| [demo](../demo/src/main/kotlin/dev/aicamera/demo/Main.kt) | 模拟捕获或导入 JPEG、落盘、渲染、去重保存、受控进程中断及恢复、按契约记录事件 | 默认生成合成 JPEG，没有真实摄像头和人脸／姿态模型 |

文件相册位于工作目录 library/pictures，不是 Android MediaStore，也不是 macOS 照片 App。
GuidanceEngine 消费调用方提供的框和质量观测；输入模型结果、相机时钟映射及置信度校准还没有接入。它的测试证明规则行为，不证明识别人脸或拍摄效果。
同一 StateStore 必须由一个 MediaCoordinator 实例负责协调；线程共享此实例。文件适配器还使用进程锁防止多个写进程。

## 2. 构建与运行

需要 JDK 17+；本机实际使用 Amazon Corretto 18.0.2，输出目标 JVM 17。Gradle Wrapper 自带启动脚本，首次联网下载 Gradle／Kotlin／依赖，无需安装系统 Gradle 或 Android SDK。

从项目根目录运行：

    ./gradlew -Psdkless=true test
    ./gradlew -Psdkless=true :demo:run --args="simulate --workspace work/my-first-demo"

原目录已经存在时，simulate 会拒绝覆盖；查看／恢复用：

    ./gradlew -Psdkless=true :demo:run --args="recover --workspace work/my-first-demo"

导入自己的 JPEG：

    ./gradlew -Psdkless=true :demo:run --args="simulate --workspace work/my-photo --input /absolute/path/photo.jpg"

参考适配器上限：压缩输入 64MiB、解码 20MP。保存原始 JPEG，生成暖色参考成片；未通过基本容器检查的字节被保留／隔离，不发布。完整解码失败与渲染／存储失败分别记录。

生成不依赖 Gradle 启动的分发包：

    ./gradlew -Psdkless=true :demo:installDist :demo:distZip
    demo/build/install/demo/bin/demo simulate --workspace work/installed-demo

Windows 可使用 gradlew.bat 和分发包的 bin/demo.bat；本轮实际验证平台为 macOS，未验证 Windows 文件系统原子行为。

## 3. 可复现验证

    python3 scripts/verify-sdkless.py

脚本会构建、运行 JUnit，并为每个场景建立全新目录。若刚构建过，可用 --skip-build。详细结果写入 work/implementation-verification.json。

真实子进程故障演示（只终止 demo 子 JVM）：

    ./gradlew -Psdkless=true :demo:installDist
    demo/build/install/demo/bin/demo simulate --workspace work/crash-publish --crash-after-publish

第二条命令故意以 73 退出，随后运行：

    demo/build/install/demo/bin/demo recover --workspace work/crash-publish

--crash-after-bytes 对应原片字节已写入、清单尚未回写，故意以 72 退出。恢复不会重新调用相机；会认领文件并继续处理。
独立 JVM 中断与文件库恢复是真实执行，Android provider／系统进程及设备故障行为仍未验证。

## 4. 本轮实际结果

- 自动测试：70 项，0 失败、0 跳过；其中 10 项为 0.1.1 新增回归测试，修复前均失败。
- 正常流程：合成 JPEG → 原片持久 → 暖色处理 → 文件相册，一张成片；重复保存不增副本，已初始化目录不能被 simulate 覆盖。
- 原片后中断：子进程实际退出 72，重启后认领原片并产生一份成片。
- 发布后中断：子进程实际退出 73，重启后认领已发布结果，不生成第二份。
- 无效 JPEG：字节保留／隔离，文件相册无新成片；recover 报 NEEDS_ATTENTION 并退出 2，不伪装为恢复成功。
- 原片变化：已知指纹不被重写；即使替换文件仍为有效 JPEG，也标记 QUARANTINED，recover 报 NEEDS_ATTENTION 并退出 2。重复恢复保持原指纹、变更后的字节和既有相册成片；文件暂时缺失也不清除已知指纹。
- 旧版遗留冲突：若清单指纹与已有资产记录不同，恢复不继续渲染或发布；report.json 的 fingerprintConflicts 列出 captureId，状态为 NEEDS_ATTENTION。保持两份记录和文件供人工确认，不能判断哪份真实时不擅自修正。
- 自动拍摄屏障独立限制来源年龄小于 250ms，拒绝超过 250ms 的令牌有效期；两次提交校验均执行。照片 ID 与请求 ID 分别防重放，设备返回不确定结果也保留已消费身份。
- 新派生图保存至 <project>/<asset>/renders/<revision>.jpg，配方修订 original 可以正常渲染。已有 0.1.0 工作目录中的旧平铺路径仍通过原 PayloadRef 读取，无需迁移。
- 并发与故障自动测试覆盖：删除先赢、发布先赢、未知结果不假报删除成功、未决发布与缺失确认、第二写进程／实例阻止、原片／清单损坏、旧状态、重复组取消、资源计数、配方冻结、四类重存及 EXIF 映射。

以上是 JVM 单元／组件／文件适配器结果，不是 30 FPS、250ms、功耗或成像质量的真机成绩。测试报告位于 core/build/reports/tests/test 和 jvm-adapters/build/reports/tests/test。

## 5. 对既有验收的覆盖

| 设计用例 | 当前证据 | 尚缺 |
|---|---|---|
| TC-14／26 | CaptureCoordinator 和契约边界测试 | CameraX 请求与实际曝光回调 |
| TC-15／27 | GroupCoordinator／CapacityLedger 单元测试 | App 会话组合、组状态持久化／重建 |
| TC-17／29 | 文件适配器故障注入、实际 JVM 强退恢复、删除并发 | Android MediaStore URI／条件删除与系统生命周期 |
| TC-20 | GuidanceEngine 时效、版本失效、连续稳定 | 实时模型、坐标显示与传感器时钟 |
| TC-28 | 逻辑 key、重复保存、明确重存 generation | Room 唯一约束及 Android provider 并发 |
| TC-30 | 原片字节／完整解码分离、单个 CPU 图像工作槽 | GPU／ISP 争用与真实内存峰值 |
| TC-31 | 正式字典、108 条文档样例以及 CLI 事件验证 | 完整 App 事件生产端与真实研究标签 |
| TC-32 | 文件来源、不可解码、旧配方不可执行的重存分支 | Android 缓存回收、系统相册与 UI |

GroupCoordinator 目前保留运行时组状态；逐张 CaptureManifest 可以恢复原片，完整组会话持久化／重建还未实现，recover 不自动发布 GROUP 记录。
当前文件状态是原子 JSON 参考实现，不是生产数据库，也不承诺任意断电／磁盘损坏恢复。发现不可读取或 checksum 不符时拒绝重置数据。

## 6. 下一阶段

可继续在不使用 SDK 的条件下补齐组持久化、相片质量接口、事件聚合和更多故障场景。Android Compose／CameraX、MediaPipe 模型、GPU 渲染、Room 和设备能力探测仍未接入；G1a 的真实设备部分尚不满足，G0／G1a／G1b／G2／G3 不能标通过。

## 7. 工具版本依据

固定 Gradle 8.14.3、Kotlin 2.2.21、kotlinx.serialization 1.9.0、JUnit 5.12.2。选择为当前 JDK／JVM 原型的兼容组合，不声称是最新版本。
Gradle Wrapper 与发行包 SHA-256 已按官方文件校验并固定。[Kotlin／Gradle 兼容表](https://kotlinlang.org/docs/gradle-configure-project.html)、[Gradle 兼容性](https://docs.gradle.org/8.14.3/userguide/compatibility.html)、[serialization 1.9.0](https://github.com/Kotlin/kotlinx.serialization/releases/tag/v1.9.0)、[JUnit 指南](https://docs.junit.org/5.12.2/user-guide/index.html)。
