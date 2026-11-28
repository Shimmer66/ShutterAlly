# 05 Android 技术架构

版本：v0.3｜修订日期：2026-11-02｜状态：已有 SDK-free JVM 对应实现；Android 工程接入与完整验收未完成。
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

总媒体运行票据最多 3 个，预留／提交／字节持久待处理均计入；全分辨率像素槽最多 1 个。组接受时一次预留成员票据，额度及停止时归还按 §4.2；待选项目只占磁盘。原片字节路径不做完整像素解码，按 §5.1 提交。
单张在持久原片可读后立即进入渲染／导出，不等待非必要的质量分析；组拍先生成质量和小预览，选择后再受限执行全图渲染。质量失败不阻止单张保存。

<a id="state-machine"></a>
## 4. 提交边界与状态转换

CameraState：NO_PERMISSION／OPENING／READY／SUBMITTED／ERROR／PAUSED。
AssistState：OFF／LOADING／MISSING／AMBIGUOUS／GUIDING／ALIGNED／STALE／LIMITED。
AutoCaptureState：DISABLED／ARMED／TRACKING／COUNTDOWN／SUBMITTED／COOLDOWN／SUSPENDED。
MediaQueueState 为媒体任务集合，与相机 READY 独立。组另有下面的生命周期，不能只靠 AutoCaptureState 表示。

### 4.1 SubmitFence：授权判定的唯一边界

CaptureCoordinator 串行处理提交、取消和上下文失效。日志准备等慢 IO 不持有 SubmitFence；准备完成返回后，必须重新进入该屏障校验，再调用相机 API。不能在 IO 之前验证一次就视为后续有效。
提交判定与相机调用在同一串行控制域内连续执行；取消、手动接管、目标／镜头变化在同域内决定先后。UI 点击时间不冒充协调器已接受取消的时间。

SubmitDecision 记录 requestId、captureId、validatedAtNs、submittedAtNs（实际调用提交时）、invalidatedAtNs（有则记录）、armGeneration、上下文和决策原因；曝光 exposedAtNs 为后续独立观测，允许不可观测。
- 失效或取消先于提交屏障：禁止调用新的相机请求，逻辑违规数必须为 0。
- 提交屏障先通过：该 captureId 成为在途结果；令牌随后过期或用户随后取消不追溯改变授权结论，仍须落盘。
- 曝光时人物是否合格进入质量／延迟评价，不是授权判定。不得以令牌自然到期时刻要求硬件撤回已提交曝光。
- 提交意图已记但进程在调用／回写之间中断：状态为 SUBMISSION_UNKNOWN，不自动重放拍摄；按文件／回调证据认领，证据不足保持未知。

| 事件 | 守卫／动作 | 确定终态与反馈 |
|---|---|---|
| 开启自动 | 配置／模型可用，armGeneration 递增；30 秒计时 | ARMED，默认不倒计时 |
| 连续有效观测 | 同上下文且间隔合格，累计 500ms | TRACKING；缺帧／过期立即清保持 |
| 开始 3 秒倒计时 | 用户明确选择；仍在原 30 秒期限 | COUNTDOWN；失效回 ARMED，不延长总期限 |
| 30 秒到期 | 首个请求尚未实际提交 | 撤销令牌，DISABLED；可手动拍 |
| 手动接管自动 | 先停止旧自动／自动组，退还未使用预留；容量足够且无在途曝光 | 接受一张独立手动单张；若已有在途，返回正在拍摄、不隐藏排队 |
| 提交请求 | 最终进入 SubmitFence 重验、一次消费 requestId、调用相机 | Camera SUBMITTED；后续取消只影响尚未提交部分 |
| 原片字节持久 | 文件／清单提交，推进解码媒体任务 | Camera READY，不等待完整像素解码 |
| 自动单张／自动组捕获结束 | 不再有后续可提交组成员 | 自动 COOLDOWN 2 秒后 DISABLED；不因质量任务结束而重开 |
| 切镜头／目标／旋转／变焦／比例 | 撤销旧上下文；停止当前手动或自动组剩余张 | 保留在途与已有原片；自动 DISABLED；新会话 READY 后需用户重启 |
| 后台／锁屏／权限丢失 | 停止所有模式的未提交组张和自动；停止采集 | 已拍文件记录恢复点，下次前台处理；不恢复自动采集 |
| 热限制／资源不足 | 撤销自动，按 06 降级；请求前不足直接拒绝 | 不等待危险状态持续 3 秒；不自动补拍 |

