# 电视端「扫码传图」（免装 App / 兼容 iPhone）实现计划

## 目标与背景

当前 `aves-tv` 已实现 Android 手机端 App 推送与极致的电视端性能表现（Release APK `118 KB`、`241` DEX 类、无头后台常驻 `5.46 MB` PSS）。但对于 **iPhone 用户** 或 **临时来访的家人/朋友**，存在两大门槛：
1. iPhone 没有原生 App，若上架 App Store / TestFlight 需支付 $99/年 且流程重；
2. 即使 Android 访客，也往往不愿为传几张照片专门装一个 APK。

事实上，现有架构已具备 80% 基础：
- [api.js](../web/api.js) 已支持在 `http://` 打开时自动使用 `location.origin` 作为接口基址；
- [phone.html](../web/phone.html) 已内置非原生（`!native`）浏览器选图与批量顺序上传流程；
- [StreamingHttpServer.kt](../protocol/src/main/kotlin/com/avestv/protocol/StreamingHttpServer.kt) 已支持 HTTP/1.1 Keep-Alive、CORS、Private Network Access 与流式上传。

**本计划的目标**：在不引入任何第三方依赖、不破坏现有 Android 手机 App、不增加电视无头后台常驻内存的前提下，让电视端直接通过内置 HTTP 服务托管传图网页，并在电视主界面展示清晰二维码，实现 **「iPhone / Android 相机扫码 → 浏览器直接多选上传 → 电视 Aves 实时显示」**。

---

## 整体架构与数据流

```mermaid
sequenceDiagram
    participant TV_UI as 电视 :ui 进程 (WebView tv.html)
    participant TV_SVC as 电视常驻服务 (com.avestv.tv :53319)
    participant Phone as iPhone Safari / 任意手机浏览器
    participant Aves as 电视端原版 Aves

    TV_SVC->>TV_UI: Messenger 推送 state (含 lanUrls)
    TV_UI->>TV_UI: qr.js 本地渲染矢量 SVG 二维码 (0 后台开销)
    Phone->>TV_UI: 相机 / 微信扫码识别 http://192.168.x.x:53319/
    Phone->>TV_SVC: GET / (及 app.css, api.js)
    TV_SVC-->>Phone: 从 APK assets/ 直接流式返回 phone.html (不暴露 tv.html)
    Phone->>TV_SVC: GET /api/v1/info & GET /api/v1/albums
    TV_SVC-->>Phone: 返回电视名、剩余空间与已有相册列表
    Phone->>Phone: 多选照片 → 逐张 Canvas 4K/EXIF 优化并立即释放内存
    Phone->>TV_SVC: POST /api/v1/albums/{album}/upload (HTTP/1.1 Keep-Alive)
    TV_SVC->>Aves: 写入 Pictures/TVAlbums 并触发 MediaStore 同步
    TV_SVC-->>Phone: 200 OK + 刷新缩略图 (带 ETag/304)
```

---

## 需要用户确认的决策

> [!IMPORTANT]
> 以下 3 个产品与安全细节建议在开发前确认（均已给出推荐默认值）：

1. **是否开启局域网扫码免密（默认）还是追加一次性访问口令？**
   - **推荐（方案 A）**：保持与现有局域网 API 一致的**免密直连**（`http://192.168.x.x:53319/`），URL 最短（~27 字符，QR Version 2–3 极易在客厅 3 米外扫出），符合家庭私密 Wi-Fi 场景。
   - **可选（方案 B）**：URL 带短 Token（如 `http://192.168.x.x:53319/?k=a9f3c2`），重启轮换，仅校验写操作（上传/删除）。若用于民宿/门店等公共 Wi-Fi 建议选 B。
2. **微信内置浏览器扫码 vs 系统相机扫码**
   - iPhone **系统相机**扫码会直接跳 Safari，体验最完整（原生多选相册 + HEIC 自动转 JPEG）。
   - **微信扫一扫**打开局域网 `http://` 页面在部分机型上会受限或无法选原图。计划在网页检测到 `MicroMessenger` UA 时，在顶部展示轻量提示条「建议点右上角 → 在 Safari/浏览器中打开以获得最佳批量传图体验」。
3. **浏览器端「4K 兼容优化」是否默认开启？**
   - **推荐默认开启**：勾选时前端用 `createImageBitmap` + `<canvas>` 逐张将超大图（如 iPhone 48MP / 12MP HEIC/JPEG）缩放到长边 `≤ 3840px` 并扶正 EXIF 方向转为 JPEG（0.90 质量）；遇到浏览器无法解码的格式自动回退原文件上传。取消勾选则直接传原文件。

