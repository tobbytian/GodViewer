package com.godviewer.app.target.flutter

import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import com.godviewer.app.shared.AndroidAppCompat
import com.godviewer.app.shared.GvLog
import com.godviewer.app.target.edit.EditMode
import com.godviewer.app.target.flutter.FlutterRuleManager.FlutterRule
import com.godviewer.app.target.hook.GvHook
import com.godviewer.app.target.hook.GvMethodHook
import com.godviewer.app.target.hook.MethodHookParam
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Flutter 引擎桥（运行在被注入的目标进程内）。
 *
 * 原理：任何 Flutter App 的 release 包，`io.flutter.embedding.engine.FlutterJNI` 类名与
 * JNI 注册方法名必然保留（引擎 C++ 按名解析，R8 无法改名）。利用这组锚点：
 *
 * 1. hook `setAccessibilityDelegate`（FlutterView 初始化语义桥时无条件调用）→
 *    捕获 FlutterJNI 实例，并经 delegate → AccessibilityNodeProvider(语义桥) → View
 *    的**类型扫描**定位 FlutterView（不寻址任何被 R8 改名的类）；
 * 2. hook `setPlatformMessageHandler` 作为兜底实例捕获点（引擎初始化早期调用）；
 * 3. hook `updateSemantics`（native→Java 回调）→ 自行解析语义树（见 [FlutterSemanticsParser]）；
 * 4. 反射调用保留名方法 `setSemanticsEnabled(boolean)` 强制开启语义树 —— 不依赖系统无障碍服务。
 *
 * 非 Flutter App：`FlutterJNI` 类不存在，[ensureInstalled] 静默返回 false，零开销。
 */
object FlutterBridge {

    private const val TAG = "FlutterBridge"
    private const val JNI_CLASS = "io.flutter.embedding.engine.FlutterJNI"

    /** 引擎生成的节点 id 下界（≥ 此值为 platform view 节点，由 embedder 管理，跳过） */
    private const val ENGINE_NODE_ID_BASE = 65536
    private const val ROOT_NODE_ID = 0

    @Volatile
    private var installed = false

    /** 引擎实例是否已捕获（不代表语义已开启） */
    @Volatile
    var engineCaptured = false
        private set

    /** 语义树是否处于开启状态（我们请求的目标状态） */
    @Volatile
    var semanticsRequested = false
        private set

    /** 反射 `setSemanticsEnabled` 是否可用（个别引擎代次可能不可用） */
    @Volatile
    var semanticsControlSupported = true
        private set

    /** 当前路由名（NAMES_ROUTE 节点的 label，弹窗检测的观察锚点） */
    @Volatile
    var routeName: String? = null
        private set

    @Volatile
    var updateCount: Long = 0L
        private set

    private val jniRefs = CopyOnWriteArrayList<WeakReference<Any>>()
    private var flutterViewRef: WeakReference<View>? = null
    private var setSemanticsMethods: Pair<Class<*>, List<java.lang.reflect.Method>>? = null
    private val hookedDelegateClasses = HashSet<Class<*>>()
    @Volatile
    private var lastUpdateEventMs: Long = 0L
    @Volatile
    private var lastProviderSyncMs: Long = 0L
    private const val PROVIDER_SYNC_MIN_MS = 200L
    private const val PROVIDER_MAX_NODES = 1024

