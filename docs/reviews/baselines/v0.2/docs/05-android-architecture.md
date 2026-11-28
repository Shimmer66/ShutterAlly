# 05 Android 技术架构

版本：v0.2｜修订日期：2026-11-02｜状态：修订后的实现规格，未建立工程或完成验证。
主责：Android 技术。关联：[PRD](02-prd.md)、[契约](04-imaging-algorithm-spec.md#capture-context)、[性能](06-performance-device-plan.md)、[验收](07-validation-plan.md)。

## 1. 选型与模块

建议 Kotlin＋Compose＋ViewModel／StateFlow＋协程；CameraX 接入相机，必要时局部 Camera2 互操作；MediaPipe 处理现成视觉任务；OpenGL ES 渲染；Room／DataStore／私有文件／MediaStore 分别存元数据、设置与照片。构造注入起步，复杂度需要时使用 Hilt；自定义模型／NDK／云服务按需求增加。

依赖版本和 compileSdk／targetSdk 在初始化时核对并锁定，最低 API 29 为候选，不假定所有配置均支持。核心拍摄不依赖 Play services。

逻辑边界：feature-camera／review、camera-core、vision-core、capture-policy、render-core、media-data、performance-control。先以包边界实现，不要求一次拆成多个构建模块。
新增 PhotoQualityAnalyzer 和 GroupRanker 属于 vision／policy，但调用真实资产；CaptureCoordinator 是唯一拍摄入口，MediaTaskCoordinator 是唯一媒体任务调度入口。

## 2. 完整数据流

    参考目标（内容修订号） → 构图策略
    Preview → GPU 风格处理 → 显示 Surface
    ImageAnalysis → FrameContext → 受限 Vision → Observation → 引导／Eligibility
    手动请求／Eligibility → CaptureCoordinator → 快照配方＋请求持久日志 → 相机
    实际照片 → 原片持久化
               ├→ PhotoQualityAnalyzer → GroupRanker → 候选选择
               └→ RenderJob → 按 02 保存策略 → ExportJob → MediaStore
    所有阶段 → 时间线与资源统计 → PerformanceController

绑定 Preview／ImageAnalysis／ImageCapture，共享 ViewPort／裁切约定并逐路检查实际变换与尺寸。预览可用 SurfaceProcessor；照片先保存未加风格 JPEG，再离屏处理，不能假定一个处理器覆盖全部输出。重复解码／编码的画质与成本须 G1a 验证。

所有 ID、时钟及修订号以 04 为准。相机／目标／显示／自动开关变化必须使旧结果不可消费；frameId 在同 cameraSessionId 内唯一且单调。referenceRevision 在无参考时也由切换事件明确更新，不拿 schemaVersion 当内容版本。

## 3. 线程与资源

| 执行域 | 工作 | 上限／所有权 |
|---|---|---|
| 主线程 | 输入、轻量状态、Compose | 不转换像素或执行 IO／推理 |
| 相机控制 | 绑定／解绑、快门仲裁 | API 要求的主线程调用仍在主线程，逻辑请求串行 |
| 分析与推理 | 预处理／模型 | 一项在途＋一项最新待处理；不同任务按模式调度 |
| 预览 GL | shader／显示 | 高优先级短任务；图形对象在所属上下文释放 |
| 大图工作槽 | 照片质量 ROI、全图渲染／编码 | 全进程同一张大图，不为质量和渲染各建一份并发 |
| 文件／数据库 | 日志、原片、导出 | 原片提交优先，工作有容量，任务可恢复 |

ImageProxy 是借用资源，最终 close 由明确 owner 执行，不关闭其底层 Media.Image。异步模型必须使用仍有效的输入；优先拷贝到池化自有缩小／ROI 缓冲后释放相机缓冲。一次 release；待处理被替换时及时归还。
detectAsync 返回不代表已消费输入。TaskAdapter 自行防止重复在途并为接受／拒绝／回调／异常定义 lease 路径；不能依赖每个投递都必然回调。watchdog 使结果失效，但不能在 native 仍使用时释放内存；须等待安全完成或关闭任务确认释放。
模型初始化和调用遵守所选 delegate 的线程／上下文约束；固定执行器，不能任意跳协程线程。上下文销毁后结果失效，资源清理等待所属线程确认。

总媒体工作槽最多 3 个：一项大图活动＋至多两项已落盘待处理；原片捕获也需预留槽位和存储。三张组接受时一次预留所需 3 槽，资源不够立即反馈，不隐形排队。工作完成释放槽；待用户选片项目仅占磁盘，不长期占处理槽。
单张在持久原片可读后立即进入渲染／导出，不等待非必要的质量分析；组拍先生成质量和小预览，选择后再受限执行全图渲染。质量失败不阻止单张保存。

<a id="state-machine"></a>
## 4. 正交状态与转换

CameraState：NO_PERMISSION／OPENING／READY／SUBMITTED／ERROR／PAUSED。
AssistState：OFF／LOADING／MISSING／AMBIGUOUS／GUIDING／ALIGNED／STALE／LIMITED。
AutoCaptureState：DISABLED／ARMED／TRACKING／COUNTDOWN／SUBMITTED／COOLDOWN／SUSPENDED。
MediaQueueState：任务集合，含等待／处理／待选／导出／失败，不与 READY 互斥。

| 事件 | 守卫 | 动作／新状态 | 取消及反馈 |
|---|---|---|---|
| 开启自动 | READY、该配置已开放、所需模型可用 | armGeneration 递增，ARMED；30 秒计时 | 不自动启用倒计时 |
| 连续有效观测 | 上下文相同、未过期、间隔合格 | TRACKING 累计 500ms；满足后可提交／进入 COUNTDOWN | 缺帧／失效立即清保持，不沿用旧 500ms |
| 用户倒计时 | 用户已选择 3 秒，仍在原 30 秒期限 | COUNTDOWN；结束前重验令牌 | 条件失效回 ARMED，原期限不延长 |
| 30 秒到期 | 首次曝光请求尚未提交 | DISABLED，撤销令牌／倒计时 | 显示超时，可手动拍 |
| 手动按下 | 无已提交曝光、容量够 | 取消待提交自动，手动优先，固定资产／配方 | 自动请求持久日志标取消 |
| 请求提交 | 上下文／令牌／容量最终重验通过 | 原子消费 requestId，Camera SUBMITTED | 无重复提交；此后取消不能撤回曝光 |
| 拍摄完成 | 原片可提交 | 落盘并推进媒体任务；Camera READY | 自动单张结束 arm，COOLDOWN 2 秒后 DISABLED |
| 组下一张 | 张数未满且组未取消；自动组另需新鲜令牌 | 逐张串行；组配方不变，自动每张重新检查 | 条件失效／超时／失败停止剩余，保留部分结果 |
| 取消／手动抢拍 | 自动尚未提交 | armGeneration 递增；清保持／倒计时／待提交 | 自动 SUSPENDED／DISABLED；不启动后续组张 |
| 取消时已有提交 | 已在相机中 | 停止剩余组张；结果仍落盘 | 不承诺撤回本张；完成后不自动重开 |
| 切镜头／目标／旋转 | 任意辅助状态 | 修订号递增，旧结果清除，自动 DISABLED | 用户重开；手动在相机 READY 后恢复 |
| 后台／锁屏／权限丢失 | 任意 | 取消未提交自动，停止采集；日志持久化 | 已拍任务下次前台恢复，不默认重新 arm |
| LIMITED／热暂停 | 自动活动 | 撤销令牌，SUSPENDED；严重状态暂停相机 | 恢复只恢复可用能力，需用户重新 arm |
| 队列／空间不足 | 请求前 | 拒绝本次请求并给出原因 | 不偷偷丢请求或自动补拍 |

候选硬超时：单次相机提交 5 秒无终态则停止后续请求、关闭／恢复会话；任务标为结果未知，晚到文件按 captureId 认领，不直接重拍。质量任务 2 秒／张、渲染 5 秒／张超时使界面退出等待并隔离输出；先安全停止／释放旧 worker，才允许重试，禁止超时后旧写入覆盖新任务。
时间为原型起点，G1a 记录实际情况。自动 30 秒只限制首个提交前等待，提交后不因该计时删除结果。

每个非法转换返回确定错误，不让 UI 自建快门入口。手动在 COOLDOWN 可正常使用；组剩余张不会和新手动请求同时提交。

<a id="recovery"></a>
## 5. 持久日志、资产与进程恢复协议

实体：
- Task／Attempt／Group：任务、尝试和最多 3 张的关系。
- CaptureJob：requestId、captureId、assetId、组序号、上下文、配方、状态及删除标记。
- OriginalAsset：相对路径、尺寸、哈希、EXIF 允许字段、持久状态。
- PhotoQualityObservation／RankResult：按 assetId／groupId 关联，可独立重算。
- RenderJob／RenderedAsset：配方修订、输出版本、租约与状态。
- ExportJob：exportId、assetId、配方修订、目标文件名／路径、预期尺寸／哈希、URI、状态。

先持久 CaptureJob 和私有 <captureId>/request.json，再提交相机。写 original.tmp，完整解码校验及文件 flush／关闭后原子改名 original.jpg，提交清单；再更新数据库。工程验证同步与原子语义，数据库和文件系统不假装是共同事务。
本版恢复保证针对进程中断后的可认领文件与幂等任务；不承诺曝光尚未写入时不丢失，也不承诺所有断电／硬件损坏。仅在 ORIGINAL_DURABLE 才显示原片已保存。

| 中断点／证据 | 恢复动作 | 禁止行为 |
|---|---|---|
| 有请求日志，无照片，尚未提交／结果未知 | 恢复为取消／失败或待认领，提示未保存 | 不自动重新曝光 |
| original.tmp 不完整 | 隔离并记录错误，保留可诊断任务信息 | 不标原片成功 |
| original.tmp 完整但未改名 | 按清单验证并提交为原片 | 不当垃圾直接清理 |
| original.jpg 完整，数据库缺记录 | 按 request.json／captureId 认领，修复数据库 | 不清理有效孤立原片 |
| 有效照片无可验证清单 | 隔离成“待认领照片”，供用户恢复／删除 | 不猜配方或自动导出 |
| 原片已提交，质量／渲染未完成 | 按任务幂等重算，单张按保存策略导出；组待选 | 不借预览质量分数补齐 |
| 只有部分组张成功 | 显示部分组，保留原片，停止未提交张 | 不把取消组自动补齐 |
| 项目已有删除标记 | 终止后续任务，等待活动 lease 释放，再清私有资产 | 不让晚回调启动新导出 |

MediaStore 使用单一 export worker 和应用互斥。创建相册项前持久 ExportIntent，包含稳定 exportId、文件名 AC_<exportId>.jpg、相册相对路径及预期输出指纹；重试同一个 exportId，不为一次重试生成新 ID。

| 导出中断点 | 恢复／幂等判定 |
|---|---|
| 有 Intent，无 URI | 查询本应用在指定路径的确切文件名；验证唯一候选，不存在才创建 |
| 插入成功但 URI 未登记 | 用上述关联认领，记录 URI；多个候选进入冲突恢复，不盲目再插入 |
| IS_PENDING=1，写入未完成 | 保留有效私有原片；重写同一项或清理不完整项后重试，任务仍同 ID |
| 写完整、尚未发布 | 验证尺寸／指纹后设置 IS_PENDING=0，再登记 COMMITTED |
| 已发布、数据库仍未提交 | 验证并登记，不能再复制一份 |
| 已 COMMITTED 的 URI 后续缺失 | 标 EXTERNALLY_MISSING，需用户明确重新保存并创建新的导出意图 |
| 无法可靠确认或指纹冲突 | 显示恢复选择，保留原片；不覆盖、不重复创建 |

IS_PENDING 只控制可见性，不是唯一键。文件名也不是系统唯一约束；单 writer、日志、指纹和冲突分支共同保证应用行为。异步写入均检查项目删除标记和任务 lease，避免失效任务发布。

## 6. 资产与版本生命周期

遵循 [02 资产规则](02-prd.md#asset-lifecycle)：原片持久目录、参考复制／持久权限、缓存上限、保留设置、相册缺失不自动重建。
StyleAsset 引用 styleVersion／哈希／rendererVersion；仍被项目引用的可重现资产不能自动淘汰。无法执行旧版时保留既有成片并显式迁移另存。相册输出归一化方向、sRGB 与允许 EXIF；禁止盲拷参考元数据。
删除项目采用 tombstone，取消新任务，活动资源安全退出后再清文件／DB；已发布相册文件保留。私有照片、参考、研究标注及含路径记录从应用可控的备份规则中排除，并在目标设备验证；已导出相册项的外部备份由用户系统设置管理，不等同 App 上传。

<a id="event-schema"></a>
## 7. 事件与指标数据

公共字段：eventVersion、eventName、taskId、attemptId、cameraSessionId、captureId／assetId／groupId／exportId（按适用可空）、armGeneration、单调时间、模式、配置能力 ID、resultCode、durationNs／clockValidity。关联均为本地随机 ID，无稳定用户标识。

事件覆盖 task_started／ended（成功、退出、异常、超时）、reference_started／confirmed、handoff_started／ended（研究人工按钮）、arm_started／ended、capture_accepted／submitted／exposed（仅可观测时）／original_durable／failed、quality_completed／unknown、render_started／completed、selection_confirmed、export_committed／failed、performance_tier_changed。
默认诊断仅导出性能及结果码，不含随机项目关联链、图像、路径或关键点；研究明确同意后可单独导出指标事件及人工标签关联表，必须展示字段与范围。

M→数据源以 02 为准。研究标签包含 taskId／assetId 或 windowId，不是默认事件自动产生。没有标签就不能声称计算满意度或真值漏拍。事件环形容量、诊断与研究保留时间在实现时配置并受删除操作管理。

## 8. 生命周期与依据

前台先基本预览，再异步预热模型；就绪之前不能展示辅助可用。后台停止相机与模型，已有文件任务记录恢复点，下次前台再处理；无需为首版建立常驻后台服务。
相机时间源到应用单调时间的映射必须可验证；未知时测应用段耗时，禁止把它称为端到端曝光延迟；不开放依赖精确年龄的自动功能。

参考：[CameraX 架构](https://developer.android.com/media/camera/camerax/architecture)、[分析与资源](https://developer.android.com/media/camera/camerax/analyze)、[效果接口](https://developer.android.com/reference/androidx/camera/core/CameraEffect)、[变换](https://developer.android.com/media/camera/camerax/transform-output)、[媒体存储](https://developer.android.com/training/data-storage/shared/media)。
当前无实现或测试证据；具体方法、队列、时钟、恢复和取消语义均需 07 验证。