---

## 详细改动清单

### 1. 协议层（`:protocol`）

核心思路：给 `StreamingHttpServer` 增加一个零依赖的只读资源回调 `staticResourceProvider`，使 Android 电视端可以直接从 `AssetManager` 读取打包在 APK 里的静态文件，无需解压到磁盘、无需引入任何库，同时 100% 兼容桌面预览模式的 `staticRoot: File?`。

#### [MODIFY] [StreamingHttpServer.kt](../protocol/src/main/kotlin/com/avestv/protocol/StreamingHttpServer.kt)
- 构造函数末尾新增可选参数 `staticResourceProvider: ((String) -> ByteArray?)? = null`（默认 `null`，完全向后兼容）：
  ```kotlin
  class StreamingHttpServer(
      private val port: Int,
      private val store: AlbumStore,
      private val onMutation: (() -> Unit)? = null,
      private val staticRoot: File? = null,
      private val usbStatusProvider: (() -> UsbLinkStatus)? = null,
      private val logStore: DebugLogStore? = null,
      private val onActivity: (() -> Unit)? = null,
      private val keepAliveIdleTimeoutMs: Int = 8_000,
      private val staticResourceProvider: ((String) -> ByteArray?)? = null,
  ) : Closeable
  ```
- 扩展 `serveStatic(...)`：
  1. 沿用路径安全校验（拦截 `.`、`..`、`\`、`\u0000`）；
  2. 优先尝试 `staticRoot`（保持 `./gradlew :protocol:run` 桌面预览行为不变）；
  3. 若 `staticRoot == null` 且 `staticResourceProvider != null`，将空路径映射为 `"index.html"`，调用 `staticResourceProvider.invoke(rel)` 获取字节数组；
  4. 提取公共 MIME 映射函数 `guessMimeType(name)`，附加 `Cache-Control: no-cache\r\n` 防止手机 Safari 在电视端升级后缓存旧版 `phone.html`/`api.js`。

#### [MODIFY] [StreamingHttpServerTest.kt](../protocol/src/test/kotlin/com/avestv/protocol/StreamingHttpServerTest.kt)
- 新增单元测试 `staticResourceProviderServesWhitelistedAssetsAndBlocksTraversal`：
  - 验证 `GET /` 映射到 `index.html` 返回 `200 text/html; charset=utf-8` 与 `Cache-Control: no-cache`；
  - 验证 `GET /app.css`、`GET /api.js` 正确返回 MIME 类型且支持 Keep-Alive；
  - 验证 `GET /tv.html`（未在白名单内）与 `GET /../secret` 均返回 `404`。

---

### 2. 电视端（`:tv`）

#### [MODIFY] [build.gradle.kts](../tv/build.gradle.kts)
- 在 `prepareTvWebAssets` 任务中补充打包 `phone.html` 与 `qr.js`：
  ```kotlin
  val prepareTvWebAssets by tasks.registering(Sync::class) {
      from(rootProject.file("web")) {
          include("tv.html", "phone.html", "app.css", "api.js", "qr.js")
      }
      into(layout.buildDirectory.dir("generated/tvWebAssets"))
  }
  ```
- **体积评估**：`phone.html`（~32 KB）+ `qr.js`（~4 KB）经 ZIP 压缩后仅增加约 **~10 KB** APK 体积（总计约 `128 KB`），**不新增任何 DEX 类**。

#### [MODIFY] [TvHttpServer.kt](../tv/src/main/kotlin/com/avestv/tv/TvHttpServer.kt)
- 透传 `staticResourceProvider: ((String) -> ByteArray?)? = null` 到 `StreamingHttpServer`。

#### [MODIFY] [ReceiverForegroundService.kt](../tv/src/main/kotlin/com/avestv/tv/ReceiverForegroundService.kt)
- 创建 `TvHttpServer` 时传入**严格白名单**的 `staticResourceProvider`，直接按需从 `applicationContext.assets` 读取（不常驻内存、不写磁盘）：
  ```kotlin
  private fun readWebUploadAsset(relPath: String): ByteArray? {
      val assetName = when (relPath) {
          "", "index.html", "phone.html" -> "phone.html"
          "app.css" -> "app.css"
          "api.js" -> "api.js"
          else -> return null // 严格禁止暴露 tv.html 或其他任意资产
      }
      return runCatching { assets.open(assetName).use { it.readBytes() } }.getOrNull()
  }
  ```
- 确保 `detectLocalLanIpv4s()` 按常见家庭局域网网段排序（`192.168.x.x` → `10.x.x.x` → `172.16-31.x.x`），保证首选二维码地址即为手机最容易直连的 IP。

#### [MODIFY] [TvMainActivity.kt](../tv/src/main/kotlin/com/avestv/tv/TvMainActivity.kt)
- 在 `bundleToStateJson(bundle)` 中新增输出 `lanUrls`（`JSONArray`，如 `["http://192.168.1.25:53319/"]`），供 `tv.html` 直接渲染二维码；**不修改 `TvServiceProtocol` IPC 结构**（直接复用 `KEY_LOCAL_IPS` 与 `KEY_HTTP_PORT`）。

---

### 3. Web 前端与零依赖二维码（`web/`）

#### [NEW] [qr.js](../web/qr.js)
- 编写极简、零外部依赖的纯 JS QR Code 编码器（~150 行，~3.5 KB）：
  - 支持 Byte 模式 + ECC Level M（Version 1–6，最大承载 106 字节，远超 `http://192.168.255.255:53319/` 的 29 字节）；
  - 实现完整的 GF(256) Reed-Solomon 纠错码、功能图形（Finder/Alignment/Timing）、8 种 Mask 惩罚评分自动选优与格式信息写入；
  - 输出纯矢量 `<svg viewBox="0 0 N N" shape-rendering="crispEdges">`（带标准 4-module 白色静音区 quiet zone），在 1080p/4K 电视上无锯齿、任意缩放清晰可扫。