### 4.2 Group 生命周期与额度

GroupCaptureState：COLLECTING → STOPPING → SEALED；正常拍满可直接 COLLECTING → SEALED。
GroupResultStatus：COMPLETE／PARTIAL／EMPTY，由 requestedCount、submittedCount、bytesDurableCount、failedCount、unknownCount 计算；它不是“仍可继续拍”的许可。
GroupReviewState：ANALYZING → AWAITING_SELECTION（含明确推荐／未知／无推荐）→ EXPORTING → EXPORTED／PARTIALLY_EXPORTED；删除为 CLOSED。

接受组时固定 groupId、组上下文、recipeSnapshot、期望张数和每个成员 ticketId。组最多 3 张，按序串行。
- 正常拍满：SEALED；质量／选择继续，自动进入冷却。
- 取消／条件失效／超时／失败／手动接管：STOPPING，停止未提交成员；在途成员取得终态或被标 UNKNOWN 后 SEALED。部分／零张分别显示，不补拍。
- 手动组同样受取消、后台和变换事件停止。手动组活动时重复点组拍快门只反馈“组拍中，可取消”；不暗中开始第二组。自动活动时的显式手动快门属于手动接管，产生单张。
- STOPPING／SEALED 不恢复 COLLECTING。晚到合法原片可按 captureId 认领，增加 resultRevision、更新结果计数并提示恢复照片；不重启组、不自动导出组图。
- 同时最多一个 COLLECTING／STOPPING 组。普通媒体任务与历史待选组可以并存。

票据状态：RESERVED（未使用）→ SUBMITTED → BYTES_DURABLE／PROCESSING → RELEASED；没有提交的可 RESERVED → RELEASED。
全局约束：RESERVED＋SUBMITTED＋BYTES_DURABLE／PROCESSING 的票据数 ≤3，活动全分辨率像素工作数 ≤1；同一 ticketId 只归还一次。大图 semaphore 与票据不是同一资源。
| 路径 | 未使用预留 | 已提交成员 | 已落盘工作 |
|---|---|---|---|
| 正常拍满 | 无剩余额度 | 等回调／文件终态 | 解码／小预览结束后释放；待选不占额度 |
| 取消／手动接管／变换／后台 | 协调器接受停止时立即归还 | 仍归 CaptureJob，不因组取消释放在用资源 | 可继续受限处理；暂停且已落盘、无活动 lease 时释放运行票据 |
| 超时 UNKNOWN | 立即归还未使用部分 | 先关闭／隔离相机会话并确认不再持有应用输入，再释放运行额度 | 晚到文件认领后按普通持久任务重新申请额度 |
| 项目删除 | 立即归还未使用部分 | 安全接收结果，按删除意图清理 | 活动 lease 安全退出后归还，不启动新发布 |

持久待恢复任务必须重新申请运行票据，不能持有过期 runtime ticket；重启不重放曝光。原子统计由 CapacityLedger 管理，不能分别在 UI、组和 worker 中减计数。
候选超时：相机提交 5 秒无终态停止后续并恢复会话；质量 2 秒／张、渲染 5 秒／张超时使界面退出等待。超时不等于底层工作已取消；隔离 lease，确认安全结束后才重试，不允许晚写覆盖新任务。

<a id="recovery"></a>
## 5. 持久资产、导出幂等与删除顺序

### 5.1 原片：先保全字节，后验证像素

CaptureJob 在提交前持久化 requestId、captureId、assetId、组序号、配方与上下文到数据库及私有 <captureId>/request.json。
优先让相机写私有 original.tmp；字节写完、flush／关闭后，做不分配完整像素的容器／尺寸基础检查并原子改名 original.jpg、提交清单，再更新数据库。此时只表示 BYTES_DURABLE，不保证图像已完整解码可用。头部或尺寸检查不是完整性证明。
随后由唯一大图调度器完整解码／渲染，标记 DecodeState=VERIFIED 或 FAILED；局部／小图成功只能标 PARTIAL_CHECKED。未执行为 UNCHECKED。UI 的“原片文件已保存”与“图像可用”分别表示这两个事实。
原片捕获路径不等待前一张的全图渲染；完整验证不得额外开启第二个大图槽。若后续解码失败，保留字节、标记失败并提供恢复／删除，不称正常可导出的成片。质量未知但可解码的照片仍允许用户选择。
该保证针对进程中断后有证据的文件认领，不承诺曝光尚未写入、断电或硬件故障也不丢失。

