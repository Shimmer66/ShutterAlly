# 12 摆姿表情核心与离线演示

日期：2026-11-07｜代码版本：0.2.3｜不使用 Android SDK。

本版实现三套草稿动作模板、分步引导、双角色提示、显式表情目标、纯屏幕提示，以及与既有拍摄和文件保存路径的连接。另有本地 HTML 回放和可选 Python CPU 人体／脸部模型适配器。

0.2.2 的图像、文件和状态性能变更与测量见 [13](13-performance-optimization.md)。

0.2.3 的直接文件编码、分块旋转、像素缓冲区边界修复及低堆内存验证见 [14](14-deep-performance-optimization.md)。

2026-11-06 调整：产品不需要实时语音；演示已移除朗读入口。屏幕面向拍摄者，提示使用“请对方稍微侧身”等措辞。0.2.1 已删除 CueDispatcher、语音参数和相关测试，未知或已移除参数在写入工作目录前拒绝。

## 1 本版行为

- 自然侧身、简洁正面、轻弯自己的左臂三套模板，含版本、容差和 SVG 示意；动作与阈值尚未经过用户效果验证。
- 默认自然中性表情；用户显式选择轻微笑容，可以跳过、换动作或直接手动拍摄。
- 身体稳定与质量各保留 500ms 规则，笑容只检查当前新鲜观测；短暂眨眼不清空已完成身体步骤。换主体、动作、目标、模型和取消会使旧提示和旧授权失效。
- coachRevision 纳入 ContextVersion，读取旧 JSON 时默认为 0；外部适配器不能把旧帧重贴新版本。未校准自动配置、未知质量、过期或无授权均不能自动提交。
- 界面和运行代码均只保留示范与屏幕提示，不接入朗读或实时语音。
- 模拟拍摄可生成／导入 JPEG、保存原片、渲染和导出到文件相册，不代表真实相机曝光。

## 2 运行

从项目根目录执行：

    ./gradlew -Psdkless=true test :demo:installDist :demo:distZip
    demo/build/install/demo/bin/demo coach --list
    demo/build/install/demo/bin/demo coach --workspace work/my-coach

默认只指导、不拍摄。每次使用全新的空目录。显式开启模拟自动与笑容目标：

    demo/build/install/demo/bin/demo coach --auto --expression GENTLE_SMILE --workspace work/my-coach-auto

结果包含 coach-report.json、coach-input.jsonl、coach-preview.html、coach-preview.css、coach-preview.js、poses 草图，成功情况下另有 private 原片／成片及 library/pictures 成片。打开 HTML 可播放、逐步查看和拖动进度；浏览器操作不发起新拍摄，画面是草图而非取景。

可选 --pose simple-front、--pose lively-left-arm，默认 natural-turn。--capture 表示手动模拟拍摄，即使辅助未知或过期也可使用；与 --auto 互斥。--input /absolute/photo.jpg 替换合成 JPEG，但不会自动分析该图，模型分析使用下一节命令。

异常回放使用 --scenario cancel、stale、switch、skip。跳过改变计划并关闭旧自动授权，不悄悄重新 arm。

--replay /absolute/observations.jsonl 可导入观测。事件为 confirm、frame、tick、cancel、select、expression、skip、skip-expression、subject-changed、arm；atMs 单调，frame 中另有 sourceNs 和完整 context。上限 10000 条／4MiB，可参考生成的 coach-input.jsonl。

## 3 可选真实 CPU 模型

本机验证环境为 Python 3.11 与 MediaPipe 0.10.21，不声称最新版本。Gradle 和内置回放无需 Python 模型环境。首次设置；已有环境则复用：

    uv venv --python 3.11 .tooling/coaching-venv
    uv pip install --python .tooling/coaching-venv/bin/python -r scripts/coaching-requirements.txt
    .tooling/coaching-venv/bin/python scripts/setup-coaching-models.py

模型来自官方固定对象并校验 SHA-256；对象 generation 与指纹在 scripts/coaching-models.json。首次下载需要网络，分析不上传照片；权重与第三方测试人像不随源码或二进制包分发。

    .tooling/coaching-venv/bin/python scripts/analyze-coaching.py --input /absolute/person.jpg --output work/person-analysis
    demo/build/install/demo/bin/demo coach --pose simple-front --replay work/person-analysis/observations.jsonl --workspace work/person-replay

可分析图片或视频；图片上限 20MP／64MiB，输入文件总上限 256MiB。视频约 10Hz 离线采样，默认最多 300 帧和 60 秒。输出目录必须全新，原文件不修改；单张图不重复伪造成多个稳定帧。

模型适配器提取肩部转向与左肘角度，脸部可分析时输出头部朝向、睁眼和笑容特征。可见性和脸部尺寸只是未校准的原型置信代理；offline-single-candidate 不是人物重识别，换人需显式 subject-changed 或后续可靠跟踪。

FACE_RELIABLE、IMAGE_CLEAR、MOTION_STABLE、FRAMING_READY 尚未校准，适配器不伪造通过，automaticProfileValidated 始终为 false。因此即使传 --auto 也会拒绝自动拍摄。本地 JSON 是受信测试输入，生产中不能允许不受信文件自行宣称自动配置已验证。

离线时间线不是实际相机时间；单帧模型耗时不是手机整条链路的 P95。全身小脸、自然程度、舒适度、示范是否好看和 20 秒候选目标均未验证。

## 4 验证与后续

    python3 scripts/verify-coaching.py
    python3 scripts/verify-sdkless.py --skip-build

前者验证正常、取消、过期、换动作、跳过、眨眼、未知与未校准输入、保存及恢复防重复、资源和目录保护。后者复核原有文件／发布中断及完整性场景。结果分别写入 work/coaching-verification.json 和 work/implementation-verification.json。

可选真实模型验证：

    python3 scripts/verify-coaching.py --skip-build --with-models --image /absolute/pose.jpg --face-image /absolute/portrait.jpg

模型提取成功、无人负例和自动拒绝只证明适配器与边界运行，不证明检测准确率或出片收益。下一阶段仍需人物／视频分层标注、专业示范、跟踪、完整组持久化与选片，以及 Android 相机、用户任务和持续性能验收。

## 5 本次清理与修复

- 提示文案统一在核心策略定义，CoachingPresenter 明确屏幕接收者与动作执行者；页面不再按文案或 cue key 猜测角色。
- HTML、CSS、JavaScript 独立为资源文件，预览仅接收显示数据；完整诊断仍留在 report 文件。
- 保留观测时间水位，避免迟到的模型、主体和人数结果干扰新观测；同帧矛盾结果仍撤销就绪状态。
- 取消后手动拍摄能正常进入拍摄与完成状态。自动拒绝不再创建虚假的 PREPARED 原片任务。
- 语音代码、参数、报告字段与旧测试已移除。CLI 参数和回放先校验，再创建工作目录。
