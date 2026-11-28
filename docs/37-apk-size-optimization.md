# APK 体积优化

日期：2026-11-15，Asia/Shanghai。

## 结果

| 构建 | 体积 | 用途 |
|---|---:|---|
| Debug | 约 13 MB | 开发、调试、instrumentation |
| Release unsigned | 约 2.2 MB | 发布签名前的压缩包 |
| Optimized | 约 2.0 MB | 当前可直接安装的压缩开发包 |

Debug 包包含未压缩的 DEX 和调试信息，不能作为用户交付包。`optimized` 构建启用 R8、资源压缩和开发签名，保留同一套相机与 AI 功能。

## 构建方式

```text
./gradlew :android-app:assembleOptimized
```

发布到应用商店时应使用正式签名的 Release／AAB；当前 `optimized` 使用开发签名，仅用于本地安装和体验验证。

## 边界

- 当前通用 APK 同时包含 arm64、armeabi-v7a、x86 和 x86_64 的少量 CameraX 原生库，方便模拟器和真机测试。
- 红米 Note 12 Turbo 交付包可以进一步做 arm64-only 变体，但不应影响通用测试 APK。
- 体积优化没有删除录像代码以外的功能；当前产品范围本身不加入录像模式。
