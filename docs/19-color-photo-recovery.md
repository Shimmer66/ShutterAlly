# 调色、原片保护与保存恢复

后续原生控制与最新验收状态见 [20](20-daily-camera-controls.md)。

2026-11-07｜开发版本 0.4.1-dev。承接文档 17 的首版范围；用户 API 仍由用户在 App 内自行填写，不内置账户、地址或模型。

## 已实现

### 同一配方的取景和成片

`PhotoColor` 定义风格色温、色调、对比度、饱和度、高光和阴影；`PhotoColorKernel.VERSION=1` 固定其数学语义。取景通过 CameraX `SurfaceProcessor` 在专用 GL 线程上使用 GLES2 渲染；成片以同一运算顺序处理 sRGB 像素。GPU 每帧不创建 Bitmap、不读回到 CPU。

CameraX 的 `SurfaceOutput.updateTransformMatrix` 负责取景旋转、裁切和镜像，色彩着色器只修改颜色。拍照时冻结配方；后续改动不会改变这张照片的处理方式。原色路径直接复制原 JPEG，避免无意义的解码重编码。

调色面板默认收起，提供原色、暖色、柔和及六项独立控制；预设和滑块保持同步。预设目前只验证数学输出与处理链路，真实人像观感仍需试拍。色温是创作调色量，不声称控制传感器开尔文白平衡。

云端能力现在报告 `supportsColor=true`，色彩建议与变焦、曝光一样受到用户手动锁定和参数修订限制。自动调参默认关闭；启用后色彩每次最多变化 0.15。控制面板打开时暂停新的云端分析和自动调参。

### 原片和编辑

相机先保存 JPEG 到 App 私有目录，经完整性校验、文件同步和原子重命名后成为 `original.jpg`。调色与编辑不会覆盖它。查看照片时可按住比较原片、拖动裁切框、旋转、重新调色和另存；每次另存从原片重新处理，避免连续压缩旧成片。另存生成独立的相册条目，并保留对应原片副本。

ImageDecoder 在软件模式解码，并统一到 SDR/sRGB。已有方向信息由解码器归一化；处理后的 JPEG 写正常方向。处理保留拍摄时间、相机与常用曝光 EXIF，裁切旋转后更新尺寸。

### 保存中断恢复

`PhotoRepository` 为应用级单例，原片和发布任务独立于 Activity 存活。一次只允许一个大图任务；重建界面时读取全局忙状态，不能绕过它重复提交。

持久状态依次为：

```
PREPARED → ORIGINAL_READY → RENDERED → PUBLISHING → PUBLISHED
                     截断／缺失的捕获 → CAPTURE_FAILED
```

状态文件使用 AtomicFile，并显式同步文件和目录。成片先写到私有临时文件，完成后重命名；相册使用 `IS_PENDING`，完整写入并同步后才发布。每个任务有 UUID 对应的确定文件名，恢复时查找已插入的同名自有相册条目，防止插入与记录 URI 之间中断导致重复照片。

恢复不会覆盖已公开且内容改变的照片；发现冲突时保留原片并报告保存未完成。内存不足或处理异常会释放任务槽，保留已有原片，允许后续重试。原片保留在 App 私有空间；卸载 App 会遵循 Android 的应用数据清理规则。

## 实际验证

| 验证 | 结果与范围 |
|---|---|
| JVM 回归 | 133 项通过：86 core、43 jvm-adapters、4 demo |
| Android 自动测试 | Android 16 arm64 模拟器 11 项通过，无失败、无跳过；独立进程恢复夹具由专门脚本运行 |
| GPU／CPU 色彩对照 | 7 种配方 × 256 色 × 3 通道，最大允许差值 2/255；实际测试通过 |
| JPEG 方向 | 八种 EXIF 方向均按预期归一化；处理输出为正常方向；裁切旋转尺寸验证通过 |
| 编辑另存 | 使用真实 Android 存储和相册；生成不同 URI，原片与复制的原片字节均未变化 |
| 进程恢复 | 10 种持久状态夹具，实际强制停止／重启应用进程两轮；完整图各有一个非 pending 相册条目，截断捕获没有被发布 |
| 构建与 Lint | 调试 APK 和测试 APK 构建成功；Lint 无错误，仍有固定方向等警告 |

恢复夹具使用明确的合成 JPEG，覆盖捕获文件已完整但尚未回调、带尾部附加数据的完整 JPEG、原片已保留、成片已生成、已插入 pending 行但 URI 未写回、相册写入一半、已公开但日志未完成、已完成、捕获截断、残留渲染临时文件。它证明这些 Android 存储检查点的恢复行为；没有将其算作红米真机、相机中途断电或真实 AI 效果证据。

复现命令：

```
./gradlew -Psdkless=true test
ANDROID_SERIAL=emulator-5580 ./gradlew :android-app:connectedDebugAndroidTest :android-app:lintDebug -Pandroid.testInstrumentationRunnerArguments.notClass=dev.aicamera.app.PhotoRecoveryProcessTest
python3 scripts/verify-android-recovery.py --serial emulator-5580
```

恢复脚本只接受专用模拟器，不会向实体手机注入合成照片夹具。结果在 `work/android-build/process-recovery-report.json`。

## 尚未完成的原目标

- 红米 Note 12 Turbo 仍未连接；其公开镜头、分辨率组合、锁定、实际参数变化、预览帧率与成片速度均未验收。
- 用户尚未在被测试设备上配置真实 API；云端判断质量、实际模型用量、端到端延迟、真实新图复核和调参效果仍未验证。
- 倒计时、音量键快门、横竖屏、画幅和分辨率选择、设备可用的 AE/AF/AWB 锁定仍待补齐。
- 取景采样稳定性、细微表情变化的自动复核调度、完整耗时与资源记录仍需完善；不能以图像差分替代云端人物判断。
- 12–16MP 手机内存峰值、10 分钟连续使用与热状态、系统相机对照和伙伴试拍仍待完成；不将模拟器耗时算作手机性能结论。

官方接口依据：[CameraX SurfaceProcessor](https://developer.android.com/reference/androidx/camera/core/SurfaceProcessor)、[SurfaceOutput 变换](https://developer.android.com/reference/androidx/camera/core/SurfaceOutput#updateTransformMatrix(float[],float[]))、[MediaStore pending 发布](https://developer.android.com/training/data-storage/shared/media#pending)。
