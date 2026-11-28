# 04 影像与算法规格

版本：v0.3｜修订日期：2026-11-02｜状态：数据与规则规格，未完成模型选型／基准。
主责：影像算法。关联：[PRD](02-prd.md)、[交互](03-interaction-spec.md)、[架构](05-android-architecture.md)、[性能](06-performance-device-plan.md)、[评估](07-validation-plan.md)。

## 1. 边界与分析路径

首版是单人静态／缓慢运动的二维构图、限定质量快门、拍后选片和 SDR 风格。原片为相机提供且未加产品风格的 JPEG，包含可能的 ISP 处理，不是 RAW。
不以关键点检测证明理解审美、身份或三维机位；不承诺零快门延迟和系统相机的全部成像效果。

实时分析：来源帧 → 元数据与有限预处理 → 主体／人数观测 → 必要的身体／人脸 ROI → 时间与坐标统一 → 观测 → 引导及可拍判断。
拍后分析：持久原片 → 受限解码／原片局部 ROI → 照片质量观测 → 组内排序／拒绝推荐。两者不能用未配对分数互相代替。

<a id="capture-context"></a>
## 2. 跨模块不可变数据契约

业务时间统一使用纳秒，基于应用单调时间；相机时钟另存来源及映射有效性。显示时才换算毫秒。导出 EXIF 的墙钟不能用作延迟计算。

| 对象 | 必需字段 | 失效／所有权规则 |
|---|---|---|
| FrameContext | cameraSessionId、frameId、referenceRevision（初始为 0，清除目标也递增）、transformRevision、sensorTimestampNs、sensorClockSource、sourceMonotonicNs（可空）、arrivalMonotonicNs、clockMappingValid、crop／rotation／mirror／尺寸 | 创建时快照，逐级原样携带；相机重绑或变换变化不能重贴新版本 |
| FrameEnvelope | context、bufferLease、像素格式、有效区域 | lease 显式借用／自有；释放与取消见 05 |
| SceneObservation | context、subjectCount／countConfidence、subjectBox、关键点／脸部特征、质量特征、每项 valid／confidence、modelVersion | 无法分析为 UNKNOWN，不能编码成“睁眼／清晰” |
| ReferenceTarget | referenceId、referenceRevision、schemaVersion、比例、单主体中心／占比／留白、可选关键点、目标框编辑状态、背景参考 assetId | 换图／选主体／编辑目标都递增内容修订号；schemaVersion 仅表示结构 |
| GuidanceDecision | context、policyVersion、actor、screenDelta、状态／主要提示、expiresAtMonotonicNs | 构图 actor 为 PHOTOGRAPHER；摆姿表情扩展为 SUBJECT，携带动作计划修订和身体参照，见 [11](11-pose-expression-coaching.md)；来源、目标、变换或时效不符立即撤销 |
| CaptureEligibility | context、policyVersion、armGeneration、requestId、generatedAtNs、expiresAtNs、通过条件／拒绝原因 | 一次性令牌；仲裁器在提交前重验全部字段，不重复消费 |
| CaptureRequest | taskId、attemptId、groupId（可空）、requestId、mode（MANUAL／AUTO）、captureMode（SINGLE／GROUP）、context／eligibility（自动时必需）、recipeSnapshot、请求单调时间 | 手动不需脸部有效；同一组配方在组接受时冻结 |
| SubmitDecision | requestId、captureId、上下文、validatedAtNs、submittedAtNs、invalidatedAtNs（可空）、armGeneration、decisionReason；exposedAtNs 后续独立记录 | 只在提交屏障判授权；提交后过期不追溯改变结论 |
| CaptureAsset | captureId、assetId、taskId／attemptId／groupId、requestId、requestContext、recipeSnapshot、bytesState／decodeState、原片与曝光元数据 | 一张实际照片一个 assetId；不能借 sessionId 充当照片 ID |
| RenderRecipe | recipeId／revision、rendererVersion、styleId／styleVersion、素材哈希、参数、裁切、色彩空间、种子 | 不可变；重编辑生成新修订，不改历史快照 |

摄像头切换／重绑递增 cameraSessionId；旋转、裁切和变焦映射变化递增 transformRevision；目标改变递增 referenceRevision；自动开关／取消递增 armGeneration。默认不使用人脸身份向量。

## 3. 坐标、构图与人物交换

业务坐标是完成旋转、未镜像的有效画面归一化坐标；FrameContext 保存到显示坐标的变换来源。参考比例不同先明确裁切／留白映射，不能各自缩放宽高。
引导箭头在最终显示坐标计算，文字沿用同一差异；不把屏幕差异解释成精确三维移动。背景仅用于人工叠图，自动状态只称“人物位置接近”。

目标使用中心 cx／cy、高度占比 h、可用时的留白 t；宽度和姿势不强制要求不同体型完全一致。交换人物保留相对占比，允许用户调整目标框；不推断实际身高或识别是否同一人。

候选进入阈值：中心偏差各轴 ≤ 0.03、高度占比差 ≤ 0.05；退出放宽到 0.05／0.08；连续有效 500ms。阈值仅为校准起点，须按任务评价。
平滑窗口不跨修订；相邻可用观测间隔候选不得超过 150ms 才可累计自动稳定保持，采样不足则不能用一个旧结果凑满 500ms。普通引导可更低频，但仍受独立过期计时约束。

## 4. 模型、人数与小脸

首版候选采用 MediaPipe 现成任务；具体包、许可证、哈希、任务参数、预处理和 CPU／GPU 基准需 G1a 登记。自定义模型后续按需求引入 LiteRT。

