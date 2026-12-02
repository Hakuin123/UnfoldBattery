package dev.hk256.unfoldbattery

import android.util.Log
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 解决 ColorOS 16 在存在桌面流体云时，下拉通知/控制中心状态栏电量百分比被折叠的问题。
 *
 * 核心机理：
 * BatteryViewModel 构造时将同一个 MutableStateFlow 引用同时传给了 homeInteractor（可写）
 * 与 qsInteractor（只读），而 ForceShowStyleInteractor 在面板展开期间会丢弃恢复值，导致
 * 桌面流体云触发的 forceShowStyle = 1 在下拉后跨页面锁死在 qs / qsSplit 上。
 * 因此只需在 BatteryViewModel 构造期间为 qsInteractor 分配独立的 MutableStateFlow(0)，
 * 即可在不影响桌面端流体云避让的前提下，解除控制中心与通知中心的跨页面状态锁死。
 */
class UnfoldBatteryModule : XposedModule() {

    companion object {
        private const val TAG = "UnfoldBattery"
        private const val TARGET_PACKAGE = "com.android.systemui"
        private const val BATTERY_VIEW_MODEL_CLASS =
            "com.oplus.systemui.statusbar.pipeline.battery.ui.viewmodel.BatteryViewModel"
        private const val MUTABLE_STATE_FLOW_CLASS = "kotlinx.coroutines.flow.MutableStateFlow"
        private const val STATE_FLOW_KT_CLASS = "kotlinx.coroutines.flow.StateFlowKt"
        private const val DEFAULT_CTOR_MARKER_CLASS = "kotlin.jvm.internal.DefaultConstructorMarker"

        private const val HOOK_ID_BATTERY_VM_CTOR = "battery_view_model_ctor"
        private const val HOOK_ID_FORCE_SHOW_INTERACTOR_CTOR = "force_show_style_interactor_ctor"
    }

    @Volatile
    private var currentProcessName: String? = null
    private val hooksInstalled = AtomicBoolean(false)

    /**
     * 记录当前线程正处于 BatteryViewModel 构造过程及捕获到的共享流，
     * 避免影响 BatteryViewModel 之外可能存在的其他调用方。
     */
    private class BatteryVmConstructionContext {
        var depth: Int = 0
        var sharedFlow: Any? = null

        // 记录本层已替换出的独立流，避免 3 参合成构造委托调用 4 参主构造时重复分配
        var isolatedFlow: Any? = null
    }

    // 用活动构造计数在非构造路径短路，避免 ThreadLocal.get() 在 ThreadLocalMap 中写入 null 槽位
    private val activeVmConstructions = AtomicInteger(0)
    private val constructionContext = ThreadLocal<BatteryVmConstructionContext>()

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        super.onModuleLoaded(param)
        currentProcessName = param.processName
        log(Log.INFO, TAG, "模块已加载，进程: ${param.processName}")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        super.onPackageReady(param)
        if (param.packageName != TARGET_PACKAGE) return
        val processName = currentProcessName
        if (processName != null && processName != TARGET_PACKAGE) {
            log(Log.DEBUG, TAG, "跳过非主进程: $processName")
            return
        }
        if (!hooksInstalled.compareAndSet(false, true)) return

