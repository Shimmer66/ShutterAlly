# Android 专业相机 UI 对比与目标模式

日期：2026-11-15，Asia/Shanghai。

## 结论

用户提供的页面应作为主取景页基线。它和小米 Pro 的结构最接近：取景器占主要空间，专业模式下显示 `WB / F / S / ISO / EV / LENS`，点击单项后出现对应滑杆。Samsung Expert RAW 适合作为辅助能力参考，ProShot 适合作为预设和模式状态参考，Open Camera 适合作为 Camera2 能力探测和兼容性参考。

## 真实界面观察

### 小米 Pro

- [小米 Pro 取景页截图](https://cdn.alsgp0.fds.api.mi-img.com/middle.community.micommunityid.bkt/a3c3ec1bddd14be252669129e20dde00)
- [小米 Pro 参数与网格截图](https://cdn.alsgp0.fds.api.mi-img.com/middle.community.micommunityid.bkt/340b3603f544f089dcaf662a85281195)
- [小米 Pro ISO 刻度截图](https://cdn.alsgp0.fds.api.mi-img.com/middle.community.micommunityglobal.bkt/622b576f841f6685eae0b04ff640dfc4)
- [小米 Pro 官方说明](https://www.mi.com/global/support/article/KA-36371/)

实际界面显示 WB、F、S、ISO、EV 和镜头，当前模式用黄色高亮；点击单项后出现横向刻度。官方说明还确认了测光、曝光监视和峰值对焦入口。

### Samsung Expert RAW

- [Expert RAW 取景与参数截图](https://prod4-care-community-cdn.sprinklr.com/community/908f0565-b9f2-4c38-b902-b9121489c648/ExpertRAW-a179af3a-2551-40bc-b9fb-838be153bcc6-2140063102)
- [Expert RAW 设置截图](https://prod4-care-community-cdn.sprinklr.com/community/908f0565-b9f2-4c38-b902-b9121489c648/ExpertRAW-a3ffcadd-d6ac-4886-8539-865cb05700d5-2140063102)
- [Samsung Expert RAW 官方说明](https://community.samsung.com/in/conversations/camcyclopedia/Expert-RAW/r2_22441198)

实际界面显示焦点、快门、ISO、EV、WB 和镜头，支持直方图、测光、曝光监视、构图辅助、预设和焦距显示。高级功能集中在设置和 Labs，而不是全部铺在取景页。

### Open Camera

- [Open Camera 取景页截图](https://img.fixthephoto.com/blog/UserFiles/Image/img/open-camera-android-camera-app-interface.png)
- [Open Camera 手动控制截图](https://cdn.lesnumeriques.com/focus/news/19/19077/prise-en-main-d-open-camera-1-35-cc040800.jpg)
- [Open Camera 官方帮助](https://opencamera.sourceforge.io/help.html)

实际界面更多使用弹出菜单和设置页。手动 ISO、曝光、焦点和 RAW 以 Camera2 能力为前提；手动对焦、曝光锁、白平衡锁、峰值对焦是独立控制。它还允许隐藏不需要的图标，避免主界面过载。

### ProShot

- [ProShot Android 取景页截图](https://images.squarespace-cdn.com/content/v1/638fa9631b161a220b50e805/5241b861-8f09-49bd-9206-e76af866ec5e/proshot-android-6.jpg)
- [ProShot Android 官方指南](https://www.riseupgames.com/proshot/android)

底部按钮分别打开 Flash、WB、ISO、快门和 Focus 菜单；Camera Dial 区分 Auto、Program、Manual、C1、C2。C1/C2 会保存 EV、WB、ISO、快门和 Focus，取景器支持点击和拖动焦点／曝光框。

## 当前项目对比

### 已对齐

- 默认隐藏 `WB / F / S / ISO / EV` 和镜头行。
- 点击“专业”后显示镜头行和参数行。
- 点击单项参数进入对应调节页。
- AI 保留为顶部入口，不混入专业参数行。
- 横屏模式栏可横向滚动，避免按钮裁切。
- ISO、快门优先显示 Camera2 实际回读值。
- 没有把未实现的录像能力伪装成可用模式。

### 仍存在的差异

1. 单项参数已改为轻量内容页，但仍使用系统 Dialog 外壳，后续可继续做成更贴近参考图的底部浮层。
2. 镜头行已显示语义标签和真实焦距；多摄厂商的镜头语义仍需真机能力报告确认。
3. 窄屏上五个参数胶囊可能仍需横向滚动，参考页面中五项同时可见。
4. 当前还没有预设恢复、测光模式、Zebra/False Color 和峰值对焦等完整专业辅助能力。
5. 红米 Note 12 Turbo 尚未连接，镜头数、手动对焦能力、实际参数回读和横屏视觉无法完成真机验收。

## 目标模式与取舍

```text
默认拍照：取景器 + 网格 + 高频图标 + 快门
点击专业：镜头行 + WB / F / S / ISO / EV
点击某个参数：当前值 + 自动/手动状态 + 单条横向滑杆
点击更多：测光、直方图、峰值、Zebra、预设、锁定、分辨率和诊断
AI：顶部助手和独立分析入口，不占用专业参数行
```

实施优先级：

- P0：让参数胶囊在红米常见宽度中全部可见；把系统 Dialog 进一步改成轻量滑杆浮层；完成真机能力回读。
- P1：加入自定义参数预设、测光、峰值对焦和曝光监视；设置中提供上次模式和参数恢复策略。
- P2：补充 Zebra/False Color、RAW 能力探测和厂商 Camera2 兼容反馈。

## 验证边界

- 已完成小米、Samsung、Open Camera、ProShot 的真实截图和官方交互资料对比。
- 当前工程已通过 Android 构建、Lint、单元测试和 JVM 测试。
- 尚未连接红米 Note 12 Turbo；真机能力报告和 UI 截图仍是下一步验收条件。
