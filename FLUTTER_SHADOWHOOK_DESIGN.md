# Flutter 画板编辑与 ShadowHook 实验方案（feature/flutter-shadowhook）

> 目标：探索如何突破“纯语义遮罩”的天花板，把 Flutter 整块自绘表面当成可编辑的“画板”，实现**原地改文字**、**跳过指定绘制指令**以及**画板覆绘（像画画一样编辑）**。

---

## 1. 核心思路：“画板编辑”的双层架构

Flutter 渲染本质是单 Surface 画板（Dart Widget 树 → `DisplayList` / `Paragraph` → Skia 或 Impeller 光栅化到 Surface）。想“像画画一样编辑画板”，可拆为两层互补能力：

### Layer A：画板表层覆绘（纯 Java，零 NDK 依赖，随时可做）
- 在现有 `FlutterMaskController`（`decorView` 顶层叠加 View）的基础上，不再局限于“单色采样遮罩”，而是把遮罩层扩展成**画板图层**：
  - **涂抹/矩形擦除**：用四周背景色或吸管取色盖住目标区域；
  - **画笔 / 马赛克**：像修图一样在固定/路由绑定区域涂抹；
  - **贴新文字 / 贴图**：在擦除后的位置盖上用户自定义的文字标签或图片，实现视觉级“改字/换图”。
- 优点：100% 跨 Flutter 版本通用、不依赖 NDK、绝不导致目标 App Native 崩溃。
- 局限：无法跟随 Dart 列表内部动态排版，只适合相对固定或有语义矩形锚定的区域。

### Layer B：ShadowHook 引擎画板拦截（Native 层，本分支重点探索）
通过字节跳动开源的 **ShadowHook**（`com.bytedance.android:shadowhook`，Prefab 动态库）注入目标进程，直接拦截 `libflutter.so` 的渲染与排版管线：

1. **排版层改文字（Skia / Impeller 双引擎通用）**
   - 拦截 `ParagraphBuilder::addText`（Dart `dart:ui` 对应绑定名 `ParagraphBuilder_addText`），在文本送进 HarfBuzz/SkParagraph 排版前拦截并替换内容。
   - 效果：类似原生 `TextViewHooker`，支持按规则原地替换 Flutter 界面上的文字。
2. **画板指令层拦截（DisplayList / Canvas）**
   - 现代 Flutter 无论 Skia 还是 Impeller，都会先录制 `DisplayList`（`DisplayListBuilder::DrawParagraph` / `DrawImageRect` / `DrawRect` / `DrawRRect`）。
   - 拦截后可按坐标矩形、颜色或上下文直接 `return` 跳过绘制（**无遮罩色块的视觉擦除**），或在回调里追加自定义绘制指令（真正把东西画进 Flutter 画板）。

---

## 2. LSPosed 注入场景的关键技术点

1. **不要直接调用 `System.loadLibrary`**：
   - 在目标 App 进程里，`ClassLoader` 的 native 搜索路径是目标 App 的 `lib/`，不是 GodViewer 的。
   - 必须通过 `GodViewerModule.onModuleLoaded` 拿到的 `getModuleApplicationInfo().nativeLibraryDir` 拼绝对路径，依次 `System.load(".../libshadowhook.so")` 和 `System.load(".../libgv_flutter_hook.so")`（若 APK 设置了 `extractNativeLibs=false`，则需走 `apkPath!/lib/arm64-v8a/...` 或释放到私有缓存）。
2. **`libflutter.so` 符号被 strip 怎么办？**
   - Release 版 `libflutter.so` 通常剥离了 C++ 符号表（`.symtab`），不能直接按 mangled name 做 `dlsym`。
   - 稳定锚点：**`dart:ui` Native 绑定表**（如 `"ParagraphBuilder_addText"`、`"Canvas_drawParagraph"`、`"Canvas_drawImageRect"`、`"Canvas_drawRect"` 字符串及其对应的函数指针表）在引擎里必须保留。
   - 因此 **S1 探针** 的首要任务，是在真机上用 `dl_iterate_phdr` 定位 `libflutter.so` 内存映射，扫描导出符号与上述锚点字符串的虚拟地址，为 S2 定位真实函数入口提供实测依据。

