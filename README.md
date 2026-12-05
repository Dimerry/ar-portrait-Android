# AR 相片 · Android 客户端

把纸质照片变成动态影像的家庭 AR 相册客户端：相机对准照片，端侧实时识别并锁定，命中后在取景器原位叠加一段随透视变化的视频。

纯原生 Android：CameraX 采集，TraceAR Rust 核心（JNI）做目标识别、6DoF 位姿解算与 SE(3) 滤波，MediaCodec 硬解视频，OpenGL ES 按位姿投影做透视贴图。识别、跟踪与叠加都在端侧完成，不依赖网络；云端素材库、家庭共享、回收站、打印需要连接 ar-portrait 服务端；应用内更新走 GitHub Releases，不依赖服务端。纯本地场景可使用 `offline` 分支的离线版。

---

## 与 ar-portrait 的关系

两个仓库独立开发、独立发版，代码不混放：本仓库不含服务端与 Web 前端代码，ar-portrait 仓库也不含 Android 客户端代码。它们是同一套 AR 相册的两端，职责互补：

| 项目 | 负责 | 能力边界 |
|---|---|---|
| [ar-portrait](https://github.com/Dimerry/ar-portrait) | 服务端 + Web 管理端：账号、作品、媒体、打印、家庭、分享、客户端分发 | 有浏览器播放页（手势/陀螺仪视差），但没有相机采集与端侧跟踪入口，单独部署无法完成「对准照片 → 原位播放」的核心体验 |
| 本仓库 `main` | 设备端 AR 客户端：相机、识别、跟踪、叠加、拍摄、云端相册 | 识别与叠加在端侧完成；云端素材库、家庭、回收站、打印需要连接 ar-portrait |
| 本仓库 `offline` | 离线版：本地照片库 + 本地识别叠加 | 不依赖 ar-portrait，也不需要账号与网络 |

- `main` **需要 ar-portrait 才能获得完整功能**。不接后端时，拍照、录像与本地已有目标的识别仍可用，但无法上传或同步云端素材，家庭、回收站与打印也不可用。
- ar-portrait **需要设备端客户端才能交付核心 AR 体验**。它把素材、匹配与分发能力做成 `/api/v1`、`/api/app/*` 接口，对包括本项目在内的任何客户端开放。
- `offline` 分支是纯本地版本，与 ar-portrait 没有依赖关系；离线版与主线使用不同包名，数据互不相通。

## 功能

| 模块 | 能力 |
|---|---|
| 相机 | CameraX 预览 / 拍照 / 录像；跟随横竖屏；变焦；点按对焦；前后摄切换；闪光灯与手电 |
| 识别 | TraceAR Rust 核心：FAST+BRIEF 多尺度检测、帧间亚像素 patch 跟踪、单应、6DoF 平面位姿与 SE(3) One Euro 滤波；锁定后不再重扫，丢失时每帧最多尝试 4 个目标 |
| 观感 | 6DoF 位姿按相机采集时间戳对齐；渲染线程用滤波速度把位姿外推到显示时刻，四元数做半程 slerp，不再依赖陀螺仪或四边形平滑 |
| 叠加 | MediaCodec 硬解 → SurfaceTexture → OpenGL ES；视频平面四角由 pose+K 透视投影得到；透明背景只画四边形内区域；本地文件直接播，远程地址边下边播 |
| 目标库 | 端侧多目标库（原图 + 行文本索引 + 缩略图 LruCache）；云端素材同步入库；命中即播该目标关联的视频 |
| 拍摄 | 短按拍照；长按录像 20 秒（固定 4:3、录环境音）；动态照片合成（Motion Photo）；上传前自动拆分动态照片、HEIC 转 JPEG |
| 比例 | 成片 1:1 / 2:3 / 3:4 / 16:9，取景框同步；视频导出按比例重编码 |
| 滤镜 | 内置 LUT/曲线滤镜、实时缩略预览、导入 Lightroom `.xmp`；仅拍照模式生效 |
| 扫描模式 | 顶栏一键切换：3:4 竖屏取景、只跑识别与叠加、常亮手电两态（默认关）；拍照模式不绑分析 |
| 上传 | 系统相册多选上传；拍摄队列保存待上传项，重启后仍可补传；上传成功回填云端 id 并入本地目标库 |
| 云端相册 | 登录后端、分页拉取、缩略图/大图缓存、批量同步下载、删除、打印；内置全屏播放器（默认循环、点按暂停） |
| 家庭 | 管理员建家庭、管成员、管家庭相册；成员浏览家庭成员与家庭相册；自己的作品与家人分享分栏展示 |
| 回收站 | 云端作品软删除、单条恢复、清空回收站（永久删除） |
| 升级 | 设置里检查 GitHub Releases 最新版本，下载 APK 并拉起系统安装器，不依赖服务端 |
| 构建 | JDK 17 + Gradle 8.13 + AGP 8.5.2，一键脚本产出签名 APK |

> ⚠️ **打印功能未经实体打印机测试。** 客户端只负责提交打印任务与查看队列，实际出纸链路在 ar-portrait 服务端；发布前没有完成真机打印验证，请先在测试环境确认。

## 技术架构

```
                        ┌──────────────── App（com.dimerry.artrack）────────────────┐
  CameraX Preview ─────►│ GlPreviewView ──► OverlayView（追踪框）                    │
                        │                                                           │
  CameraX Analysis ────►│ TrackerAnalyzer ──► TracearScanner ──JNI──► libtracear.so │
                        │        │          （检测/跟踪 + 6DoF pose + SE(3) 滤波）  │
                        │        └─ TracearPose：按显示时刻外推 ──► 投影四角        │
                        │                                                           │
  MP4 / 云端视频 ──────►│ VideoOverlay ──► MediaCodec ──► SurfaceTexture             │
                        │                                 └──► VideoGlView（GL 贴图）│
                        │                                                           │
  ar-portrait 后端 ◄───►│ Backend ──► TargetSync / CloudAlbum / Family / Trash       │
                        │                └──► TargetStore（端侧目标库）             │
                        └───────────────────────────────────────────────────────────┘
```

- 语言与构建：Java 17、Gradle 8.13、Android Gradle Plugin 8.5.2；minSdk 24（Android 7.0），targetSdk 34
- 相机：CameraX 1.3.4（core / camera2 / lifecycle / video）
- 视觉：TraceAR Rust 核心（`native/`，FAST + BRIEF 检测、帧间亚像素 patch 跟踪、单应、6DoF 平面位姿、SE(3) One Euro 滤波），编译为 `libtracear.so`，经 JNI 直接调用，不经过 WASM/WebView；**APK 不再包含 OpenCV**
- 识别叠加渲染：`TracearPose` 用滤波位姿 + 速度在显示时刻做外推/投影；`OverlayView` 画 pose 投影框，`VideoGlView` 按同一四角做 GL 透视贴图
- 视频渲染：MediaCodec 硬解 + SurfaceTexture（OES 外部纹理）+ OpenGL ES 2.0
- 网络与数据：`HttpURLConnection` + `org.json`，无第三方网络/JSON 库；本地 JSON/行文本索引，无数据库依赖
- 变焦焦距：探测公开相机与厂商隐藏 ID（20/21/60-63），按 `LENS_INFO_AVAILABLE_FOCAL_LENGTHS` + `SENSOR_INFO_PHYSICAL_SIZE` 算 35mm 等效焦距；变焦条只把真实镜头标成 `xxmm`，数字变焦档标 `3×/5×`

## 目录结构

```
.
├── app/
│   ├── build.gradle                版本号、ABI、签名配置
│   └── src/main/
│       ├── AndroidManifest.xml     相机 / 录音 / 网络 / 安装 APK 权限
│       ├── java/com/dimerry/artrack/
│       │   ├── MainActivity.java       相机预览、拍摄、识别调度、主界面
│       │   ├── TrackerAnalyzer.java    CameraX 适配层：Y 平面 + 时间戳 → TraceAR
│       │   ├── TracearPose.java        6DoF pose + SE(3) 速度的渲染期外推/投影
│       │   ├── TracearNative.java      libtracear.so 的 JNI 声明
│       │   ├── TracearScanner.java     目标编译/缓存、逐帧 Y 平面、结果→ScanResult
│       │   ├── TracearSelfTest.java    端侧自检（无需相机/实体照片）
│       │   ├── OverlayView.java        取景框、追踪框绘制
│       │   ├── VideoOverlay.java       叠加视频解码调度与边下边播
│       │   ├── VideoGlView.java        GL 透视贴图（OES 纹理）
│       │   ├── VideoPlayerActivity.java 云端相册内置全屏播放器
│       │   ├── TargetStore.java        端侧目标库（图片 + 索引 + 缩略图）
│       │   ├── TargetSync.java         云端素材 → 本地目标库同步
│       │   ├── Backend.java            ar-portrait API 客户端（登录 / 列表 / 上传）
│       │   ├── UpdateKit.java          GitHub / 自建服务端检查更新与 APK 下载
│       │   ├── CloudAlbumActivity.java 云端相册（同步 / 删除 / 打印 / 播放）
│       │   ├── FamilyActivity.java     家庭与家庭相册
│       │   ├── TrashActivity.java      回收站
│       │   ├── SettingsActivity.java   服务器 / 账号 / 同步 / 上传 / 检查更新
│       │   ├── CaptureQueue.java       已拍未传队列
│       │   ├── MediaPrep.java          动态照片拆分、HEIC 转 JPEG
│       │   ├── MotionPhoto.java        系统相册动态照片合成
│       │   ├── UploadKit.java          系统相册选择与 MIME 推断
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
bash tools/build-apk.sh          # 先编 libtracear.so，再产出 ar-portrait-<versionName>.apk

# 3. 调试构建（Gradle 会自动跑 buildTracearNative；.so 已是最新时跳过）
source tools/env.sh
gradle :app:assembleDebug

# 4. 只编/测 Rust 内核
bash tools/build-tracear.sh
bash tools/test-tracear-host.sh
```

签名文件 `keystore/arportrait-release.jks` 与口令配置在 `.gitignore` 中，不入库；release 构建需要本地自备。

## 变焦与真实镜头焦距

相机层仍是 CameraX。`CameraLensInfo` 会像 PhotonCamera 一样探测公开相机和厂商隐藏 ID（20/21/22/23/60-63），用物理焦距和传感器尺寸算出 35mm 等效焦距：

- 变焦条上真实镜头档显示实际焦距（如 `26mm`、`52mm`），数字变焦档显示 `3×/5×`，不再把裁切倍率伪装成物理焦距。
- 设置 → 拍摄 → **后置镜头** 会列出探测到的全部后置镜头焦距（K20 Pro 实测：`15 / 26 / 52 mm`）。

**限制**：CameraX 的公开相机列表通常只有 `[0, 1]`，无法直接打开厂商隐藏的超广角/长焦；变焦条只会列出当前 CameraX 变焦范围能覆盖的镜头。K20 Pro 的 `15mm` 超广角会显示在设置页，但不会出现在变焦条。要像 PhotonCamera 一样直接切换三个物理镜头，需要把相机层从 CameraX 迁到 Camera2。

## 安装与使用

### 从 GitHub Releases 下载

1. 打开 [Releases](https://github.com/Dimerry/ar-portrait-Android/releases/latest)，下载最新的 `ar-portrait-<版本>.apk`（当前 `ar-portrait-1.2.0.apk`）。
2. 在手机上允许「安装未知应用」，完成安装。
3. 首次启动授予相机权限；需要录像/动态照片时再授予麦克风权限。

### 其他安装方式

- 本地构建：`bash tools/build-apk.sh` 产出 `ar-portrait-<versionName>.apk`。
- ADB：`adb install -r ar-portrait-1.2.0.apk`。

1. 主操作行左「相册」：打开系统照片选择器，选一张纹理丰富的照片（海报、书封、带图案的卡片），可再选 1 段视频；开启动态照片时会同时录一段 1080p 短片并合成为系统相册可识别的动态照片。上传前自动拆出主图与内嵌视频，上传完直接加入本地目标库。
2. 短按快门拍一张；**长按快门录像**，最长 20 秒、固定与照片一致的 4:3 比例，并录制环境音。录制中内圆缩小、外环放大，外环从 12 点方向顺时针以绿色进度填充；目标识别暂停，顶栏直接显示录制时间，松手即保存到系统相册。
3. 相机页跟随手机横竖屏旋转，照片和视频按实际拍摄方向保存。拍摄完成的照片/视频只存系统相册与待上传队列，**上传云端后才加入本地目标库**；拍照后可在设置里「上传照片」补传。
4. 相机自动开始识别，对准照片即可；顶部状态显示「目标序号 · 内点数/fps · 搜索中/丢失」，点状态文字展开详细指标。
5. **点屏幕任意位置重新对焦**（近距离/弱光下必须对焦）。
6. 想要云端素材与视频，点顶栏「云」图标登录后端并同步素材库；同步会下载照片和已转码完成的视频；失败项会提示数量，再次同步只补缺失/失败项。
7. 云端相册里点照片的「播放视频」使用应用内全屏视频层，默认循环，点画面暂停/继续；竖屏视频被重复旋转时会自动纠正。
8. 云端相册中自己的作品排在前面；家庭成员添加的作品单独排在后面，分栏「家人分享」（只能由作者本人删除）。
9. 云端相册下方有「回收站」入口：删除改为移入回收站，可单条恢复或清空（清空为永久删除）。

本地库里没有的目标需要先「同步目标库」把云端作品下载到本地；识别、锁定与播放全部在端侧完成，不依赖服务端模型。

## TraceAR Rust 内核与 6DoF 渲染（1.2.1-exp8）

目标识别与位姿全部由 [TraceAR](https://github.com/CagKebabi/TraceAR) 的 Rust 核心完成：编译成 `libtracear.so`，由 JNI 直接调用，**不经过 WASM/WebView**，APK 已移除 OpenCV 与全部旧追踪代码。

- **组成**：`native/tracear-core/` 是上游 0.2.1 的原样拷贝（MIT）；`native/src/lib.rs` 只做 JNI 类型转换；`TracearScanner` 负责目标编译/缓存与逐帧 Y 平面；`TracearPose` 负责 6DoF 渲染期外推；`OverlayView`/`VideoGlView` 只消费投影后的四角。
- **目标编译**：同步/上传入库后，后台把目标图缩到 640 长边编译成 `.tracear`，缓存到 `files/targets/.tracear/<文件>.<长度>.<mtime>.s640.tracear`；目标库版本变化自动重建，旧缓存自动清理。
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

## 后端接口

客户端只调用 ar-portrait 的公开接口，前缀 `/api/v1`；写操作需带 `X-CSRF-Token`（登录响应体返回），会话 Cookie 名为 `ar_sid`。

| 分组 | 端点 |
|---|---|
| 认证 | `POST /auth/login`、`GET /auth/me` |
| 作品 | `GET /items`、`POST /items`、`DELETE /items/{id}`、`POST /items/{id}/restore`、`POST /items/trash/empty`、`GET /items/stats`、`POST /items/{id}/print` |
| 媒体 | `POST /media?name=`、`GET /f/{name}`（支持 Range） |
| 家庭 | `GET/POST /families`、`GET/POST/DELETE /families/{id}/members`、`GET/POST/DELETE /families/{id}/items` |
| 用户 | `GET /users` |

客户端更新默认不经过服务端：设置页读取 GitHub `releases/latest`，下载 Release 里的 APK 资产后交给系统安装器。需要从自建 ar-portrait 升级时，构建时用 `AR_UPDATE_FEED_URL` 指向 `/api/app/latest`，见「发布与更新」。

服务器地址支持 `http://` 与 `https://`。为方便自建/局域网环境使用自签名证书，客户端放行了 HTTPS 证书校验失败（含主机名校验），**公网部署请自行收紧为只信任自有 CA**。

## 发布与更新

### 默认：GitHub Releases

- 发布：在 `main` 上打 `v<versionName>` tag，创建 GitHub Release，附签名的 `ar-portrait-<versionName>.apk`。
- Release 附件只用正式版本号（如 `ar-portrait-1.2.0.apk`、`ar-portrait-offline-1.2.0.apk`）；实验包 `-exp<N>` 只用于自建测试，不进 Release。
- 更新：设置 →「检查更新」读取 GitHub Releases API，取最新 Release 的第一个 `.apk` 资产下载并安装；无需登录 ar-portrait。

### 改为自建 ar-portrait 更新源（开发迭代）

自建部署时可以让测试机直接从自己的服务端升级。更新源是构建期参数，默认 GitHub：

```bash
# 方式一（推荐）：环境变量，交给签名构建脚本
AR_UPDATE_FEED_URL=http://192.168.1.10:8090/api/app/latest \
  bash tools/build-apk.sh

# 方式二：在 gradle.properties 写入同一属性，再用 Android Studio / Gradle 构建
# AR_UPDATE_FEED_URL=http://192.168.1.10:8090/api/app/latest
```

服务端准备：

1. 把 APK 放进 ar-portrait 数据目录的 `releases/`（容器内为 `/data/releases`）。
2. 以管理员身份登记版本（需登录会话与 `X-CSRF-Token`）：

   ```bash
   curl -X POST http://192.168.1.10:8090/api/v1/app/releases \
     -H "Cookie: ar_sid=<会话>" -H "X-CSRF-Token: <csrf>" \
     -H "Content-Type: application/json" \
     -d '{"versionCode":62,"versionName":"1.2.0","fileName":"ar-portrait-1.2.0.apk","notes":"开发版","minSupportedVersionCode":0}'
   ```

3. 客户端读取 `/api/app/latest`，自动识别 `versionCode` 格式；`downloadUrl` 为相对路径时会按更新源的主机名补全。

只想快速迭代时，也可以在没有激活版本的情况下写 `releases/latest.json` 作为兜底（字段与旧接口一致：`versionCode`、`versionName`、`file`、`size`、`sha256`、`notes`、`minSupportedVersionCode`）。

- 打印：客户端只提交打印任务，打印链路在服务端，且未经实体打印机验证。

## 已知问题

> 本节写在 `main` 上，说明**实验分支（`experimental`）已修复、但主线尚未包含**的问题，以及主线当前仍存在的已知限制。
> 约定：代码改动一律先提交、推送到 `experimental` 并验证，`main` 只通过合并实验分支更新；
> 实验分支每修好一个影响主线用户的问题，就立即在本节「实验分支已修复」补一行（问题、影响、修复对应的实验版本如 `1.2.1-exp1` 或提交），
> 随实验分支合入 `main` 后再移除。README 等纯文档更新可直接提交到 `main`（不算代码改动）。

### 尚未修复 / 已知限制

- **静止场景偶发视频闪烁**：目标静止时叠加视频偶尔闪一下。旧编号 `exp120` 试过“周期性重触发对焦 + 状态栏迟滞 + 视频保持 520ms”，实测无改善且副作用明显，已回滚（`exp121` = `exp119`，旧全局编号），根因尚未定位。
- **远距离 / 小目标**：目标只占画面宽 12%~15% 时锁定率明显下降，弱光、强运动模糊下更容易丢锁。
- **打印**：客户端只提交打印任务，出纸取决于服务端与打印机，未在多种机型上验证。
- **自签名 HTTPS**：设置默认允许 HTTP 和自签名证书（方便自建/局域网）；公网使用请关闭，只信任自有 CA。
- **动态照片**：依赖设备编码器与系统相册兼容性，部分机型可能无法识别。

### 实验分支已修复、主线尚未包含

当前 `main` 与 `experimental` 的代码一致，暂无领先主线的修复。

以后每修一项按下面格式追加，合入 `main` 后删除该行：

| 问题 | 影响 | 修复（实验构件 / 提交） |
|---|---|---|
| <问题描述> | <触发条件 / 影响范围> | `1.2.1-exp<N>` / `<提交>` |

### 想先试最新功能与修复？可以基于实验分支自行构建

如果希望使用 `experimental` 上的最新功能与修复，并且**已备份全部数据**（云端配置、本地目标库 `files/targets`、keystore 与口令，以及服务端数据），可以自行构建安装实验版；实验分支允许 rebase / force-push / reset，不保证可编译或数据兼容：

```bash
git clone https://github.com/Dimerry/ar-portrait-Android.git
cd ar-portrait-Android
git checkout experimental

# 首次需要准备工具链
bash tools/setup-android-build.sh

# 签名：keystore 与口令不入库，需自备；如持有发布 keystore 则与正式包同源
export AR_STORE_PASSWORD='你的口令'
bash tools/build-apk.sh   # 产出 ar-portrait-<versionName>.apk
adb install -r ar-portrait-<versionName>.apk
```

- 覆盖安装前先备份；用发布 keystore 签名可直接覆盖安装，自签名则需先卸载正式包。
- 实验版本号 = 主线版本 + `0.0.1` 并带 `-exp<N>`（主线 `1.2.0` → `1.2.1-exp1`、`1.2.1-exp2`……，`N` 每个版本从 1 开始），文件名沿用该版本号；仅供自建尝鲜，不承接正式发布。

## 分支与版本

| 分支 | 定位 | 规则 |
|---|---|---|
| `main` | 稳定发布线 | 可发布的代码；完整云端功能需连接 ar-portrait；每次发版在 main 上打 `v<versionName>` 标签；**不接受直接提交或推送**，只通过合并验证过的实验分支更新 |
| `experimental` | 实验分支 | 所有代码改动先提交并推送到这里；用于验证性/破坏性改动（新匹配与跟踪算法、渲染管线、交互重构）；允许 rebase / force-push / reset，不保证可编译或数据兼容，不承接发布；验证通过后再合回 main |
| `offline` | 离线版产品线 | 独立发版（0.1.x），去掉账号、云端相册、上传与打印，只用本地照片库与本地叠加；不依赖 ar-portrait |

> 例外：README 等文档更新可直接提交到 `main`（不含代码）。

主线版本 **1.2.0**（versionCode 62）；当前实验构建 **1.2.1-exp8**（versionCode 70）。包名 `com.dimerry.artrack`，ABI `arm64-v8a` / `armeabi-v7a`。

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