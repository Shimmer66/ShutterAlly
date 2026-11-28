# 05 Android 技术架构

版本：v0.1｜日期：2026-11-01｜状态：建议架构，未建立可运行工程｜主责：Android 技术负责人。
关联：[PRD](02-prd.md)、[算法](04-imaging-algorithm-spec.md)、[性能](06-performance-device-plan.md)、[决策记录](08-delivery-decisions.md)。

## 1. 技术选型与边界

| 层次 | 建议 | 约束 |
|---|---|---|
| 应用与 UI | Kotlin、Compose、ViewModel、StateFlow、协程 | UI 不传照片像素，不对每帧更新整页状态 |
| 相机 | CameraX，必要时局部 Camera2 互操作 | 先检测能力和流组合；不默认使用厂商扩展 |
| 检测 | MediaPipe Tasks | 按模式启用任务，CPU／GPU 通过基准选择 |
| 渲染 | OpenGL ES＋CameraX 效果接入／离屏渲染 | 预览与成片复用配方；GPU 队列独立管理 |
| 存储 | 私有文件、Room、DataStore、MediaStore | 大图不存数据库；导出与私有原片生命周期分开 |
| 组件装配 | 构造注入，规模需要时使用 Hilt | 生命周期显式，避免相机／模型错误常驻 |
| 后续扩展 | LiteRT、NDK、后端任务服务 | 仅在明确需求与测量结果支持时引入 |

具体依赖版本、compileSdk／targetSdk 在工程初始化时核对官方稳定版本及发布渠道要求，锁定版本并记录。最低版本候选 API 29，不能据此假定每项功能均受支持。不依赖 Google Play services 的存在作为核心拍摄前提。

## 2. 模块与职责

    app / feature-camera       组合界面、事件、权限入口
    feature-review             候选、详情、重新渲染、导出
    camera-core                CameraX 生命周期、能力、快门仲裁
    vision-core                预处理、任务调度、观测与拒绝原因
    capture-policy             参考匹配、稳定判断、自动状态机
    render-core                风格配方、GPU 资源、离屏输出
    media-data                 原片、项目、配方、任务与 MediaStore
    performance-control        采样频率、预算、降级、有限诊断

这是逻辑模块划分，首版可先用单工程包边界实现，性能／复用需要时再拆 Gradle 模块。capture-policy 尽量保持纯 Kotlin，便于离线规则验证。

## 3. 数据流与相机绑定

同一 CameraSession 绑定 Preview、ImageAnalysis、ImageCapture。共享 ViewPort／裁切约定，仍需逐路应用元数据变换并验证映射；效果链路改变后重新检查。

    Preview → CameraEffect / SurfaceProcessor → 显示 Surface
    ImageAnalysis → 抽帧／缩小 → Vision → Policy → 轻量 UI 状态
                                             → CaptureCoordinator
    CaptureCoordinator → ImageCapture → 私有原片 → 离屏渲染 → 导出

分析输入优先采用未加风格的帧，减少滤镜对模型的影响。具体 CameraX 配置及相机是否支持所需流组合，需要 G1 原型验证，分辨率按实际返回值处理。

预览 SurfaceProcessor 与照片 ImageProcessor／后处理的目标支持并不完全相同，不能假定一个处理器自动覆盖所有输出。首版优先“未加风格 JPEG 先落盘＋独立照片渲染”，保存原片且降低效果链路耦合。代价是照片解码与再次编码，要测画质、内存和耗时。若改用直接图像处理器，必须重新验证原片保留与失败恢复。

## 4. 线程与任务调度

| 执行域 | 职责 | 限制 |
|---|---|---|
| 主线程 | 输入、轻量状态、Compose | 不做像素转换、推理、大图解码或磁盘写入 |
| 相机调度域 | 绑定／解绑、串行拍摄控制 | 遵守 CameraX API 线程要求，结果返回主状态层 |
| 分析执行器 | 节流、预处理、投递推理 | 一项进行中＋至多一项待处理，消费最新帧 |
| 推理执行域 | 模型初始化与推理 | GPU delegate 的线程／上下文约束按所选版本验证；不在任意协程线程间迁移 |
| 预览 GL 域 | 纹理处理、shader、显示 | 与照片导出分优先级，避免长任务占满 |
| 照片工作域 | 解码、离屏处理、编码与 IO | 同时一张大图；队列上限由 06 定义 |

StateFlow 只传播拍摄状态、提示和少量坐标；高频图像使用有容量限制的管道。异步回调必须带 sessionId／frameId，不能只依赖完成顺序。

## 5. 图像与资源所有权