- **为什么放前端 JS 而非 Kotlin/ZXing？**
  - 引入 ZXing 会增加数百 KB 和上百个 DEX 类；
  - 放前端 JS 仅在 `:ui` WebView 打开时执行一次（耗时 < 2ms），切后台 15 秒后随 `:ui` 进程回收，**后台主服务 0 内存 / 0 CPU 开销**，且桌面预览 `./gradlew :protocol:run` 也能直接看到二维码。

#### [MODIFY] [tv.html](../web/tv.html) & [app.css](../web/app.css)
- 在主信息区 `.panel` 采用双栏布局（左：设备信息与状态；右：高对比度白底二维码卡片）：
  - 显示内容：`手机扫码传图（免装 App / 支持 iPhone）` + 矢量 SVG 二维码 + 简短地址 `http://192.168.x.x:53319`；
  - 若电视未连网（`lanUrls.length === 0`），显示「连接 Wi-Fi 或网线后自动生成二维码」占位提示；
  - 若电视存在多个局域网 IP（如同时连了网线和 Wi-Fi），二维码下方提供遥控器可聚焦的「切换地址 (1/2)」小按钮，一键切换二维码对应的 IP；
  - 仅在目标 URL 字符串变化时重新生成 SVG，避免无谓重绘。

#### [MODIFY] [phone.html](../web/phone.html)
- **扫码直连体验优化（`!native` 且为 `http:`/`https:` 同源访问时）**：
  1. 识别 `isScanMode = !native && (location.protocol === "http:" || location.protocol === "https:")`；
  2. 将来源文案从 `"本机预览"` 优化为 `"扫码直连"`；连接成功后默认折叠隐藏「手动连 IP」「重新搜索」干扰项（保留在失联时展开重试）；
  3. 检测 `MicroMessenger` UA 时展示顶部提示：「如选图受限，请点右上角用 Safari / 系统浏览器打开」。