    private val getChildIdMethod: java.lang.reflect.Method? by lazy {
        runCatching {
            AccessibilityNodeInfo::class.java.getDeclaredMethod(
                "getChildId",
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
        }.getOrNull()
    }

    private val getVirtualDescendantIdMethod: java.lang.reflect.Method? by lazy {
        runCatching {
            AccessibilityNodeInfo::class.java.getDeclaredMethod(
                "getVirtualDescendantId",
                Long::class.javaPrimitiveType,
            ).apply { isAccessible = true }
        }.getOrNull()
    }

    /** 语义树快照：id → 节点（仅根 0 可达部分；主线程读写） */
    @Volatile
    private var nodes: Map<Int, FlutterSemanticsNode> = emptyMap()

    private val mainHandler = Handler(Looper.getMainLooper())

    // ---------------------------------------------------------------- install

    /**
     * 安装被动观察 hook（不改目标行为）。目标非 Flutter App 时返回 false。
     * 在 [com.godviewer.app.target.hook.GodViewerModule.onPackageReady] 调用。
     */
    fun ensureInstalled(classLoader: ClassLoader): Boolean {
        if (installed) return true
        val jniClass = runCatching { classLoader.loadClass(JNI_CLASS) }
            .onFailure { GvLog.i(TAG, "no flutter engine in this app ($JNI_CLASS not found)") }
            .getOrNull() ?: return false
        var hooked = 0
        for (method in jniClass.declaredMethods) {
            when {
                method.name == "updateSemantics" && method.parameterCount >= 2 -> {
                    if (GvHook.hookMethod(method, UpdateSemanticsHook()) != null) hooked++
                }
                method.name == "setAccessibilityDelegate" && method.parameterCount == 1 -> {
                    if (GvHook.hookMethod(method, CaptureHook(locateView = true)) != null) hooked++
                }
                method.name == "setPlatformMessageHandler" && method.parameterCount == 1 -> {
                    if (GvHook.hookMethod(method, CaptureHook(locateView = false)) != null) hooked++
                }
            }
        }
        installed = true
        GvLog.i(TAG, "flutter bridge installed hooks=$hooked jniClass=${jniClass.name}")
        return hooked > 0
    }

    private class UpdateSemanticsHook : GvMethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) {
            try {
                handleUpdateSemantics(param.thisObject, param.args)
            } catch (t: Throwable) {
                GvLog.e(TAG, "handleUpdateSemantics failed", t)
            }
        }
    }

    private class CaptureHook(private val locateView: Boolean) : GvMethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) {
            try {
                captureEngine(param.thisObject, if (locateView) param.args.firstOrNull() else null)
            } catch (t: Throwable) {
                GvLog.e(TAG, "captureEngine failed", t)
            }
        }
    }

    // ---------------------------------------------------------------- capture

    private fun captureEngine(jni: Any?, delegate: Any?) {
        if (jni != null) addJni(jni)
        if (delegate != null) {
            hookDelegateUpdateSemanticsIfNeeded(delegate)
            if (flutterViewRef?.get() == null) {
                locateFlutterView(delegate)
            }
        }
    }

    /**
     * 双保险：按参数类型 `(ByteBuffer, String[], ByteBuffer[])` 匹配并 hook delegate 的
     * updateSemantics 实现（防 ART JNI CallVoidMethod 绕过或 R8 改名）。
     */
    private fun hookDelegateUpdateSemanticsIfNeeded(delegate: Any) {
        val cls = delegate.javaClass
        synchronized(hookedDelegateClasses) {
            if (!hookedDelegateClasses.add(cls)) return
        }
        runCatching {
            for (m in cls.declaredMethods) {
                val pts = m.parameterTypes
                if (pts.size == 3 &&
                    pts[0] == ByteBuffer::class.java &&
                    pts[1] == Array<String>::class.java &&
                    pts[2] == Array<ByteBuffer>::class.java
                ) {
                    if (GvHook.hookMethod(m, DelegateUpdateSemanticsHook()) != null) {
                        GvLog.i(TAG, "hooked delegate updateSemantics: ${cls.name}.${m.name}")
                    }
                }
            }
        }.onFailure { GvLog.w(TAG, "hookDelegateUpdateSemantics failed", it) }
    }

    private class DelegateUpdateSemanticsHook : GvMethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            try {
                // 若 FlutterJNI.updateSemantics 刚处理过同一次更新则跳过重复解析
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastUpdateEventMs < 5L) return
                handleUpdateSemantics(null, param.args)
            } catch (t: Throwable) {
                GvLog.e(TAG, "delegate handleUpdateSemantics failed", t)
            }
        }
    }

    private fun addJni(instance: Any) {
        if (jniRefs.none { it.get() === instance }) {
            jniRefs.add(WeakReference(instance))
            GvLog.i(TAG, "flutter engine captured: ${instance.javaClass.name}")
        }
        jniRefs.removeAll { it.get() == null }
        if (!engineCaptured && jniRefs.isNotEmpty()) {
            engineCaptured = true
            refreshActivation()
        }
    }

    /**
     * 类型扫描定位 FlutterView：delegate(混淆类 c) 的字段里找
     * `AccessibilityNodeProvider`（= 语义桥混淆类 n），再在桥的字段里找 `View`。
     */
    private fun locateFlutterView(delegate: Any) {
        runCatching {
            for (field in delegate.javaClass.declaredFields) {
                field.isAccessible = true
                val bridge = field.get(delegate) as? AccessibilityNodeProvider ?: continue
                for (bridgeField in bridge.javaClass.declaredFields) {
                    bridgeField.isAccessible = true
                    val view = bridgeField.get(bridge) as? View ?: continue
                    flutterViewRef = WeakReference(view)
                    GvLog.i(TAG, "flutter view located: ${view.javaClass.name}")
                    return
                }
            }
            GvLog.d(TAG, "flutter view not located from delegate ${delegate.javaClass.name}")
        }.onFailure { GvLog.w(TAG, "locateFlutterView failed", it) }
    }

    // ------------------------------------------------------------ semantics io

    private fun handleUpdateSemantics(jni: Any?, args: Array<Any?>) {
        if (jni != null) addJni(jni)
        // 旁路成本控制：编辑关闭且无 flutter 规则时不解析（TalkBack 开启时引擎可能持续推送）
        if (!EditMode.isEnabled() && !FlutterRuleManager.hasRules()) return
        val buffer = args.getOrNull(0) as? ByteBuffer ?: run {
            GvLog.d(TAG, "updateSemantics skip: arg0=${args.getOrNull(0)?.javaClass?.simpleName}")
            return
        }
        val strings = args.getOrNull(1) as? Array<String> ?: run {
            GvLog.d(TAG, "updateSemantics skip: arg1=${args.getOrNull(1)?.javaClass?.simpleName}")
            return
        }
        @Suppress("UNCHECKED_CAST")
        val attrArgs = (args.getOrNull(2) as? Array<ByteBuffer>) ?: emptyArray()
        lastUpdateEventMs = android.os.SystemClock.uptimeMillis()

        // 先从 wire-format 提取路由名（namesRoute 标志位），几何坐标以 AccessibilityNodeProvider 为准
        // （provider 返回的 getBoundsInScreen 已由引擎正确应用 DPR 与视口变换，无 1/DPR 偏移问题）
        val parsed = FlutterSemanticsParser.parse(buffer, strings, attrArgs)
        if (parsed != null) {
            updateRouteNameFrom(parsed.values)
        }
        if (syncFromProvider(force = true)) {
            maybeLogProbeSnapshot()
            FlutterMaskController.onTreeUpdated()
        } else if (parsed != null) {
            applyParsed(parsed.values)
        }
    }

    /** 合并本次更新并按根 0 可达性收缩（与引擎桥的淘汰策略一致） */
    private fun applyParsed(incoming: Collection<FlutterSemanticsNode>) {
        val map = HashMap(nodes)
        for (node in incoming) map[node.id] = node
        val root = map[ROOT_NODE_ID]
        if (root == null) {
            // 引擎可能主动清空语义树（无界面 / 全部隐藏）
            nodes = emptyMap()
            routeName = null
            FlutterMaskController.onTreeUpdated()
            return
        }
        val identity = FloatArray(16)
        android.opengl.Matrix.setIdentityM(identity, 0)
        val visited = HashSet<Int>(map.size)
        val stack = ArrayDeque<FlutterSemanticsNode>()
        stack.addLast(root)
        visited.add(root.id)
        root.parentId = -1
        root.globalTransform = root.transform?.copyOf() ?: identity
        while (stack.isNotEmpty()) {
            val current = stack.removeFirst()
            val global = current.globalTransform
            for (childId in current.childrenTraversal) {
                if (childId >= ENGINE_NODE_ID_BASE) continue
                val child = map[childId] ?: continue
                child.parentId = current.id
                child.globalTransform = if (global == null) {
                    child.transform?.copyOf()
                } else {
                    val out = FloatArray(16)
                    val childTransform = child.transform
                    if (childTransform == null) global.copyOf() else {
                        android.opengl.Matrix.multiplyMM(out, 0, global, 0, childTransform, 0)
                        out
                    }
                }
                if (visited.add(childId)) stack.addLast(child)
            }
        }
        map.keys.retainAll(visited)
        nodes = map
        updateCount++
        updateRouteName()
        maybeLogProbeSnapshot()
        FlutterMaskController.onTreeUpdated()
    }

    private fun updateRouteName() {
        updateRouteNameFrom(nodes.values)
    }

    private fun updateRouteNameFrom(candidates: Collection<FlutterSemanticsNode>) {
        var found: FlutterSemanticsNode? = null
        for (node in candidates) {
            if (node.namesRoute) found = node
        }
        val name = found?.label ?: found?.identifier
        if (name != null && name != routeName) {
            GvLog.i(TAG, "flutter route -> $name (nodes=${nodes.size})")
            routeName = name
            FlutterPopupCloser.onRouteChanged(
                route = name,
                postDelayed = { delay, task -> postOnMain(delay, task) },
                nodesProvider = { nodes.values },
                dispatchTap = { dispatchTap(it) },
            )
        }
    }

    /**
     * 对语义节点下发 TAP（等价无障碍点击）：App 在 Dart 侧自己处理，
     * 弹窗会被真正 pop（真移除），按钮会被真正触发。
     */
    fun dispatchTap(nodeId: Int): Boolean {
        // 优先走公共 AccessibilityNodeProvider.performAction（零反射，跨引擎最稳）
        val provider = flutterView()?.accessibilityNodeProvider
        if (provider != null) {
            val ok = runCatching {
                provider.performAction(nodeId, AccessibilityNodeInfo.ACTION_CLICK, null)
            }.getOrDefault(false)
            if (ok) {
                GvLog.i(TAG, "provider tap dispatched node=$nodeId")
                return true
            }
        }
        val jni = jniRefs.firstOrNull { it.get() != null }?.get() ?: return false
        return runCatching {
            val method = jni.javaClass.getMethod(
                "dispatchSemanticsAction",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                ByteBuffer::class.java,
                Int::class.javaPrimitiveType,
            )
            method.invoke(jni, nodeId, 1 /* SemanticsAction.tap = 1<<0 */, null, 0)
            GvLog.i(TAG, "semantics tap dispatched node=$nodeId")
            true
        }.onFailure {
            GvLog.w(TAG, "dispatchSemanticsAction($nodeId) failed", it)
        }.getOrDefault(false)
    }

    /**
     * 通过 FlutterView 公共 `AccessibilityNodeProvider` 同步拉取完整语义树。
     *
     * 当新版 Flutter / ART 下 `updateSemantics` JNI 回调未触发 Java hook 时，
     * 只要语义树已开启，provider 内始终持有最新、已算好屏幕坐标的虚拟节点树。
     */
    fun syncFromProvider(force: Boolean = false): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (!force && now - lastProviderSyncMs < PROVIDER_SYNC_MIN_MS) return nodes.isNotEmpty()
        val view = flutterView() ?: return false
        val provider = view.accessibilityNodeProvider ?: return false
        val childIdGetter = getChildIdMethod ?: return false

        val collected = HashMap<Int, FlutterSemanticsNode>(128)
        val visited = HashSet<Int>(128)
        val queue = ArrayDeque<Int>()
        queue.addLast(AccessibilityNodeProvider.HOST_VIEW_ID)
        visited.add(AccessibilityNodeProvider.HOST_VIEW_ID)

        var rootVirtualId = ROOT_NODE_ID
        val tempRect = Rect()

        while (queue.isNotEmpty() && collected.size < PROVIDER_MAX_NODES) {
            val vid = queue.removeFirst()
            val info = runCatching { provider.createAccessibilityNodeInfo(vid) }.getOrNull()
                ?: continue
            try {
                val node = FlutterSemanticsNode().apply {
                    id = vid
                    val desc = info.contentDescription?.toString()?.takeIf { it.isNotBlank() }
                    val txt = info.text?.toString()?.takeIf { it.isNotBlank() }
                    label = txt ?: desc
                    value = if (txt != null && desc != null && desc != txt) desc else null
                    identifier = info.viewIdResourceName?.takeIf { it.isNotBlank() }
                    val cn = info.className?.toString().orEmpty()
                    var f = 0L
                    if (cn.contains("Button", ignoreCase = true)) f = f or (1L shl FlutterSemanticsNode.FLAG_IS_BUTTON)
                    if (cn.contains("EditText", ignoreCase = true)) f = f or (1L shl FlutterSemanticsNode.FLAG_IS_TEXT_FIELD)
                    if (cn.contains("Image", ignoreCase = true)) f = f or (1L shl FlutterSemanticsNode.FLAG_IS_IMAGE)
                    flags = f
                    if (info.isClickable ||
                        info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                    ) {
                        actions = actions or (1 shl FlutterSemanticsNode.ACTION_TAP)
                    }
                    info.getBoundsInScreen(tempRect)
                    if (!tempRect.isEmpty) {
                        precomputedScreenRect = Rect(tempRect)
                        left = tempRect.left.toFloat()
                        top = tempRect.top.toFloat()
                        right = tempRect.right.toFloat()
                        bottom = tempRect.bottom.toFloat()
                    }
                }
                val childCount = info.childCount
                for (i in 0 until childCount) {
                    val packed = runCatching { childIdGetter.invoke(info, i) as? Long }.getOrNull()
                        ?: continue
                    val childVid = extractVirtualId(packed)
                    node.childrenTraversal.add(childVid)
                    node.childrenHitTest.add(childVid)
                    if (visited.add(childVid)) {
                        queue.addLast(childVid)
                    }
                }
                if (vid == AccessibilityNodeProvider.HOST_VIEW_ID) {
                    rootVirtualId = vid
                }
                collected[vid] = node
            } finally {
                @Suppress("DEPRECATION")
                runCatching { info.recycle() }
            }
        }

        // 若 HOST_VIEW_ID(-1) 存在但只包了一层虚拟根，挂到 ROOT_NODE_ID(0) 方便统一 hitTest
        if (collected.size <= 1) return false
        if (!collected.containsKey(ROOT_NODE_ID) && collected.containsKey(rootVirtualId)) {
            collected[ROOT_NODE_ID] = collected.getValue(rootVirtualId)
        }
        val prevSize = nodes.size
        nodes = collected
        lastProviderSyncMs = now
        updateCount++
        if (collected.size != prevSize) {
            GvLog.d(TAG, "provider sync ok nodes=${collected.size}")
        }
        return true
    }

    private fun extractVirtualId(packedNodeId: Long): Int {
        val reflected = getVirtualDescendantIdMethod?.let { m ->
            runCatching { m.invoke(null, packedNodeId) as? Int }.getOrNull()
        }
        return reflected ?: (packedNodeId ushr 32).toInt()
    }

    private var probeSnapshotPending = false

    private fun maybeLogProbeSnapshot() {
        if (!probeSnapshotPending || nodes.isEmpty()) return
        probeSnapshotPending = false
        GvLog.i(TAG, "semantics snapshot nodes=${nodes.size} route=${routeName ?: "-"}")
        var logged = 0
        for (node in nodes.values) {
            if (logged++ >= 30) {
                GvLog.i(TAG, "… more nodes omitted")
                break
            }
            GvLog.i(TAG, "node $node")
        }
    }

    // ---------------------------------------------------------------- control

    /** 编辑模式开关 / 规则变化 / 引擎捕获后的统一开关决策 */
    fun refreshActivation() {
        if (!engineCaptured || !semanticsControlSupported) return
        val want = EditMode.isEnabled() || FlutterRuleManager.hasRules()
        if (want == semanticsRequested) return
        // 系统无障碍（TalkBack 等）开启时不主动关闭语义树，避免打断真实用户
        if (!want && systemAccessibilityOn()) return
        semanticsRequested = want
        postOnMain {
            val enabled = setSemanticsEnabledInternal(want)
            if (!want && enabled) {
                probeSnapshotPending = false
                nodes = emptyMap()
                routeName = null
                FlutterMaskController.clear()
            }
            if (want) {
                probeSnapshotPending = true
                // 开启语义后主动从 provider 同步一次，确保立即可命中与重放规则
                postOnMain(400L) {
                    if (syncFromProvider(force = true)) {
                        maybeLogProbeSnapshot()
                        FlutterMaskController.onTreeUpdated()
                    }
                }
            }
        }
    }

    private fun setSemanticsEnabledInternal(on: Boolean): Boolean {
        var any = false
        jniRefs.removeAll { it.get() == null }
        for (ref in jniRefs) {
            val jni = ref.get() ?: continue
            val attached = runCatching {
                jni.javaClass.getMethod("isAttached").invoke(jni) as? Boolean
            }.getOrNull()
            GvLog.d(TAG, "toggle semantics=$on attached=$attached jni=${System.identityHashCode(jni)}")
            val methods = semanticsMethodsFor(jni)
            if (methods.isEmpty()) continue
            for (method in methods) {
                any = runCatching {
                    method.invoke(jni, on)
                    true
                }.onFailure {
                    GvLog.w(TAG, "${method.name}($on) failed", it)
                }.getOrDefault(false) || any
            }
            // 部分 Flutter 3.x 引擎需要同步设置 ACCESSIBLE_NAVIGATION(1) 特性位才推送语义树
            runCatching {
                val featMethod = jni.javaClass.getDeclaredMethod(
                    "setAccessibilityFeatures",
                    Int::class.javaPrimitiveType,
                ).apply { isAccessible = true }
                featMethod.invoke(jni, if (on) 1 else 0)
            }
        }
        if (any) GvLog.i(TAG, "semantics -> $on (engines=${jniRefs.size})")
        return any
    }

    /**
     * 兼容各代 Flutter 引擎：新版引擎拆分出 `setSemanticsTreeEnabled` / `setSemanticsEnabledInNative`，
     * 仅调 `setSemanticsEnabled` 可能不触发 C++ 构建语义树，这里一并解析并按序触发。
     */
    private fun semanticsMethodsFor(jni: Any): List<java.lang.reflect.Method> {
        setSemanticsMethods?.let { cached ->
            if (cached.first == jni.javaClass) return cached.second
        }
        val names = listOf(
            "setSemanticsEnabled",
            "setSemanticsTreeEnabled",
            "setSemanticsEnabledInNative",
        )
        val found = ArrayList<java.lang.reflect.Method>(names.size)
        for (name in names) {
            runCatching {
                jni.javaClass.getDeclaredMethod(name, Boolean::class.javaPrimitiveType).apply {
                    isAccessible = true
                }
            }.getOrNull()?.let { found.add(it) }
        }
        if (found.isEmpty()) {
            semanticsControlSupported = false
            GvLog.w(TAG, "no semantics toggle method resolvable; flutter support disabled for this app")
            return emptyList()
        }
        GvLog.d(TAG, "resolved semantics toggles: ${found.joinToString(",") { it.name }}")
        setSemanticsMethods = jni.javaClass to found
        return found
    }

    fun onEditModeChanged(enabled: Boolean) {
        refreshActivation()
        if (enabled) {
            // 引擎开启语义有短暂延迟：延迟请求一次快照日志，便于真机核对
            postOnMain(1200L) { maybeLogProbeSnapshot() }
        }
    }

    // ------------------------------------------------------------------ query

    /** 捕获到的 FlutterView（可能为空：非 Flutter App / 定位失败） */
    fun flutterView(): View? = flutterViewRef?.get()?.takeIf { it.isAttachedToWindow }

    /**
     * 编辑命中判断：仅把 FlutterView 本体及其直接渲染表面（SurfaceView / TextureView /
     * FlutterImageView 等）视为 Flutter 表面。
     *
     * 嵌在 FlutterView 内部的原生 PlatformView（AndroidView、原生广告容器、WebView 等）
     * 不归此类，放行给 GodViewer 原生编辑流，支持真 GONE 与属性编辑。
     */
    fun isFlutterSurface(view: View?): Boolean {
        if (view == null) return false
        val captured = flutterViewRef?.get() ?: return false
        if (view === captured) return true
        if (view.parent === captured) {
            return isFlutterRenderSurface(view)
        }
        return false
    }

    private fun isFlutterRenderSurface(view: View): Boolean {
        if (view is android.view.SurfaceView || view is android.view.TextureView) return true
        // 原生 PlatformView 容器通常是 ViewGroup（如 PlatformViewWrapper / FlutterMutatorView）
        // 或标准原生控件；FlutterImageView 直接继承 View，类名可能被 R8 混淆。
        if (view is android.view.ViewGroup) return false
        if (view is android.widget.TextView || view is android.widget.ImageView) return false
        val cn = view.javaClass.name
        if (cn.startsWith("android.widget.") || cn.startsWith("android.webkit.")) return false
        return true
    }

    /** FlutterView 屏幕偏移写入 [out]；定位失败时返回 false */
    fun flutterViewLocation(out: IntArray): Boolean {
        val view = flutterView() ?: return false
        view.getLocationOnScreen(out)
        return true
    }

    /** FlutterView 屏幕像素矩形写入 [out]；未附着或尺寸无效时返回 false */
    fun flutterViewBounds(out: Rect): Boolean {
        val view = flutterView() ?: return false
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return false
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        out.set(loc[0], loc[1], loc[0] + w, loc[1] + h)
        return true
    }

    /**
     * 语义 hitTest：自根按 hitTest 顺序深度优先，返回手指下的最深节点。
     *
     * @param rawX/rawY 屏幕原始坐标
     * @param flutterViewLoc [flutterViewLocation] 的结果
     */
    fun hitTest(rawX: Float, rawY: Float, flutterViewLoc: IntArray): FlutterSemanticsNode? {
        // 每次点击前按节流同步最新 provider 语义树（防滚动/切页后坐标过期）
        syncFromProvider(force = nodes.isEmpty())
        val root = nodes[ROOT_NODE_ID] ?: nodes[AccessibilityNodeProvider.HOST_VIEW_ID] ?: return null
        val rect = Rect()
        val hit = hitDfs(root, rawX, rawY, flutterViewLoc, rect)
        // 若命中的是纯全屏容器根节点且没有任何语义文案，返回 null 交由区域框选兜底
        if (hit != null && hit.id == AccessibilityNodeProvider.HOST_VIEW_ID && hit.displayText() == null) {
            return null
        }
        return hit
    }

    private fun hitDfs(
        node: FlutterSemanticsNode,
        rawX: Float,
        rawY: Float,
        loc: IntArray,
        rect: Rect,
    ): FlutterSemanticsNode? {
        if (node.isHidden) return null
        if (!node.screenRect(loc, rect)) return null
        if (!rect.contains(rawX.toInt(), rawY.toInt())) return null
        for (childId in node.childrenHitTest) {
            if (childId >= ENGINE_NODE_ID_BASE) continue
            val child = nodes[childId] ?: continue
            hitDfs(child, rawX, rawY, loc, rect)?.let { return it }
        }
        return node
    }

    /** 按规则匹配节点（规则标识优先，其次文本） */
    fun findNodeForRule(rule: FlutterRule): FlutterSemanticsNode? {
        val ruleIdentifier = rule.identifier
        if (!ruleIdentifier.isNullOrBlank()) {
            nodes.values.firstOrNull { it.identifier == ruleIdentifier }?.let { return it }
        }
        val label = rule.label
        val value = rule.value
        if (label.isNullOrBlank() && value.isNullOrBlank()) return null
        return nodes.values.firstOrNull { node ->
            node.label == label && node.value == value &&
                (node.label != null || node.value != null)
        }
    }

    private fun postOnMain(delayMs: Long = 0L, task: () -> Unit) {
        if (delayMs > 0L) mainHandler.postDelayed(task, delayMs) else mainHandler.post(task)
    }

    /** 系统无障碍是否开启（开启时不主动关闭语义树，避免打断 TalkBack 用户） */
    private fun systemAccessibilityOn(): Boolean {
        val app = runCatching { AndroidAppCompat.currentApplication() }.getOrNull() ?: return false
        return runCatching {
            val am = app.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            am?.isEnabled == true
        }.getOrDefault(false)
    }
}
