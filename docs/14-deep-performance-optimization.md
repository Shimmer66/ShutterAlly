# 14 JVM 深度性能优化

日期：2026-11-07｜代码版本：0.2.2 → 0.2.3｜不使用 Android SDK。

本轮用 JFR 定位剩余开销，重点降低渲染峰值内存，并优化旋转与状态校验。固定 12MP 样本下，普通渲染的进程 RSS 峰值下降约 31%，旋转渲染下降约 24%；旋转耗时再下降约 25%。成片指纹与本轮重新测量的 0.2.2 基线一致。

## 定位与实现

1. **编码时的整份 JPEG 内存副本。** JFR 分配采样出现 `Arrays.copyOf` 与渲染中的大字节数组。旧版先写 ByteArrayOutputStream，再复制成 ByteArray，最后写入资产文件。新版直接用 FileImageOutputStream 编码到私有暂存文件，校验长度与 SHA-256，force 成功后原子移动；同键不同内容仍拒绝覆盖。
2. **旋转路径的通用颜色转换。** 采样出现 `ByteInterleavedRaster.getDataElements` 和 ComponentColorModel 转换。新版对受支持的 BGR 布局直接读取通道，以 32×32 分块合并旋转与查表，减少转置时的跨行访存。其他布局仍走通用 RGB 路径。
3. **反序列化时反复编译正则。** PayloadRef 构造在状态读取中反复创建 Pattern、Matcher 及内部数组。新版用长度与 ASCII 字符范围校验，仍只接受 64 位小写十六进制指纹，保留 key 与 size 约束。
4. **编码期间的写锁。** 编码、临时文件哈希与 force 在保留目录 `.render-staging` 中完成；资产写锁只保护最终冲突检查和提交，已有原片的校验读取可同时进行。目录名不属于合法项目 ID，项目删除不能误删正在编码的临时文件。

扩展测试还发现上一版的边界错误：自定义 BGR 缓冲区的非零 DataBuffer 偏移与 Raster 的实际寻址可能不一致，直接访问可能错色。新版将这类布局排除出快速路径；零偏移子图、带行填充的分块路径仍保留加速。

没有改变暖色公式、舍入、JPEG 默认编码参数、单大图槽、完整性校验或真实状态变更的持久化顺序。

## 基准方法

环境为 macOS 26.3.1 arm64，原生 aarch64 Corretto 18.0.2，JVM `-Xms64m -Xmx768m`。当前 JVM 的 UseSHA 默认值为 false，软件摘要处理仍是采样热点；每次完整校验继续保留。

基线使用修改前冻结的 0.2.2 JAR，优化版为最终 0.2.3 JAR；输入沿用 [13](13-performance-optimization.md) 的固定种子 4000×3000 JPEG 和 EXIF 6 变体，暖色强度 0.35。每项各运行三个独立 JVM。渲染每进程预热 2 次、测量 5 次，其余预热 5 次、测量 30 次；输出使用不同标识并实际写入。状态样本为 1000 个资产。

表中时间是各进程中位数的平均值，偶数样本采用上中位数；分配量与内存读数也是三个进程的平均值。JFR 采样、低堆内存检查与正式基准分开运行。**本轮重新测量基线，没有使用上一轮绝对耗时计算收益。** 机器负载、缓存、GC 和运行时状态会影响绝对数值；小样本没有建立设备级 P95 或统计置信区间。

## 全路径结果

| 操作 | 0.2.2 | 0.2.3 | 单次对象分配（前 → 后） |
|---|---:|---:|---:|
| 12MP 暖色与文件写入 | 634.3ms | 605.2ms | 132.86MB → 109.49MB |
| 12MP 旋转、暖色与文件写入 | 777.2ms | 582.8ms | 169.24MB → 145.91MB |
| 读取并校验 1000 资产状态 | 6.0ms | 4.7ms | 7.39MB → 5.22MB |
| 无状态变化的事务 | 6.2ms | 5.8ms | 7.99MB → 5.81MB |
| 完整原图指纹校验 | 30.3ms | 30.5ms | 68.7KB → 68.7KB |
| 创建、写入、发布并检查导出 | 144.0ms | 140.6ms | 304.3KB → 304.4KB |