- **浏览器端 4K 兼容优化与 Safari 防 OOM（核心体验升级）**：
  - 当 `!native && document.getElementById("optimize").checked` 时，上传前对单张文件执行 `prepareBrowserUploadFile(file)`：
    ```javascript
    async function prepareBrowserUploadFile(file) {
      if (file.type === "image/gif") return file;
      let bitmap = null;
      try {
        bitmap = await createImageBitmap(file);
        const maxEdge = 3840;
        const scale = Math.min(1, maxEdge / Math.max(bitmap.width, bitmap.height));
        const w = Math.max(1, Math.round(bitmap.width * scale));
        const h = Math.max(1, Math.round(bitmap.height * scale));
        const canvas = document.createElement("canvas");
        canvas.width = w;
        canvas.height = h;
        const ctx = canvas.getContext("2d");
        ctx.drawImage(bitmap, 0, 0, w, h);
        const blob = await new Promise((resolve) => canvas.toBlob(resolve, "image/jpeg", 0.9));
        // 立即释放显存与位图，防止 iPhone Safari 批量传 50+ 张时 OOM
        canvas.width = 0;
        canvas.height = 0;
        if (!blob) return file;
        const baseName = (file.name || "photo").replace(/\.[^.]+$/, "");
        return new File([blob], baseName + ".jpg", {
          type: "image/jpeg",
          lastModified: file.lastModified || Date.now(),
        });
      } catch (_) {
        // 浏览器无法解码的格式（如特殊 RAW）优雅降级直传原文件
        return file;
      } finally {
        if (bitmap && typeof bitmap.close === "function") bitmap.close();
      }
    }
    ```
  - 保持严格串行队列（一张转码上传完成后再处理下一张），完成后自动清空 `files.value = ""` 以便连续再次选图。

---

## 性能与体积预算（守住现有优化红线）

| 指标 | 当前基线 | 引入扫码传图后预期 | 变化 |
| :--- | :--- | :--- | :--- |
| 无头后台 `com.avestv.tv` 常驻 PSS | `5.46 MB` | **`~5.46 MB`** | **+0 MB**（按需流式读取，不常驻） |
| 后台空载 CPU | `0.0% ~ 1.0%` | **`0.0% ~ 1.0%`** | **+0%** |
| R8 Release APK 体积 | `118 KB` | **`~128 KB`** | **+~10 KB**（压缩后的 `phone.html` + `qr.js`） |
| DEX 类数量 | `241` | **`241` ~ `243`** | **几乎不变** |

---

## 验证计划

### 1. 自动化测试（TDD 先红后绿）
- 运行全部模块单元测试：
  ```bash
  ./gradlew :protocol:test :phone:testDebugUnitTest :tv:testDebugUnitTest
  ```
- 校验 `qr.js` 编码正确性：使用脚本对多个真实局域网 URL（短 IP、长 IP、带端口、带路径）生成 SVG 并用标准 QR 解码器验证 100% 可还原。
- R8 Release 构建与包体/资产审计：
  ```bash
  ./gradlew :tv:assembleRelease -x lintVitalRelease -x lintVitalAnalyzeRelease -x lintVitalReportRelease
  $ANDROID_HOME/build-tools/<version>/apksigner verify --verbose tv/build/outputs/apk/release/tv-release.apk
  unzip -l tv/build/outputs/apk/release/tv-release.apk | grep assets/
  ```
  确认 `assets/` 仅含 `tv.html`、`phone.html`、`app.css`、`api.js`、`qr.js`，且 `tv-release.apk` 体积保持在 `~130 KB` 左右。

### 2. 模拟器与端到端实测
1. 在 Android 15 模拟器（`aves_tv_api35`）安装 Release APK，启动 `TvMainActivity`，截屏检查二维码清晰度、左右栏排版及遥控器焦点切换。
2. 通过 `adb forward tcp:53319 tcp:53319` 验证：
   - `GET http://127.0.0.1:53319/` 返回 `phone.html`（`200`）；
   - `GET http://127.0.0.1:53319/tv.html` 返回 `404`（隔离生效）；
   - 浏览器打开 `http://127.0.0.1:53319/`，测试多选上传 10+ 张图片（开启与关闭 4K 优化各测一次）、查看缩略图、多选删除、清空相册。
3. 切回电视桌面等待 18 秒，确认 `:ui` 进程照常自动回收、`com.avestv.tv` 无头后台仍在 `~5.5 MB` PSS，且此时手机浏览器仍可继续访问扫码页面并正常传图。

### 3. 用户真机手动验收（iPhone Safari）
1. 电视与 iPhone 连同一 Wi-Fi，电视打开「电视相册接收器」；
2. 用 **iPhone 系统相机**对准电视屏幕二维码，点击弹出横幅在 Safari 打开；
3. 在 Safari 点击「选择照片并推送到电视」，从相册多选 10–30 张包含竖拍/HEIC 的照片推送；
4. 观察上传进度条是否顺畅、无 Safari 闪退，电视端 Aves 是否即时出现对应相册且方向正确；
5. 切回电视桌面 15 秒后，在 Safari 再次续传 5 张照片验证后台持续可用。