---

## 3. 真机实测记录（TB711FU / Android 17 / arm64-v8a，2026-11-26）

### 3.1 `libflutter.so` 锚点跨 App 实测（4 款 Flutter 3.x 应用）
在 `com.nfsqapp.clients.apex`（7.3.1）、`com.dyz.myas`（3.2.28）、`com.moecloud.helper`（4.3.0）、`com.qksyih.fuo`（0.2.17）上扫描确认：
- 旧版下划线绑定名（`ParagraphBuilder_addText` / `Canvas_drawParagraph`）已废弃；
- 新版 C++ 锚点在 4 款 App 中 **100% 保留**：`Canvas::drawTextBlob`、`Canvas::drawImage`、`Canvas::drawRect`、`Canvas::drawPicture`、`SceneBuilder::pushOpacity`、`ParagraphBuilder::addPlaceholder`、`Paragraph::getLineBoundary`、`FlutterJNI`（已同步更新至 `gv_flutter_hook.cpp`）。

### 3.2 Layer A 画板编辑与语义桥真机闭环验证
- **修复两个真机关键缺陷**：
  1. 新版 Flutter 3.x `FlutterJNI` 拆分了 `setSemanticsTreeEnabled` / `setSemanticsEnabledInNative`，且在 Android 17 + LSPosed 下单靠 `updateSemantics` 回调不足以稳定拿到全量树 → 已改为 `AccessibilityNodeProvider` 公共 API 直读作为几何坐标权威，`updateSemantics` + `delegate` 双 hook 触发刷新与提取路由名；
  2. 修复了 ByteBuffer 逻辑像素覆盖物理像素导致遮罩偏移 1/DPR（1/3 位置与宽度）的缺陷。
- **端到端验证通过**：
  - `com.nfsqapp.clients.apex`：语义点选 → 蓝色描边高亮 →「画板改字」替换原文本 → `PixelCopy` 自动采样背景色 `#ffffffff` + 自动高对比度绘制新文字 → 冷启动重启自动重放（像素级对齐）→ `ACTION_DELETE_ALL_RULES` 一键清空恢复；
  - `com.moecloud.helper`：交叉验证语义树捕获正常。

---

## 4. 分期实验路线

| 阶段 | 目标 | 验收标准 |
| :--- | :--- | :--- |
| **S1 Native 探针**（本分支骨架） | 接入 ShadowHook + `libgv_flutter_hook.so`；检测到 Flutter App 时加载 `.so`，初始化 ShadowHook，扫描 `libflutter.so` 基址与 `dart:ui` 锚点字符串并输出到 `GvLog` | 真机打开任意 Flutter App，logcat 看到 `shadowhook init ok`、`libflutter.so base=...` 及锚点字符串命中数 |
| **S2 文本原地替换** | 基于 S1 实测结果定位 `ParagraphBuilder::addText` 真实地址，挂 ShadowHook inline hook，支持 Kotlin 下发 `原文本 -> 新文本` 规则表 | 真机 Flutter App 界面文字被实时替换为指定文案，无崩溃 |
| **S3 画板指令擦除 / 覆绘** | 探索 `DisplayListBuilder::DrawImageRect` / `DrawParagraph` 拦截跳过，并与 Layer A 画板覆绘结合 | 实现不靠色块遮罩的透明擦除 + 可选画板贴字/涂鸦 |

---

## 4. 如何开启 Native 编译（前置条件）

为避免未安装 NDK 时破坏日常构建，Native 编译默认关闭（`godviewer.enableNativeHook=false`）。

1. 在 Android Studio → **SDK Manager** → **SDK Tools** 安装：
   - **NDK (Side by side)**（推荐 26.x 或 27.x）
   - **CMake**（推荐 3.22.1+）
2. 开启编译开关（任选其一）：
   - 命令行临时开启：`./gradlew assembleDebug -Pgodviewer.enableNativeHook=true`
   - 或在 `gradle.properties` 中设置：`godviewer.enableNativeHook=true`
3. 安装编出的 Debug APK，在 LSPosed 勾选一个 Flutter 目标 App，过滤 logcat 标签 `GodViewer.FlutterNative` / `GvFlutterNative` 查看 S1 探针输出。