旋转耗时下降约 25%，状态读取约 21%。普通渲染耗时的进程间范围有重叠，主要确认其内存收益；空事务、校验、导出的较小时间差异不作为稳定加速结论。KB／MB 使用十进制；对象分配不包含原生内存，不等于同时占用量。

| 操作 | 采样堆峰值（前 → 后） | 进程 RSS 峰值（前 → 后） |
|---|---:|---:|
| 暖色渲染 | 136.5MB → 85.1MB | 210.3MB → 145.7MB |
| 旋转渲染 | 162.7MB → 113.0MB | 257.7MB → 195.4MB |
| 状态读取 | 47.9MB → 49.6MB | 122.2MB → 120.8MB |
| 无变化事务 | 47.0MB → 49.4MB | 121.9MB → 120.7MB |

渲染的堆与 RSS 峰值均下降；状态操作的采样堆峰值略升，RSS 接近，不宣称所有路径的峰值下降。堆峰值为 2ms 轮询，可能漏掉瞬时值；RSS 由 `/usr/bin/time -l` 记录，包含启动和预热。

JFR 权重是采样估计，含启动和预热，不等于单次分配量，也不覆盖所有原生执行时间。优化后仍能看到 JDK 图像 Raster／解码缓冲区分配，以及摘要处理；本版没有改写 JPEG 编解码器或降低图片尺寸。

## 正确性、内存限制与并发

- **114 项单元／集成测试通过**，本轮新增 6 项；另通过 13 个摆姿／命令行场景和 6 个媒体保存／故障恢复场景。
- 两版、两种 12MP 成片的全部 84 份文件（含预热）均逐份核对 SHA-256，与对应基线一致。另以旧逐像素公式和旧内存编码器为参考，比较 8 个 EXIF 方向 × 中性／0.35／1.0 共 24 种 JPEG，逐字节一致。
- 保留上一轮像素矩阵测试，新增跨分块边界、子图、行填充、零／非零缓冲区偏移及父图边界检查。
- 测试编码抛异常、不可变文件冲突、超 64MiB 结果拒绝和临时文件清理，既有文件保持完整；编码停在锁存点时，另一个线程仍能校验已有资产。
- 分别用 **128MiB、192MiB 最大 JVM 堆**运行普通／旋转渲染，每个进程预热 2 次并测量 5 次。两版共 8 个进程均成功，成功输出指纹一致；这不能证明更低的最小堆要求，也不模拟相机、GPU 或 Android 原生内存。
- 子进程在原片持久化／相册发布后退出，重启恢复仍仅有一张照片；损坏原片与历史指纹冲突继续隔离。

本轮没有更改 Python 模型代码，也没有重跑可选模型验证；没有测量 Android、真实预览帧率、人体／表情推理的完整延迟或长时间连续拍摄。

## 记录与复现

原始记录随源码保存：

- [全路径基准与 JAR 指纹](benchmarks/jvm-0.2.3.json)
- [JFR 采样摘要](benchmarks/jfr-0.2.3.json)
- [低堆内存结果](benchmarks/low-heap-0.2.3.json)

安装当前版本，并准备旧版解压后的 lib 目录：

    ./gradlew -Psdkless=true test :demo:installDist :demo:distZip
    python3 scripts/profile-jvm.py --label baseline --libs /absolute/demo-0.2.2/lib
    python3 scripts/profile-jvm.py --label optimized
    python3 scripts/benchmark-jvm.py --label deep-before --libs /absolute/demo-0.2.2/lib --forks 3
    python3 scripts/benchmark-jvm.py --label deep-final --forks 3
    python3 scripts/compare-performance.py work/performance/deep-before.json work/performance/deep-final.json --output work/performance/deep-comparison.json
    python3 scripts/check-low-heap.py --baseline-libs /absolute/demo-0.2.2/lib
    python3 scripts/verify-coaching.py --skip-build
    python3 scripts/verify-sdkless.py --skip-build

JFR 工具需要完整 JDK，脚本使用 Python 标准库。测量任务应串行运行，避免同时构建或进行其他高负载操作。运行会生成较多合成 JPEG；保留原始记录和固定输入后，可以移除对应基准目录中的 private／library 副本，之后可重新生成。
