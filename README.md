# AR 相片 · Android 离线版

把纸质照片变成动态影像的本地 AR 相册：相机对准实体照片，端侧实时识别并锁定，命中后在取景器原位叠加一段随透视变化的视频。

这是 `ar-portrait-Android` 的 **离线版**（`offline` 分支）。识别、跟踪、叠加、照片库、目标库都在手机本地完成，**不依赖 ar-portrait 服务端，不需要账号，不需要云端同步**；核心 AR 功能可离线使用。应用内「检查更新」走 GitHub Releases，仅在主动检查/下载更新时需要网络。

> **1.3.1 是离线版当前发布。** `offline` 分支此后仅做有限维护（兼容性与严重问题修复，不保证持续功能更新）。需要与 ar-portrait 服务端配合的云端相册/家庭/打印等功能，请改用 [PhotonCamera-ar-portrait](https://github.com/Dimerry/PhotonCamera-ar-portrait)；`ar-portrait-Android` 主线（已归档为 `archive/main`）1.3.0 已是最后一个版本。

---

## 分支与归档

- **`offline`（默认分支）**：纯本地离线版，1.3.1 起继续做有限维护与发布。
- **`archive/main`**（原 `main`）：主线 1.3.0 的收尾版本，已冻结、不再合并；归档标签 `archive-main-1.3.0-20261209`。
- **`archive/experimental`**（原 `experimental`）：主线实验分支，2026-12-06 起冻结；归档标签 `archive-experimental-20261209`。
- 两个归档分支都已开启分支保护：禁止直接 push、force push 和删除，只能通过 PR 合并；标签在 GitHub 上可直接下载对应源码 zip/tar。
- 归档分支不会合并进 `offline`，也不再更新。

## 离线版特点

- **纯本地**：照片、视频、识别目标、回收站数据都保存在应用私有目录；无登录、无服务器地址、无云端相册。
- **本地照片库**：从系统相册导入照片（可同时选 1 张照片 + 1 段视频配对），作为本地识别目标。
- **本地视频配对**：在照片大图里为照片匹配/更换叠加视频，或直接播放已配对视频。
- **本地回收站**：误删的照片可移入回收站，支持恢复或彻底删除；条目默认保留 30 天，到期自动清理。
- **离线识别叠加**：TraceAR Rust 核心在端侧完成检测、跟踪、6DoF 位姿与透视叠加，不依赖网络和服务端模型。
- **与主线数据隔离**：离线版包名为 `com.dimerry.artrack.offline`，应用名「AR相片离线版」，与 `main` 版本可并存但数据不互通。

### 相比主线（`main`）舍弃的功能

离线版刻意去掉了所有依赖 ar-portrait 服务端的能力，数据只保存在本机：

- **云端存储/同步**：无云端相册、无云端素材库、无登录后端、无服务器地址配置；不支持把照片/视频上传到服务端，也不支持从服务端同步目标库/素材。
- **账号与家庭**：无账号登录、无家庭组、无成员管理、无家人作品共享。
- **云端回收站**：不使用服务端回收站；改为本地回收站（仅本机数据）。
- **分享**：无服务端分享链接/二维码等分享能力（分享依赖 ar-portrait 服务端）。
- **打印**：无云端打印任务提交与队列查看（打印链路依赖 ar-portrait 服务端）。
- **远程视频播放**：不从远程地址边下边播；叠加视频来自本地文件。

## 功能

| 模块 | 能力 |
|---|---|
| 相机 | CameraX 预览 / 拍照 / 录像；跟随横竖屏；变焦；点按对焦；前后摄切换；闪光灯与手电 |
| 识别 | TraceAR Rust 核心：FAST+BRIEF 多尺度检测、帧间亚像素 patch 跟踪、单应、6DoF 平面位姿与 SE(3) One Euro 滤波；锁定后不再重扫，丢失时每帧最多尝试 4 个目标 |
| 观感 | 6DoF 位姿按相机采集时间戳对齐；渲染线程用滤波速度把位姿外推到显示时刻，四元数做半程 slerp，不再依赖陀螺仪或四边形平滑 |
| 叠加 | MediaCodec 硬解 → SurfaceTexture → OpenGL ES；视频平面四角由 pose+K 透视投影得到；透明背景只画四边形内区域；叠加本地视频文件 |
| 本地照片库 | 从系统相册导入照片作为识别目标（支持照片+视频配对）；浏览、查看大图、长按多选移至回收站 |
| 本地目标库 | 端侧多目标库（原图 + 行文本索引 + 缩略图 LruCache）；导入后即可参与识别；命中即播该目标关联的视频 |
| 拍摄 | 短按拍照；长按录像 20 秒（固定 4:3、录环境音）；动态照片合成（Motion Photo）；HEIC/动态照片相关媒体处理 |
| 比例 | 成片 1:1 / 2:3 / 3:4 / 16:9，取景框同步；视频导出按比例重编码 |
| 滤镜 | 内置 LUT/曲线滤镜、实时缩略预览、导入 Lightroom `.xmp`；仅拍照模式生效 |
| 扫描模式 | 顶栏一键切换：3:4 竖屏取景、只跑识别与叠加、常亮手电两态（默认关）；拍照模式不绑分析 |
| 回收站 | 本地照片移入回收站后可恢复或彻底删除；默认保留 30 天，过期自动清理 |
| 升级 | 设置里检查 GitHub Releases 最新版本，下载 APK 并拉起系统安装器；仅此操作需要网络 |
| 构建 | JDK 17 + Gradle 8.13 + AGP 8.5.2，一键脚本产出签名 APK |

## 技术架构

```
                        ┌──────────────── App（com.dimerry.artrack.offline）─────────┐
  CameraX Preview ─────►│ GlPreviewView ──► OverlayView（追踪框）                    │
                        │                                                           │
  CameraX Analysis ────►│ TrackerAnalyzer ──► TracearScanner ──JNI──► libtracear.so │
                        │        │          （检测/跟踪 + 6DoF pose + SE(3) 滤波）  │
                        │        └─ TracearPose：按显示时刻外推 ──► 投影四角        │
                        │                                                           │
  本地 MP4 视频 ───────►│ VideoOverlay ──► MediaCodec ──► SurfaceTexture             │
                        │                                 └──► VideoGlView（GL 贴图）│
                        │                                                           │
  本地照片库/目标库 ────►│ PhotoDb / PhotoLibrary / PhotoView / Trash                 │
                        │                └──► TargetStore（端侧目标库）             │
                        └───────────────────────────────────────────────────────────┘
```

- 语言与构建：Java 17、Gradle 8.13、Android Gradle Plugin 8.5.2；minSdk 24（Android 7.0），targetSdk 34
- 相机：CameraX 1.3.4（core / camera2 / lifecycle / video）
- 视觉：TraceAR Rust 核心（`native/`，FAST + BRIEF 检测、帧间亚像素 patch 跟踪、单应、6DoF 平面位姿、SE(3) One Euro 滤波），编译为 `libtracear.so`，经 JNI 直接调用，不经过 WASM/WebView；**APK 不再包含 OpenCV**
- 识别叠加渲染：`TracearPose` 用滤波位姿 + 速度在显示时刻做外推/投影；`OverlayView` 画 pose 投影框，`VideoGlView` 按同一四角做 GL 透视贴图
- 视频渲染：MediaCodec 硬解 + SurfaceTexture（OES 外部纹理）+ OpenGL ES 2.0
- 本地数据：`PhotoDb`（SQLite 本地照片库）+ `TargetStore`（端侧目标库/回收站，文件+索引），无服务端依赖

## 目录结构

```
.
├── app/
│   ├── build.gradle                版本号、ABI、签名配置
│   └── src/main/
│       ├── AndroidManifest.xml     相机 / 录音 / 安装 APK 权限
│       ├── java/com/dimerry/artrack/
│       │   ├── MainActivity.java       相机预览、拍摄、识别调度、主界面
│       │   ├── TrackerAnalyzer.java    CameraX 适配层：Y 平面 + 时间戳 → TraceAR
│       │   ├── TracearPose.java        6DoF pose + SE(3) 速度的渲染期外推/投影
│       │   ├── TracearNative.java      libtracear.so 的 JNI 声明
│       │   ├── TracearScanner.java     目标编译/缓存、逐帧 Y 平面、结果→ScanResult
│       │   ├── TracearSelfTest.java    端侧自检（无需相机/实体照片）
│       │   ├── OverlayView.java        取景框、追踪框绘制
│       │   ├── VideoOverlay.java       叠加视频解码调度与本地播放
│       │   ├── VideoGlView.java        GL 透视贴图（OES 纹理）
│       │   ├── VideoPlayerActivity.java 本地视频全屏播放器
│       │   ├── PhotoLibraryActivity.java 本地照片库（导入 / 浏览 / 多选）
│       │   ├── PhotoViewActivity.java  照片大图（播放/匹配视频、移入回收站）
│       │   ├── PhotoDb.java            本地照片库数据库（SQLite）
│       │   ├── PhotoImport.java        从系统相册导入照片（解码/EXIF/文件名）
│       │   ├── TargetStore.java        端侧目标库与本地回收站
│       │   ├── TrashActivity.java      回收站（恢复 / 彻底删除）
│       │   ├── SettingsActivity.java   本地设置 / 检查更新 / 自检
│       │   ├── UpdateKit.java          GitHub Releases 检查更新与 APK 下载
│       │   ├── UploadKit.java          本地媒体类型识别
│       │   ├── MediaPrep.java          动态照片拆分、HEIC 转 JPEG
│       │   ├── MotionPhoto.java        系统相册动态照片合成
│       │   └── ...                     崩溃日志、图标、对话框等 UI 工具
│       └── res/                    图标、主题、FileProvider 路径
├── native/                         TraceAR Rust 核心 + JNI（见 native/README.md）
│   ├── tracear-core/               上游 0.2.1（MIT，保持未修改）
│   ├── src/lib.rs                  JNI 导出：编译标记、Y 平面处理、37 doubles 结果
│   └── tests/.../TracearHostSmoke.java  桌面 JNI 冒烟
├── tools/
│   ├── setup-android-build.sh      幂等安装 JDK 17 / SDK 34 / Gradle 8.13
│   ├── env.sh                      固定工具链环境变量
│   ├── build-tracear.sh            Rust → arm64-v8a/armeabi-v7a .so
│   ├── test-tracear-host.sh        桌面 JNI + 合成帧回归
│   └── build-apk.sh                一键构建签名 APK（先编 native）
├── keystore/                       签名材料（本地，不入库）
└── README.md
```

## 构建

依赖 JDK 17、Android SDK 34、Gradle 8.13；构建 TraceAR 内核还需要 Rust（`rustup target add aarch64-linux-android armv7-linux-androideabi`）和 NDK（`tools/env.sh` 固定位置）。`tools/setup-android-build.sh` 会把 Android 工具链装到固定目录，已存在的部分自动跳过。

```bash
# 1. 首次准备工具链
bash tools/setup-android-build.sh

# 2. 构建签名包（口令不落盘，可用环境变量或 keystore/keystore.properties）
export AR_STORE_PASSWORD='你的口令'
bash tools/build-apk.sh          # 先编 libtracear.so，再产出 ar-portrait-offline-<versionName>.apk

# 3. 调试构建（Gradle 会自动跑 buildTracearNative；.so 已是最新时跳过）
source tools/env.sh
gradle :app:assembleDebug

# 4. 只编/测 Rust 内核
bash tools/build-tracear.sh
bash tools/test-tracear-host.sh
```

签名文件 `keystore/arportrait-release.jks` 与口令配置在 `.gitignore` 中，不入库；release 构建需要本地自备。

## 安装与使用

### 从 GitHub Releases 下载

1. 打开 [Releases](https://github.com/Dimerry/ar-portrait-Android/releases/latest)，下载最新的 `ar-portrait-offline-<版本>.apk`（当前 `ar-portrait-offline-1.3.1.apk`）。
2. 在手机上允许「安装未知应用」，完成安装。
3. 首次启动授予相机权限；需要录像/动态照片时再授予麦克风权限。

### 其他安装方式

- 本地构建：`bash tools/build-apk.sh` 产出 `ar-portrait-offline-<versionName>.apk`。
- ADB：`adb install -r ar-portrait-offline-1.3.1.apk`。

### 使用流程

1. **导入目标照片**：点主界面左侧「相册」进入本地照片库，导入系统相册里的照片。可一次选择「1 张照片 + 1 段视频」配对；导入后的照片会进入本地目标库，用于识别。
2. **匹配叠加视频**：在照片库点开照片大图，可「播放视频 / 匹配视频 / 更改视频」。匹配后，相机识别到这张照片时会原位叠加对应视频。
3. **拍摄**：短按快门拍照；**长按快门录像**（最长 20 秒，固定 4:3，录环境音）。拍摄结果保存到系统相册；需要作为识别目标时，再从照片库导入。
4. **识别与叠加**：相机页会自动识别本地目标库中的照片。对准照片即可看到叠加视频；顶部状态显示识别状态，点状态文字可展开详细指标。
5. **对焦**：点屏幕任意位置可重新对焦（近距离/弱光下建议手动对焦）。
6. **管理**：照片库支持长按多选移至回收站；回收站可恢复或彻底删除，条目默认保留 30 天。
7. **设置**：可切换动态照片、追踪框显示方式、背景主题；也可重载/清除本地目标库、检查更新、运行 TraceAR 自检、查看错误日志。

离线版不包含登录、云端相册、家庭共享、上传同步、云端打印等服务端功能。

## TraceAR Rust 内核与 6DoF 渲染

目标识别与位姿全部由 [TraceAR](https://github.com/CagKebabi/TraceAR) 的 Rust 核心完成：编译成 `libtracear.so`，由 JNI 直接调用，**不经过 WASM/WebView**，APK 已移除 OpenCV 与全部旧追踪代码。

- **组成**：`native/tracear-core/` 是上游 0.2.1 的原样拷贝（MIT）；`native/src/lib.rs` 只做 JNI 类型转换；`TracearScanner` 负责目标编译/缓存与逐帧 Y 平面；`TracearPose` 负责 6DoF 渲染期外推；`OverlayView`/`VideoGlView` 只消费投影后的四角。
- **目标编译**：导入目标后，后台把目标图缩到 640 长边编译成 `.tracear`，缓存到 `files/targets/.tracear/<文件>.<长度>.<mtime>.s640.tracear`；目标库版本变化自动重建，旧缓存自动清理。
- **逐帧路径**：扫描模式直接请求 **640×480** 分析流；CameraX 的 direct Y 平面经 `nativeProcessYBuffer` 零拷贝进 Rust，旋转/灰度在**同一遍**里完成，不再先建未旋转灰度图再 `rotate()`。检测/跟踪、单应、6DoF pose 与 SE(3) 滤波都在 Rust 里完成，返回每目标 37 个 double（status、单应、内点/质量、滤波/原始 pose、速度/角速度/群延迟、焦距比）。
- **渲染路径（与 Web 对齐的增稳链）**：`TracearPose` 按分析帧交付时刻缓存 pose，每个 vsync **只调用一次** `poseAt`：
  1. 用 RAW 连续帧的瞬时位移做 EMA，驱动 filtered/raw 混合（静止时噪声不会把 alpha 顶起来）；
  2. 位姿误差自适应向 raw 追平；
  3. 线速度死区 + 最大 0.2 标记宽的外推；
  4. 四元数半程 slerp 做渲染侧 glide；
  5. 用 `focalRatio + 帧尺寸` 把标记平面四角投影到 View。
  视频和追踪框都吃这个 pose 投影。**旧的 QuadSmoother、陀螺仪预测、单应四边形链路已全部删除。**
- **调度**：`maxTracked=1`（一张照片播放一段视频），丢失时每帧最多尝试 4 个目标；命中即锁定该目标并加载视频。分析线程抬到 `THREAD_PRIORITY_DISPLAY`，避免 CV 被 UI/解码挤到小核。
- **自检**：设置 → 关于 → **TraceAR 自检**，生成纹理 → 编译 `.tracear` → 合成帧 → 调真实 `.so`，同时显示单应与 6DoF pose 投影误差。

真机实测（Redmi K20 Pro，Android 11，arm64-v8a）：

| 项目 | 结果 |
| --- | --- |
| 自检（480×360 标记，960×720 帧） | 单应误差 **0.49 px**，**6DoF pose 投影误差 0.42 px**，检测 28.8 ms |
| 真机相机（打印照片，640×480 输入，480×640 输出，1 个目标） | 稳定 `tracked`，内点 17–23，native **4.6–11 ms**（中位约 7 ms），整帧 5–12 ms |
| 优化前（600×800 输出） | native 7.6 ms，整帧 9–14 ms |
| 真机叠加 | 测试视频按 pose 投影的透视四边形播放，追踪框与画面同步 |
| 桌面 JNI 合成序列 | 首帧 0.5 px；跟踪帧 2–3 ms，误差 < 1 px |
| APK 体积 | 42 MB → **5.6 MB**（移除 OpenCV） |

**性能说明**：Web SDK 默认 640 长边、Y 平面 transfer + wasm SIMD；Android 现在也用 640，并改成 direct buffer + 单遍旋转，但仍有 JNI 边界、CameraX 旋转/灰度转换和手机 CPU 调度差异。Web README 的 2.5 ms 是 worker 内 CV 时间；Android 同分辨率 native 约 5–8 ms，属于可接受但仍未完全追平的差距。`TRACEAR_CPU=cortex-a76` 可做本地 codegen 实验，但默认不按特定 CPU 编译，以免在老 ARMv8 设备上生成不兼容指令。

**已知限制**：当前位姿投影以「标记宽 = 1」为物理单位，不输出米制尺度；真实打印照片的完整回归（直接用原图文件编译目标，而不是用相机画面裁剪验证）建议再跑一轮；首次把大目标库编译成 `.tracear` 有一次性的后台开销；只打包 `arm64-v8a` / `armeabi-v7a`。

## 位姿/坐标约定

- object 坐标：标记中心为原点，X 右、Y 上、Z 指向观察者；标记宽 = 1。
- camera 坐标：OpenCV 约定，X 右、Y 下、Z 前；`poseT.z > 0` 才是可见目标。
- 渲染投影：`u = fx * x / z + cx`，`v = fy * y / z + cy`；`fx = fy = focalRatio * 长边`，主点在帧中心。
- 前端摄像头分析帧不镜像，显示时翻转 x；后置不翻转。
- 分析帧时间戳统一到 `elapsedRealtime`；渲染循环按当前 `elapsedRealtime` 外推。

## 发布与更新

- **默认更新源**：GitHub Releases（`https://api.github.com/repos/Dimerry/ar-portrait-Android/releases/latest`）。设置 →「检查更新」读取最新 Release 的 `.apk` 资产，下载后由系统安装器安装。
- **发布**：在 `offline` 分支上打 `v<versionName>` tag，创建 GitHub Release，附签名的 `ar-portrait-offline-<versionName>.apk`（如 `ar-portrait-offline-1.3.0.apk`）。
- **构建时可覆盖更新源**：如需自建更新源，可用 `AR_UPDATE_FEED_URL` 指定（支持 GitHub Releases JSON 或自建 `{"versionCode":...}` 格式）。离线版核心功能不依赖该能力。

## 已知问题

> 1.3.1 是离线版当前发布，后续仅做有限维护。以下限制不再修复；需要与 ar-portrait 服务端配合的完整客户端请改用 [PhotonCamera-ar-portrait](https://github.com/Dimerry/PhotonCamera-ar-portrait)。

- **静止场景偶发视频闪烁**：目标静止时叠加视频偶尔闪一下，根因尚未定位。
- **远距离 / 小目标**：目标只占画面宽 12%~15% 时锁定率明显下降，弱光、强运动模糊下更容易丢锁。
- **动态照片**：依赖设备编码器与系统相册兼容性，部分机型可能无法识别。

## 更新记录

### 1.3.1

- 视频方向改为「以配对照片为参照的内容匹配」：iPhone 动态照片、荣耀横版动态照片/横版视频不再被错误旋转 90°；配错素材时按照片方向硬约束，不会乱转。
- 扫描模式适配挖孔屏：全屏预览可以画进挖孔区域，不再留顶部黑边。
- 目标移出取景器后叠加视频立即隐藏（空分析结果也会交付给 UI），不再残留播放；另加跟踪质量门限，避免背景误锁把视频钉在屏幕上。

## 版本

- 离线版 **1.3.1**（versionCode 84，`offline` 分支，有限维护）。
- 包名 `com.dimerry.artrack.offline`，应用名「AR相片离线版」。
- ABI：`arm64-v8a` / `armeabi-v7a`。
- 主线（`archive/main`）1.3.0 已收尾；后续配合 ar-portrait 服务端请使用 [PhotonCamera-ar-portrait](https://github.com/Dimerry/PhotonCamera-ar-portrait)。

## 开源项目与参考

| 项目 | 用途 | 许可证 |
|---|---|---|
| [CameraX](https://developer.android.com/jetpack/androidx/releases/camera) | 相机预览、拍照、录像与分析 | Apache-2.0 |
| [TraceAR](https://github.com/CagKebabi/TraceAR) | Rust 目标跟踪、6DoF pose、SE(3) 滤波 | MIT |
| [AndroidX Activity](https://developer.android.com/jetpack/androidx/releases/activity) | Activity 与系统照片选择器 | Apache-2.0 |
| [AndroidX ExifInterface](https://developer.android.com/jetpack/androidx/releases/exifinterface) | 拍摄方向与 EXIF 读取 | Apache-2.0 |
| [Gradle](https://gradle.org/) / [AGP](https://developer.android.com/build) | 构建与打包 | Apache-2.0 |

## 许可证

本项目以 MIT 许可证开源，见 [LICENSE](LICENSE)。APK 内含 AndroidX（Apache-2.0）、TraceAR（MIT）等第三方组件，分别遵循其许可证。
