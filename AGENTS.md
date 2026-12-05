# AGENTS.md

## Project
GodViewer (上帝视角) — an **Xposed / LSPosed** runtime view-debugging tool for Android.
It injects only into **LSPosed-scoped target apps** so the user can touch-select a View, edit
attributes (size, margin, padding, visibility, TextView text, ImageView URL/scaleType) live,
and persist JSON rules in the **target app's own data dir**
(`/data/data/<target>/files/.io_cache/rules.json` — neutral dir name for
anti-detection, migrated from legacy `godviewer/` on first access via `shared/GvDirs`;
host-side dirs keep the `godviewer/` naming) that auto-replay after restart.
Package/namespace: `com.godviewer.app`. License: GPL-3.0. Verified on Android 16 + LSPosed.

User preference: communicate in **中文** unless they write in English.

## Build
- **Windows shell is Git Bash**: run `./gradlew` (or `gradlew.bat`).
- Debug APK: `./gradlew assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`
- Release APK: `./gradlew assembleRelease` → `app/build/outputs/apk/release/app-release.apk`
- Prefer `assembleDebug` after feature work. **Do not commit unless the user asks.**
- Requirements: **JDK 17**, Android SDK **platform 37.0**（已装；见下方 AGP 8.5.2 兼容备注）。 `local.properties` (`sdk.dir`) is
  gitignored and must exist locally (this machine often uses `tools-Android/`).
- Stack: Gradle 8.7 wrapper, AGP 8.5.2, Kotlin 1.9.24 (jvmTarget 1.8, **kapt** for Glide),
  minSdk 23 / targetSdk 37, compileSdk 37（Android 17 适配，2026-10-12）。
- SDK 37 平台为点分命名 `android-37.0`（ApiLevel=37.0），AGP 8.5.2 不认：本机已把
  `platforms/android-37.0/source.properties` 与 `package.xml` 的 ApiLevel/api-level/
  localPackage path 改成整数 `37` 并建 `platforms/android-37` junction。**sdkmanager
  更新该平台后需重做这三处修改**，否则报 `Failed to find Platform SDK with path: platforms;android-37`。
- Versioning: release constants live in `app/build.gradle` (`RELEASE_VERSION_CODE = 14`,
  `RELEASE_VERSION_NAME = "5.4.3"`). Every `assembleDebug`/`installDebug` auto-bumps a local
  counter in `app/debug-version.properties` (gitignored) and overrides the debug APK's
  versionCode/Name to that pure number. Release APK is signed with the **debug keystore** (self-use).
- Dep quirks (keep as-is): `io.github.libxposed:api:102.0.0` is `compileOnly` (never bundled);
  `io.github.libxposed:service:101.0.0` is bundled but excludes kotlin-stdlib (conflicts with 1.9.24).
  The service AAR demands compileSdk 36 — `android.suppressUnsupportedCompileSdk=35,36,37`（保留兜底）
  (gradle.properties) plus disabled `*AarMetadata` checks (app/build.gradle) keep the build green.
  `packagingOptions` merges `META-INF/xposed/*` into the APK — don't remove.
- UI is **Views + XML + ViewBinding** (`viewBinding = true`), **not** Compose. No flavors, no CI,
  no DI framework, no coroutines, no Room.
- No real unit/instrumented tests; verify on device with LSPosed + logcat (`GvLog` / `GodViewer.*`).

## Architecture (single `:app` module)
Source root: `app/src/main/java/com/godviewer/app/`

Logical packages (phase-2):

| Package | Role |
|---------|------|
| `host/` | Host app process only: `GodViewerApp`, `MainActivity`, mirror Activities, `host/ui/*` fragments, `host/mirror` store, `host/control` notifier + `*Impl` receivers, prefs/entry UI helpers |
| `target/` | Injected into LSPosed-scoped apps: `target/hook` (entry `GodViewerModule`, META-INF/xposed), `target/rule`, `target/edit`, `target/ui` dialogs, `target/handler`, `target/dialog`, `target/dispatch`, `target/glide`, `target/mirror` push, `target/flutter` (Flutter semantics bridge, branch `feature/flutter-semantics`) |
| `shared/` | Both sides, no Dialog/Activity/Hooker: `shared/model` (`ViewRule`…), `shared/mirror` protocol/DTO/codec, `shared/control` bridge, `shared/entry` mode keys, `GvLog`/`Hash`/`VeiwUtil`/`ViewSnapshot`/constants |
| `data/` | **Protocol-frozen FQCNs only**: thin stubs `RuleMirrorReceiver` / `HostControlReceiver` / `HostPrefsProvider` (subclass host `*Impl`) |
| `util/` | **Protocol-frozen**: `ModuleStatus` stays at `com.godviewer.app.util.ModuleStatus` (Xposed string + reflection) |