| 中断点 | 恢复动作 |
|---|---|
| 有请求意图，无字节 | 取消／失败／SUBMISSION_UNKNOWN，不自动重拍 |
| 临时文件基础检查失败 | 隔离并报未保存／待恢复，不伪造字节提交 |
| 临时文件已完整写完、未改名 | 根据清单及基础检查提交 BYTES_DURABLE，再排队完整验证 |
| original.jpg／清单存在，数据库缺记录 | 按 captureId 认领，修复数据库；解码状态仍独立 |
| 有字节无可验证清单 | 待认领照片，不猜配方、不自动导出 |
| 字节已持久，解码／渲染未完成 | 受限重算；单张按保存策略，组待选 |
| 部分组／晚到原片 | 更新已封组结果，不重启采集 |
| 项目已有删除决定 | 不启动新媒体任务；活动 lease 结束后清私有数据 |

### 5.2 逻辑导出唯一键

ExportFamily=(assetId, recipeRevision, destinationKey)，目的地包含媒体集合／卷和规范相册路径。ExportKey=(family, copyGeneration)，数据库唯一约束；operationId（用户确认意图）也唯一。
MediaCommitCoordinator 串行“查找或创建”，在一个本地事务中先检查项目可用且没有 DeleteIntent／tombstone，再绑定 operationId、当前 generation 与稳定 exportId；删除已请求的项目拒绝接受新导出意图。exportId 不是每次点按钮重新生成的 ID。

| 操作 | 幂等规则 |
|---|---|
| 单张自动保存、组重复勾选、跨批次追加 | 查当前 family 的最新 generation；已有有效 COMMITTED 返回已保存，活动任务复用；失败重试同任务，不增 generation |
| 双击／重复送达同 operationId | 返回同一意图及结果，不创建新任务 |
| 重编辑另存 | 编辑确认生成不可变 recipeRevision；同一次确认复用 operationId。开始新的编辑并明确另存才是新修订 |
| 外部删除后的明确重存 | 必须先确认来源能力；family 处于 EXTERNALLY_MISSING 时，仅一次事务递增 generation。后续重复重存附着同一活动／成功 generation |
| 外部项状态未知 | 先对账，不凭查不到一次就新建副本 |
| 来源不可恢复 | 返回 SOURCE_UNAVAILABLE，不创建 exportId |

先存 ExportIntent（key、ID、预期指纹），再以稳定文件名 AC_<exportId>.jpg 创建 IS_PENDING=1 项。取得 URI 后必须先持久化 URI，再允许发布；URI 保存失败则保持 pending 并恢复，不能先发布后才第一次记 URI。
写入与指纹验证可在发布屏障外进行；单 writer 负责同一 exportId，不以文件名充当天然系统唯一键。

### 5.3 删除与发布的线性化

同一项目的 Delete 与最终 Publish 进入同一 MediaCommitCoordinator／PublishFence。慢写入不持锁，最后的“查删除决定→记录 PUBLISHING→调用发布→确认结果”在同一串行决定范围，删除不能在中间被报告完成。

1. 删除命令先持久为 DeleteIntent；界面显示删除中，不提前声称完成。
2. 删除先取得决定权：提交 DELETE_DECIDED tombstone，禁止新的发布；取消未发布意图，并按 pending 条件安全清理。不删除已发布相册项。
3. 发布先取得决定权：在同一本地事务中检查项目、lease 和 DeleteIntent，再持久 PUBLISHING（含 URI）。若已存在 DeleteIntent 且本发布尚未 PUBLISHING，则删除先处理。PUBLISHING 已决定后才设置 IS_PENDING=0 并确认结果、登记 export_committed；随后处理到达的删除，告知已发布项保留。决定顺序以事务／屏障为准，不以 UI 点击时间猜测。
4. 发布调用超时／结果未知：状态 PUBLISH_UNKNOWN；不能假定取消成功、重试新发布或确认删除完成。保留屏障的持久未决状态，允许用户看到待确认，不阻塞其他项目的状态查询。
5. 重启先对账未决发布，再完成 DeleteIntent；禁止新 worker 绕过未决决定。