        installHooks(param.classLoader)
    }

    private data class InteractorCtorCandidate(
        val ctor: Constructor<*>,
        val flowParamIndex: Int,
        val boolParamIndices: List<Int>,
        val trailingMaskIndex: Int?
    )

    private fun installHooks(classLoader: ClassLoader) {
        val installedHandles = mutableListOf<HookHandle>()
        try {
            val batteryVmClass = Class.forName(BATTERY_VIEW_MODEL_CLASS, false, classLoader)
            val interactorClass = resolveInteractorClass(batteryVmClass)
            if (interactorClass == null) {
                log(Log.ERROR, TAG, "未能在 BatteryViewModel 中定位 ForceShowStyleInteractor 类")
                return
            }

            val mutableStateFlowClass = Class.forName(MUTABLE_STATE_FLOW_CLASS, false, classLoader)
            val stateFlowFactory = resolveStateFlowFactory(classLoader)
            val defaultCtorMarker = runCatching {
                Class.forName(DEFAULT_CTOR_MARKER_CLASS, false, classLoader)
            }.getOrNull()

            val vmConstructors =
                filterPrimaryConstructors(batteryVmClass.declaredConstructors, defaultCtorMarker)
            val interactorCandidates = findInteractorCandidates(
                interactorClass = interactorClass,
                mutableStateFlowClass = mutableStateFlowClass,
                defaultCtorMarker = defaultCtorMarker
            )

            if (vmConstructors.isEmpty() || interactorCandidates.isEmpty()) {
                log(
                    Log.ERROR,
                    TAG,
                    "未能匹配有效构造函数，跳过 Hook (BatteryViewModel=${vmConstructors.size}, ${interactorClass.simpleName}=${interactorCandidates.size})"
                )
                return
            }

            hookBatteryViewModelConstructors(vmConstructors, installedHandles)
            hookInteractorConstructors(interactorCandidates, stateFlowFactory, installedHandles)

            log(
                Log.INFO,
                TAG,
                "已成功挂载 SystemUI 电池状态流解耦 Hook (${interactorClass.name}, vmCtors=${vmConstructors.size}, interactorCtors=${interactorCandidates.size})"
            )
        } catch (t: Throwable) {
            installedHandles.forEach { handle -> runCatching { handle.unhook() } }
            log(Log.ERROR, TAG, "挂载电池状态流解耦 Hook 失败，已回滚 ${installedHandles.size} 个 Hook", t)
        }
    }

    /**
     * 从已知的 BatteryViewModel 字段动态解析 ForceShowStyleInteractor 的真实类，
     * 避免硬编码其所在子包名导致跨固件版本兼容失败。
     */
    private fun resolveInteractorClass(batteryVmClass: Class<*>): Class<*>? {
        val preferredFieldNames = listOf("qsInteractor", "homeInteractor", "keyguardInteractor")
        for (name in preferredFieldNames) {
            runCatching { batteryVmClass.getDeclaredField(name).type }
                .getOrNull()
                ?.let { return it }
        }
        return batteryVmClass.declaredFields
            .firstOrNull { it.type.simpleName.contains("ForceShowStyleInteractor") }
            ?.type
    }

    /**
     * 查找 kotlinx.coroutines.flow.StateFlowKt.MutableStateFlow(Object) 工厂方法，
     * 用于为 qsInteractor 生成独立且初始值为 0 的 MutableStateFlow。
     */
    private fun resolveStateFlowFactory(classLoader: ClassLoader): Method {
        val stateFlowKtClass = Class.forName(STATE_FLOW_KT_CLASS, false, classLoader)
        return stateFlowKtClass.getDeclaredMethod("MutableStateFlow", Any::class.java).apply {
            isAccessible = true
        }
    }

    private fun hookBatteryViewModelConstructors(
        constructors: List<Constructor<*>>,
        installedHandles: MutableList<HookHandle>
    ) {
        constructors.forEachIndexed { index, ctor ->
            val handle = hook(ctor)
                .setId("${HOOK_ID_BATTERY_VM_CTOR}_$index")
                .setPriority(PRIORITY_DEFAULT)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val ctx = constructionContext.get()
                        ?: BatteryVmConstructionContext().also { constructionContext.set(it) }
                    ctx.depth++
                    activeVmConstructions.incrementAndGet()
                    try {
                        chain.proceed()
                    } finally {
                        ctx.depth--
                        if (ctx.depth <= 0) {
                            constructionContext.remove()
                        }
                        activeVmConstructions.decrementAndGet()
                    }
                }
            installedHandles += handle
        }
    }

    private fun findInteractorCandidates(
        interactorClass: Class<*>,
        mutableStateFlowClass: Class<*>,
        defaultCtorMarker: Class<*>?
    ): List<InteractorCtorCandidate> {
        val constructors =
            filterPrimaryConstructors(interactorClass.declaredConstructors, defaultCtorMarker)
        return constructors.mapNotNull { ctor ->
            val paramTypes = ctor.parameterTypes
            val flowParamIndex =
                paramTypes.indexOfFirst { mutableStateFlowClass.isAssignableFrom(it) }
            val boolParamIndices = paramTypes.indices.filter {
                paramTypes[it] == java.lang.Boolean.TYPE || paramTypes[it] == java.lang.Boolean::class.java
            }
            // 目标固件经 R8 优化后，qsInteractor 走 (MutableStateFlow, Flow, int mask) 合成构造，
            // 不含 boolean 与 DefaultConstructorMarker，且 Kotlin 默认参数掩码位于末尾 int 形参。
            val trailingMaskIndex = paramTypes.lastIndex.takeIf {
                it > flowParamIndex &&
                        (paramTypes[it] == Integer.TYPE || paramTypes[it] == Integer::class.java)
            }
            if (flowParamIndex < 0 || (boolParamIndices.isEmpty() && trailingMaskIndex == null)) {
                null
            } else {
                InteractorCtorCandidate(ctor, flowParamIndex, boolParamIndices, trailingMaskIndex)
            }
        }
    }

    private fun hookInteractorConstructors(
        candidates: List<InteractorCtorCandidate>,
        stateFlowFactory: Method,
        installedHandles: MutableList<HookHandle>
    ) {
        candidates.forEachIndexed { index, candidate ->
            val (ctor, flowParamIndex, boolParamIndices, trailingMaskIndex) = candidate
            val handle = hook(ctor)
                .setId("${HOOK_ID_FORCE_SHOW_INTERACTOR_CTOR}_$index")
                .setPriority(PRIORITY_DEFAULT)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    if (activeVmConstructions.get() == 0) {
                        return@intercept chain.proceed()
                    }
                    val ctx = constructionContext.get() ?: return@intercept chain.proceed()
                    if (ctx.depth <= 0) {
                        return@intercept chain.proceed()
                    }

                    val args = chain.args
                    val incomingFlow = args[flowParamIndex] ?: return@intercept chain.proceed()
                    if (incomingFlow === ctx.isolatedFlow) {
                        return@intercept chain.proceed()
                    }

                    val matchesSharedFlow =
                        ctx.sharedFlow == null || ctx.sharedFlow === incomingFlow
                    val isQsInteractor = when {
                        boolParamIndices.size == 1 -> {
                            val canWriteForceStyle = args[boolParamIndices[0]] as? Boolean
                            matchesSharedFlow && canWriteForceStyle == false
                        }

                        boolParamIndices.isNotEmpty() -> {
                            matchesSharedFlow && boolParamIndices.any { args[it] == false }
                        }
                        // 无 boolean 形参时仅匹配末尾非零 int 默认参数掩码的合成构造（排除 keyguard 的 null 传参）
                        else -> {
                            val mask = trailingMaskIndex?.let { args[it] as? Int } ?: 0
                            matchesSharedFlow && mask != 0
                        }
                    }

                    if (!isQsInteractor) {
                        // 记录 homeInteractor 使用的共享流，保持桌面端原有流体云避让行为不变
                        if (ctx.sharedFlow == null) {
                            ctx.sharedFlow = incomingFlow
                        }
                        return@intercept chain.proceed()
                    }

                    if (ctx.sharedFlow == null) {
                        ctx.sharedFlow = incomingFlow
                    }
                    val isolatedFlow = stateFlowFactory.invoke(null, 0)
                    if (isolatedFlow == null) {
                        log(Log.ERROR, TAG, "创建独立 MutableStateFlow(0) 返回空值，回退原始参数")
                        return@intercept chain.proceed()
                    }
                    val modifiedArgs = args.toTypedArray()
                    modifiedArgs[flowParamIndex] = isolatedFlow
                    log(Log.INFO, TAG, "已为 qsInteractor 分配独立的 forceShowStyle 状态流(0)")

                    val prevIsolatedFlow = ctx.isolatedFlow
                    ctx.isolatedFlow = isolatedFlow
                    try {
                        chain.proceed(modifiedArgs)
                    } finally {
                        ctx.isolatedFlow = prevIsolatedFlow
                    }
                }
            installedHandles += handle
        }
    }

    /**
     * 过滤掉 Kotlin 自动生成的带 DefaultConstructorMarker 的合成构造函数，
     * 避免与主构造函数双重触发拦截。
     */
    private fun filterPrimaryConstructors(
        constructors: Array<Constructor<*>>,
        defaultCtorMarker: Class<*>?
    ): List<Constructor<*>> {
        if (defaultCtorMarker == null) return constructors.toList()
        return constructors.filter { ctor ->
            ctor.parameterTypes.none { it == defaultCtorMarker }
        }
    }
}