Diagnostics: `shared/diag` (protocol + ring buffer), `host/diag` (stores), `target/diag` (probe).
Host activities extend `host.ui.HostActivity` (applies the `AppLanguage` locale override).

Layers (conceptual): `target.hook` → `target.rule` / `shared` → `target.ui`/`handler` → host UI.
No MVVM; singletons are Kotlin `object`s. Large types keep **thin facades**
(`RuleMirror`, `ViewRuleManager`, `ModuleDialogUi`).

**Authority vs mirror:** rules live only under the target’s private dir. On save, the target
best-effort broadcasts a copy to the host (`filesDir/godviewer/mirror/<pkg>/`). Host cannot
read target private data directly.

### Boundary roadmap (optimization — no new features)
Decisions locked (grill-me): boundary/deps cleanup; internal refactor OK, **external protocols
frozen** (Manifest components, broadcast/Provider tokens/actions, `rules.json` schema);
logical packages `host` / `target` / `shared` in one Gradle module; practical shared (no
Dialog/Activity/Hooker).

| Phase | Scope | Status |
|-------|--------|--------|
| 1 | Same-package responsibility split of large classes (Mirror → Manager → BaseAttr → ModuleDialogUi); thin facades; GvLog on touched paths | **done** |
| 2 | Move into `com.godviewer.app.host` / `.target` / `.shared`; relocate root Activities & util by role; freeze protocol FQCNs via `data/*` stubs + `util.ModuleStatus` | **done** |
| 3 | Boundary hygiene: no `shared→host/target`, no `target→host`; `HostPrefsNames` shared keys; `EntryMode` self-contained + host `EntryControlUi` owns notification shape (now `setHostNotification`) | **done** (assembleDebug OK) |
| 4 | Drop `data.RuleMirror` facade, `LegacyExports.kt`, and orphan `RuleMirrorListActivity`; call-site cleanup | **done** |

**Frozen FQCNs / strings (do not rename without compatibility):**
- Manifest: `.data.RuleMirrorReceiver`, `.data.HostControlReceiver`, `.data.HostPrefsProvider`
- Authority `com.godviewer.app.hostprefs`; tokens/actions unchanged
- Explicit broadcast class names in `RuleMirrorProtocol.RECEIVER_CLASS` /
  `HostControlBridge.HOST_RECEIVER` → still `com.godviewer.app.data.*`
- `ModuleStatus` class name string `com.godviewer.app.util.ModuleStatus`
- libxposed entry: `META-INF/xposed/java_init.list` → `com.godviewer.app.target.hook.GodViewerModule`
  (replaces the old `assets/xposed_init` + `AnyHookPackage` / `AnyHookZygote`, removed in the
  API 102 migration)

Backup before large moves: desktop `GodViewer-backup-pre-optimize-*` +
`git stash` `backup-pre-optimize-*`.

## Critical gotchas
- **libxposed API 102 (2026-09 migration)**: module identity lives in
  `app/src/main/resources/META-INF/xposed/` (`java_init.list`, `module.prop` with
  `minApiVersion=101/targetApiVersion=102/staticScope=false/exceptionMode=protective`,
  empty `scope.list` — user picks targets in LSPosed). Manifest has **no** legacy
  `xposedmodule`/`xposedminversion` metadata; module description = `android:description`.
- **No legacy `de.robv.android.xposed.*` API**: with `targetApiVersion=102` LSPosed does not
  provide the legacy bridge. Entry is `GodViewerModule : XposedModule()` (public no-arg ctor,
  `onModuleLoaded` + `onPackageReady`); hooking goes through the **transitional in-project
  shim** `target/hook/GvHook.kt` (`GvMethodHook` / `MethodHookParam` over
  `hook(method).intercept { chain -> … }`). Migration notes live in `HANDOFF.md`
  (gitignored, local-only — may be absent on a fresh checkout).
- **Injected UI** must use `ModuleRes.moduleRes` (created in `onModuleLoaded` from
  `getModuleApplicationInfo()`, no `XModuleResources`) via `target.dialog.ModuleDialogUi`
  for layouts/strings — **not** the host app’s `R` / target `Context.getResources()` alone.
  Tag module UI with `IGNORE_HOOK` (`GODVIEWER_IGNORE_HOOK`) or edit mode intercepts itself.