| 恢复证据 | 确定行为 |
|---|---|
| Intent 有但 URI 缺失 | 按本应用路径／确切名认领唯一候选；多候选／冲突进入恢复，不盲目插入 |
| URI 已知且 pending、无删除意图 | 写入／验证同一项，取得屏障后发布 |
| URI 已知且 pending、有删除意图 | 不发起新的发布；仅在目标配置验证支持条件语义时，以 IS_PENDING=1 条件原子清理。条件失败重查已发布状态；条件语义不能保证时保持待确认，不退化为先读后无条件删除 |
| 已发布但 DB 未 COMMITTED | 指纹吻合则认领 COMMITTED；删除时保留该公开项，不另复制 |
| URI 缺失且原任务已 COMMITTED | 标 EXTERNALLY_MISSING；只允许用户明确恢复新 generation |
| 未决发布的项缺失／无法查询 | 缺失且无可能在途的发布再落取消结论；不可确认时保持待确认，不伪造删除成功 |
| 已有删除决定收到晚文件／回调 | 禁止新发布，按 captureId 归属清理并正确释放资源 |

IS_PENDING 只是可见性；数据库和 MediaStore 无共同事务。协议通过持久决定、同域串行、条件清理与结果未知分支处理，不声称底层 IPC 可强制撤销。界面删除成功只在发布未决状态已解决、私有活动 lease 安全退出后显示。

## 6. 资产与版本生命周期

遵循 [02 资产规则](02-prd.md#asset-lifecycle)：原片持久目录、参考复制／持久权限、缓存上限、保留设置、相册缺失不自动重建。
StyleAsset 引用 styleVersion／哈希／rendererVersion；仍被项目引用的可重现资产不能自动淘汰。无法执行旧版时保留既有成片并显式迁移另存。相册输出归一化方向、sRGB 与允许 EXIF；禁止盲拷参考元数据。
删除项目采用 tombstone，取消新任务，活动资源安全退出后再清文件／DB；已发布相册文件保留。私有照片、参考、研究标注及含路径记录从应用可控的备份规则中排除，并在目标设备验证；已导出相册项的外部备份由用户系统设置管理，不等同 App 上传。

<a id="event-schema"></a>
## 7. 事件与指标数据

公共字段：eventVersion、eventName、taskId、attemptId、cameraSessionId、captureId／assetId／groupId／exportId（按适用可空）、armGeneration、单调时间、模式、配置能力 ID、resultCode、durationNs／clockValidity。关联均为本地随机 ID，无稳定用户标识。

事件包括任务／尝试、参考／交接、arm、提交决定／失效／曝光、original_bytes_durable、解码、组封口／评估／选择、渲染、export_committed、删除决定与性能切档。旧名 export_completed 和 original_durable 不作为本版正式事件输出。
正式事件名、必需字段与版本以 [event-schema.json](contracts/event-schema.json) 为准；指标来源以 [metric-sources.json](contracts/metric-sources.json) 为准。默认诊断仅导出性能及结果码，不含随机项目关联链、图像、路径或关键点；研究明确同意后可单独导出指标事件及人工标签关联表，必须展示字段与范围。

M→数据源以 02 为准。研究标签包含 taskId／assetId 或 windowId，不是默认事件自动产生。没有标签就不能声称计算满意度或真值漏拍。事件环形容量、诊断与研究保留时间在实现时配置并受删除操作管理。

## 8. 生命周期与依据

前台先基本预览，再异步预热模型；就绪之前不能展示辅助可用。后台停止相机与模型，已有文件任务记录恢复点，下次前台再处理；无需为首版建立常驻后台服务。
相机时间源到应用单调时间的映射必须可验证；未知时测应用段耗时，禁止把它称为端到端曝光延迟；不开放依赖精确年龄的自动功能。

参考：[CameraX 架构](https://developer.android.com/media/camera/camerax/architecture)、[分析与资源](https://developer.android.com/media/camera/camerax/analyze)、[效果接口](https://developer.android.com/reference/androidx/camera/core/CameraEffect)、[变换](https://developer.android.com/media/camera/camerax/transform-output)、[媒体存储](https://developer.android.com/training/data-storage/shared/media)。
实施更新（2026-11-04）：已有 JVM 对应核心、文件适配器和自动测试，覆盖范围见 [09](09-sdkless-implementation.md)。这些证据不代替 Android 方法、队列、时钟、provider、恢复和取消的完整 07 验收。