人数门槛先通过全画面人数／主体检测；默认只返回一人的姿态配置不构成“确认仅一人”。至少区分 0、1、2 及以上、UNKNOWN，并测多人漏检。选参考图可选一人；实时画面出现多人仍停止自动。

人脸按原分析输入中有效脸框短边分层记录：小于 32px、32～63px、64～95px、96px 及以上。候选 64px 是原型起点，不是模型官方精度承诺；G1b 按实测确定可开放阈值。
全图低清定位不足时，从同一来源帧的较高清自有缓冲取 ROI，保留 frameId、ROI→业务坐标变换及预处理成本；不能把跨帧裁切伪装成同一观测。事后放大小脸不能恢复丢失细节。
来源分辨率不足、ROI 被遮挡或人数不可靠时返回 UNKNOWN，不宣称已睁眼或适合拍摄；手动路径不受这种质量门槛阻断。

## 5. 可拍判断

所有自动请求同时要求：
- 用户已 arm，场景在开放清单内；令牌与当前会话、目标、变换、armGeneration 一致。
- 时钟映射可靠且来源未过期；当前无人／多人／脸部未知时拒绝。
- 参考存在时持续对齐；运动和清晰度合格，未明显闭眼。
- 稳定序列连续有效；表情条件只在用户明确选“笑容”时参与。
- 相机、容量和存储允许；在 SubmitFence 校验授权与令牌；未来曝光质量独立评价，不能要求自然到期后撤回合法在途曝光。

普通构图 5～10Hz 不直接获得抓拍资格。智能模式的频率、帧间隔和请求到曝光延迟均须按设备证明；实际曝光是否位于人工窗口用于评估，不以预览判断时刻替代。

<a id="quality-pipeline"></a>
## 6. 实际照片选片管线

BYTES_DURABLE OriginalAsset → 唯一大图槽内解码／验证及必要原片 ROI → PhotoQualityObservation → GroupRanker → Recommendation。字节持久化不执行完整像素解码；局部成功不能冒充全图 VERIFIED。
拍后分析与渲染共享大图并发预算，同一时刻不各自再解码一张全图。先产出组的质量和小预览，用户选择后才渲染／导出所选全尺寸成片。

PhotoQualityObservation 必含 assetId、captureId、groupId、原片哈希／版本、分析配置及模型版本、有效脸像素、质量项及 valid／confidence、综合可用状态。观测只属于这一张原片。
RankResult 包含 groupId、有序 assetId、拒绝原因、每项证据、rankingVersion；同一组最多 3 张。

排序先筛严重问题，再比较清晰度、构图和已选择的表情条件；不以背景纹理量替代人脸清晰度。不跨手机比较未校准总分。
- 全坏：显示“这组未找到可靠推荐”，可自行保留／重拍。
- 有效结果不足／分析超时：显示“暂不能推荐”，按拍摄顺序列出，不伪造最佳。
- 全好或近似：允许并列，说明建议，用户自由选择。
- 质量未知但可解码的照片可自行保存；解码失败只提供文件恢复／管理，不伪造正常成片。不自动删除非推荐原片。

不得复用与曝光未严格配对的预览分数。即使可配对，最终推荐仍基于实际照片；预览只作为附加来源信息。

## 7. 风格、版本与输出

正式候选 8 套 STYLE-01～08，G1a 只需 1～2 个用于验证链路，不称为成品集合。每套风格后续需正常光、逆光、弱光、不同肤色与反例样片。
处理定义：输入色彩解释 → 曝光／白平衡 → 曲线／LUT → 饱和度／可选局部 → 颗粒／暗角 → SDR／sRGB 编码。预览和输出复用数学与配方，分辨率相关参数按规则缩放，种子固定。
固定输入离线对比后，再评审实际预览／成片；共享配方不等于相机 ISP、曝光和像素完全一致。

风格版本、LUT 哈希和 rendererVersion 均随配方冻结；旧项目持有资产引用，升级不得静默换素材。不能执行旧 renderer 时保留原成片并明确说明，用户重新选择后另存。方向、EXIF、磁盘保留统一见 [02 资产规则](02-prd.md#asset-lifecycle)。

## 8. 依据与当前状态

- [MediaPipe 人脸任务](https://developers.google.com/edge/mediapipe/solutions/vision/face_landmarker/android)
- [人体任务](https://developers.google.com/edge/mediapipe/solutions/vision/pose_landmarker/android)
- [CameraX 变换](https://developer.android.com/media/camera/camerax/transform-output)
- [LiteRT 概览](https://developers.google.com/edge/litert/overview)

外部资料只支持候选能力存在。当前没有模型包、校准结果、风格样片或效果成绩；人工标签和人物素材需按研究许可使用，不默认训练或上传。

正式事件的 eligibilityExpiresAtNs 对应本表 CaptureEligibility.expiresAtNs；纳秒时间域一致。Submitted 授权决定与 exposed 质量观测分开，字段字典见 [事件契约](contracts/event-schema.json)。

实施更新（2026-11-04）：已有结构化观测上的规则引擎与 JVM 暖色／中性参考处理；没有 MediaPipe 检测模型、相机时钟映射或正式风格质量验证。[09 实施状态](09-sdkless-implementation.md)。

实施增补（2026-11-06）：0.2.0 已接入可选 Python CPU 人体／脸部观测适配器与摆姿表情核心，见 [12](12-coaching-implementation.md)。该模型配置尚未校准并禁止自动拍摄；相机时钟与手机效果验证仍未完成。