- **注入（target 侧）布局严禁引用模块 `@drawable` / `@color` / `@mipmap`**（`@string` 可以，
  它在 inflate 时直接经 parser 字符串池解码）：`ModuleDialogUi.inflate` 用目标 Context 的
  LayoutInflater，@drawable/@color 会拿模块打包 ID 去目标资源表解析 → `NotFoundException`
  （编辑弹窗静默失败 = "无法编辑"；adapter getView 内抛出无人捕获 = 目标 App 闪退）。
  背景/图标一律代码里 `moduleRes.getDrawable(id, null)` 注入（2026-10-29 修复 110→139 回归）。
- Host UI (`host.MainActivity`, mirror activities, `host.ui/`) uses normal `R` + ViewBinding.
- All user-visible strings: keep **`res/values/strings.xml`** (EN) and
  **`res/values-zh-rCN/strings.xml`** (zh) in parallel.
- Do not run business hooks on self: `GodViewerModule` checks `BuildConfig.PACKAGE_NAME`
  (**not** `APPLICATION_ID`) and only hooks `ModuleStatus.isActivated` → true. **Activation
  chip = OR of 3 signals** (`ModuleStatus.check()`): ① `libxposed/service` bound
  (`host/service/LspService.kt` — LSPosed only delivers the manager binder to *enabled*
  modules; primary signal, no self-scope needed), ② injected-self flag set via reflection
  (`markInjectedActivated`), ③ the self-hook. Without any of them the chip may stay
  “inactive” — e.g. LSPosed forks without XposedService support and no self-scope.
- Touch/click/Popup edit hooks are **lazy** — installed when edit mode enables
  (`target.edit.EditModeTouchInterceptor`), not always-on at package-ready time.
- libxposed **API 102** is a Maven `compileOnly` dep (`io.github.libxposed:api:102.0.0`);
  the old `app/libs/api-82.jar` is no longer on the classpath (kept on disk only).
- `proguard-rules.pro` keeps broadly `com.godviewer.app.**` plus the official libxposed
  rules (`-adaptresourcefilecontents META-INF/xposed/java_init.list` + entry-class keep).
  New entry classes must be listed in `META-INF/xposed/java_init.list`.
- Persistence uses version-sensitive reflection (`ReflectUtil`, `ListenerInfo`,
  `View.mAttachInfo.mDebugLayout`, etc.) — stay API-safe. Corrupt `rules.json` → empty list;
  **never crash the target app**. ImageView original URL is not fully recoverable on reset.
- Rule match: activityClass + hierarchy `depth[]` + viewClass, with resourceName/text fallbacks,
  guarded by `matchVersionCode`. Dual-anchor principle (borrowed from GodMode-Pro, 2026-11-03):
  a depth hit must cross-validate `resourceName` when present (miss over mismatch), and named
  rules never fall back to text. Misses carry diagnostic codes (`MatchMiss.*`) in the replay log.
- Repeatable list-item rules (`ViewRule.repeatable` + `itemRootClass` + `viewType`; depth = item
  path within the item root, dual-meaning field): created automatically when the picked view sits
  inside a RecyclerView/ListView item. Two apply paths (2026-11-03): bind-time precise apply via
  `RecyclerBindingHooker` (hooks final `RecyclerView$Adapter.bindViewHolder` before/after +
  `onViewRecycled`; epoch-tokened, discard-on-rebind / revoke-on-recycle; active flag
  `ViewRuleApplier.bindHookActive`) and layout-pass reconcile (`RepeatableRuleReconciler`, yields
  RecyclerView subtrees while the hook is active). Rule-save immediate effect goes through
  `ViewRuleApplier.boundItemRefresher` (neutral callback — never import target.hook from
  target.rule). SAFETY (错杀零容忍, non-negotiable): a repeatable rule needs a text or
  resourceName anchor — creation downgrades to a normal rule without one (`hasRepeatableAnchor`),
  match/bind paths refuse anchor-less rules, viewType checked on both paths; restore only touches
  attrs the rule declared (changed-mask), never rewrites host-owned content. Per-view baselines
  (in-memory `WeakHashMap`) — never restore these views with `rule.original`; all repeatable
  restore paths go through the applier registry, not `findViewBestMatch`. Domain vocabulary:
  `CONTEXT.md` (committed, cross-session contract). Boundary rules are enforced by
  `bash scripts/verify-architecture.sh`.
- Rule mirror is **broadcast-only** best-effort. Do **not** re-add Service/ContentProvider cold-start
  delivery unless the user explicitly asks (already tried and reverted). Soft token:
  `godviewer-rule-mirror-v1`.
