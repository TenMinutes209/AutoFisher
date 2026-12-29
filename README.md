# AutoFishing

一个完全在 Android 手机本地运行的屏幕视觉自动化工具：`MediaProjection` 采集屏幕 → OpenCV 实时识别 → 有限状态机决策 → `AccessibilityService` 手势点击。无需 Root、无需电脑、不依赖云端。

> 本项目仅作为本地视觉识别与无障碍自动化的技术示例。请仅在你有权操作的应用或测试环境中使用，并遵守相关应用的服务条款与当地法律法规。仓库不包含任何游戏/应用的截图、模板图片、录屏、日志或 APK 产物。

## 功能

- **实时采集**：`MediaProjection + VirtualDisplay + ImageReader(RGBA_8888)`；采集线程使用 `acquireLatestImage()` 丢掉旧帧；紧致步长零拷贝封装 OpenCV `Mat`，否则逐行复制到复用缓冲区；支持方向/分辨率变化重建。
- **动态帧率**：按状态自动调节处理帧率（空闲/等待低帧率，关键交互阶段高帧率），其余帧在进 OpenCV 前直接丢弃；支持均衡 / 高性能 / 省电三种模式。
- **视觉识别**：HSV 颜色分割、ROI 定位、连通域/投影分析、抗模糊兜底、自适应文字行簇识别、模板匹配工具类（可选，默认不启用）。
- **状态机**：完整的 16 状态有限状态机（初始化 / 校准 / 空闲 / 设置倍率 / 抛竿 / 等待 / 咬钩 / 拉钩 / 拉鱼 / 等待反馈 / 道具奖励 / 结算 / 收尾 / 恢复 / 暂停 / 错误），带状态超时与有限恢复重试。
- **浮漂跟踪与预测点击**：加权线性回归速度估计、边界折返反射、基于延迟补偿 tau 的预测位置、动态安全边距、浮漂静止命中通道；支持多轮连续小游戏，每轮只点击一次、不设轮次上限。
- **延迟补偿**：0–250ms 可调（步进 5ms），界面即时生效；内置延迟估计（请求→提交、手势回调、点击→反馈）。
- **防误触**：单飞手势调度（不并发、不积压、执行前校验状态）、未知界面不点击、安全空白点避开顶部通知区域。
- **校准**：支持自动锚定与手动输入坐标校准，参数持久化到 DataStore。
- **悬浮窗**：可拖动控制面板（开始/暂停/继续/停止、状态、计数、FPS）与可选调试标记层，均带 `FLAG_SECURE` 防止被采集。
- **异常保护**：前台包名校验、Watchdog 捕获断流/卡状态、无障碍断连暂停提示、错误状态可恢复。
- **日志与缓存**：首页可开关日志与调试截图缓存，支持查看日志、查看占用、一键清理日志/调试截图；滚动日志文件有大小与数量上限，调试截图缓存自动只保留最新若干张。
- **参数化**：所有视觉/状态机/点击参数集中在 `app/src/main/assets/config/params.json`。

## 构建与运行

环境：JDK 17、Android SDK 34（设置 `ANDROID_HOME` 或 `local.properties` 的 `sdk.dir`）。Gradle Wrapper 8.7 已随仓库提供。

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

- 也可用 Android Studio 直接打开本目录（Gradle Sync 后运行）。
- `settings.gradle.kts` 同时配置了官方仓库与阿里云镜像，便于在不同网络环境解析依赖。
- 单元测试：`:app:testDebugUnitTest`（报告在 `app/build/reports/tests/testDebugUnitTest/index.html`）。

## 使用步骤

1. 安装并打开 App。
2. 授予权限：悬浮窗权限（可选）→ 无障碍服务（开启本应用的无障碍服务，用于执行点击手势）→ 通知权限（Android 13+ 可选）。
3. 在首页设置延迟补偿、性能模式等参数；首次建议开启“仅识别不点击（观察模式）”与“调试模式”验证识别效果。
4. 点击“开始运行”，在系统弹窗中允许录制屏幕（Android 15+ 可选择共享整个屏幕）。
5. 切到目标界面。悬浮窗/首页显示当前状态与统计；可随时暂停、继续、停止。
6. 后期识别参数可在调试模式/“诊断信息”中观察，按实际画面在 `params.json` 中调整（如颜色阈值、ROI、黄色区最小宽度等）。

## 工程结构

```
.
├── app/src/main/
│   ├── AndroidManifest.xml
│   ├── assets/config/params.json        # 所有可调参数（共享配置）
│   ├── java/com/autofishing/
│   │   ├── AutoFishApp.kt               # 入口，初始化 OpenCV
│   │   ├── capture/                     # 录屏采集服务、授权辅助 Activity
│   │   ├── vision/                      # HSV/投影/连通域/模板匹配/视觉流水线
│   │   ├── tracking/                    # 运动预测、延迟估计
│   │   ├── automation/                  # 状态机、轮次管理、控制器、手势服务、调度、Watchdog
│   │   ├── calibration/                 # 校准数据读写
│   │   ├── overlay/                     # 悬浮窗与调试层
│   │   ├── settings/                    # DataStore 配置
│   │   ├── statistics/                  # 统计与日志
│   │   ├── core/                        # 跨组件共享状态
│   │   └── ui/                          # 主界面（Jetpack AppCompat + View）
│   └── res/                             # 布局、主题、无障碍配置、图标
├── app/src/test/java/com/autofishing/   # JVM 单元测试
├── gradle/wrapper/                      # Gradle Wrapper
├── docs 等本地资料不在仓库中
└── .gitignore                           # 排除构建产物、APK、本地配置、截图/图片等
```

## 参数与调试

- 所有视觉/状态机参数在 `app/src/main/assets/config/params.json`，修改后重新打包即可生效。
- App 首页内置：
  - **诊断信息**：OpenCV 加载状态、已处理帧数、最近识别摘要、最近错误/消息，可一键复制全部诊断及日志尾部；
  - **日志与缓存**：开关日志/调试截图缓存记录；查看日志内容与占用大小；一键清空日志或清除调试截图。
- 倍率检测（模板匹配）为可选/实验性功能，默认关闭；如需使用请自备模板图放入 `app/src/main/assets/templates/`（本仓库不提供任何截图/模板图片）。

## 合规与隐私提示

- 本工具仅做屏幕像素识别与无障碍手势点击，不上传/不收集任何画面或输入数据；所有配置与日志保存在本机应用私有目录。
- 请勿用于违反目标应用服务条款或法律法规的用途。