- CameraX ImageProxy 为借用资源。处理器负责最终 close，不能直接关闭其底层 Media.Image。
- 如异步模型使用图像内存，须保证完成前资源仍有效；另一方案是拷贝到池化的、自有缩小缓冲区后关闭 ImageProxy。
- 不得在 detectAsync 返回时假定异步模型已经使用完输入；遵循具体任务 API 的所有权要求。
- 待处理帧被替换、异常或会话取消时，归还相应资源。只对确实拥有的资源释放一次。
- GPU 纹理和 EGL 资源在所属执行域释放；Surface 销毁、切镜头和进后台清理待回调。
- 先实现正确的有限拷贝路径，再用测量决定是否引入更复杂的零拷贝优化。

不同时间源不直接相减。记录传感器时钟来源和应用单调时钟；映射可验证时计算真实帧年龄，无法映射则标记未知，关闭依赖严格时效的自动触发。

## 6. 关键接口草案

| 接口 | 输入／输出 | 约束 |
|---|---|---|
| CameraSession | start(config)、stop()、capabilities | 单会话、受前台生命周期控制 |
| FrameAnalyzer | FrameEnvelope → SceneObservation | 带来源时间与坐标版本 |
| GuidancePolicy | Observation＋ReferenceTarget → Decision | 无 IO；过期／低置信度输出拒绝原因 |
| CaptureCoordinator | ManualRequest／AutoRequest → CaptureResult | 唯一快门入口，互斥、去重、容量检查 |
| StyleRenderer | OriginalAsset＋RenderRecipe → RenderedAsset | 不改原片，输出可重新生成 |
| MediaRepository | 项目、资产、任务与导出状态 | 文件和数据库一致性可恢复 |
| PerformanceController | 延迟／温度／内存 → tier＋任务配置 | 有滞回，变化记录原因，不频繁重绑流 |

自动状态：DISABLED → ARMED → TRACKING → ELIGIBLE → CAPTURING → COOLDOWN → DISABLED。
过期结果、用户取消、相机切换、进后台、严重热状态均可使本次自动等待失效。手动与自动争用由 CaptureCoordinator 决定先到请求，后续请求返回明确状态，不发起重复曝光。

## 7. 数据与恢复

建议实体：
- Project：目标、创建时间、会话设置、状态。
- OriginalAsset：私有路径、尺寸、EXIF、生成状态。
- RenderRecipe：配方版本、风格与参数快照。
- RenderedAsset：输出路径、关联原片、状态。
- ExportJob：taskId、目标 URI、PENDING／WRITING／COMMITTED／FAILED。
- CaptureMetadata：曝光相关时间、镜头和能力档位；不含身份向量。

流程：写临时原片 → 成功落盘／原子提交 → 登记资产 → 渲染 → 写导出项 → 完成后登记 URI。文件系统和数据库无共同事务，需要启动时对账，清理孤立临时文件并恢复未完成任务。

MediaStore 导出使用目标版本支持的 pending 机制及应用任务 ID 防止重复；必须处理“系统已写成功、数据库未更新”的崩溃窗口。私有任务记录与导出项关联，重试前对账。若无法确认，先呈现恢复选项，不盲目重复写入。

核心原片不放在可随时被系统清除的缓存目录。对不适合云备份的照片、参考图和身份相关记录配置备份排除规则。删除私有项目不默认删除外部相册文件。

## 8. 生命周期与异常

前台可见 → 权限检查 → 相机能力选择 → 先提供基本预览 → 异步预热所需模型 → 就绪后启用辅助。
进入后台停止采集和自动拍摄；保存已捕获的私有原片，长导出可中断并恢复。首版不承诺退后台持续推理或拍摄。

切镜头／重新绑定增加 sessionId；变换变化增加 transformVersion；异步旧结果一律丢弃。模型加载失败不阻止基本拍照。相机被占用、权限撤销和图形上下文丢失分别记录可恢复错误。

## 9. 事件、隐私与后端

本地事件公共字段：eventVersion、eventName、sessionId（随机临时）、monotonicTime、featureMode、deviceTier、resultCode、durationMs（适用时）。不包含照片、位置、文件路径、关键点、参考图内容或永久用户标识。

当前无账号、服务端、自动遥测上传或云端图像处理。未来增加服务时采用 API＋任务队列＋对象存储，另行定义授权、取消、幂等、费用和删除期限；不提前搭建微服务。

## 10. 官方依据与验证状态

资料核对日期：2026-11-01；不锁定其未来版本行为。
- [Android 架构建议](https://developer.android.com/topic/architecture/recommendations)
- [CameraX 架构与流组合](https://developer.android.com/media/camera/camerax/architecture)
- [CameraX 图像分析与资源释放](https://developer.android.com/media/camera/camerax/analyze)
- [CameraEffect 处理器与目标](https://developer.android.com/reference/androidx/camera/core/CameraEffect)
- [CameraX 输出变换](https://developer.android.com/media/camera/camerax/transform-output)
- [MediaStore](https://developer.android.com/training/data-storage/shared/media)

完成标准：G1 原型、能力探测、线程／资源追踪与恢复测试通过，版本和关键架构决策已记录。当前无实现或测试证据。