- Host entry/control: **the entry is the host notification only** — the old target-app edit-mode
  notification was removed (`EditModeNotification` is now just a legacy-cancel shell, no receiver).
  `EntryMode` survives as a compatibility shell that always resolves to `host` (keeps the frozen
  `ACTION_ENTRY_MODE_CHANGED` / Provider `entry_mode` protocol for older builds) and is force-written
  once in `GodViewerApp.onCreate`. The Home tab switch
  (`HostPrefsNames.KEY_HOST_NOTIFY_ENABLED` / `HostPrefs.isHostNotifyEnabled`, **default off**) gates
  `HostControlNotifier` through `host.entry.EntryControlUi.refresh/setHostNotification`.
  `HostPrefs` + `HostPrefsProvider` (`content://com.godviewer.app.hostprefs/...`) stay protocol-frozen;
  control token `godviewer-host-control-v1` (soft guard, not crypto). The old hidden-icon reopen
  notification (`HiddenEntryNotifier`) was removed — with the icon hidden the app reopens only via
  LSPosed module settings or the system app list.
- Per-app notification suppression: an app's rule page (host Rules/"Apps" tab → detail) has a
  switch writing `HostPrefsNames.KEY_NOTIFY_DISABLED_PACKAGES` (via `HostPrefs.setAppNotifyDisabled`).
  While a suppressed package is the last reported foreground target, `HostControlNotifier.show()`
  cancels itself; the switch row is enabled only when the global Home switch is on.
- **Delete all rules of one app** runs in the target process (rules are authoritative there):
  host Rules page overflow → `HostControlBridge.dispatchToPackage(ACTION_DELETE_ALL_RULES)` →
  `TargetControlReceiver` → `ViewRuleManager.deleteAllRules(liveActivities)` (restores live views,
  clears thumbs, writes empty `rules.json` → empty mirror push removes the host mirror dir; undoable).
  `dispatchToPackage` exists because `MainActivity.onResume` clears the "last target" state. The target
  process must be alive (broadcasts to a dead process are silently dropped) — the host re-reads the
  mirror ~1.2 s later and tells the user to open the app if nothing changed.
- Bottom nav = **Home / Rules / Settings** (3 tabs). Popup settings live under per-app rule
  detail (`PopupSettingsActivity`) and `SettingsFragment` (`PopupRulesActivity` / `PopupLogActivity`).
  The old Guide tab (`GuideFragment`, `fragment_guide.xml`, `nav_guide`, `ic_nav_guide_24`) and
  standalone `PopupFragment` tab were removed; don't restore them.
- Do **not** restore deleted AppList* UI (`AppListActivity` / adapters / layouts).
- Keep load-bearing misspellings: `PupupWindowHooker.kt`, `VeiwUtil.kt`.
- Flutter apps（自绘 UI）走 `target/flutter` 语义桥：`FlutterJNI` 类名/JNI 方法名被引擎 C++
  按名解析故 R8 必须保留；hook `setAccessibilityDelegate` 捕获引擎并类型扫描定位 FlutterView，
  反射 `setSemanticsEnabled(true)` 强开语义树，`updateSemantics` 自行解析（布局核对自引擎
  master + 目标 APK 反编译体，见 `FLUTTER_FEASIBILITY.md`）。隐藏 = 语义矩形遮罩挂 decorView
  ViewOverlay（不改渲染树）；规则独立存 `flutter_rules.json`（勿并入冻结的 `rules.json` schema）。
  改渲染文字/图片/尺寸原理上做不到；无 Semantics 的装饰 widget 选不到。
- Logging: prefer `GvLog` (`GodViewer.<tag>`, forwarded to the framework log via the sink
  injected by `GodViewerModule`; host process falls back to logcat only).

## Conventions
- Kotlin only, official style, defensive null-safe (`?: return`, `runCatching`).
- Comments mixed English (older, `@author hhvvg`) and Chinese (newer `data/` / `util/`) — match nearby.
- Host layouts: `activity_*` / `fragment_*`. Injected dialogs: `layout_*`, inflated from `moduleRes`.
- Leave local/agent-only trees alone unless asked: `.zcode/`, `tools-Android/`, `HANDOFF.md`, `a.py`.

## Before changing sensitive areas
1. `README.md` — features, persistence design/limits, Android 16 + LSPosed checklist.
2. `HANDOFF.md` (if present; gitignored/local) — session constraints, reverted experiments,
   “don’t restore X” notes.
