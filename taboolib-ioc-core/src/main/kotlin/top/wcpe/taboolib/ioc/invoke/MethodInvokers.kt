package top.wcpe.taboolib.ioc.invoke

import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * 预热后的**多实参**调用器（实参以数组传入）。
 *
 * 入参语义（各路径一致）：
 * - [target]：**未绑定**的调用器用它作接收者；**已绑定**的调用器忽略它（传 null 即可）
 * - [args]：实参数组，按目标方法的形参顺序；无参传 null 或空数组均可
 */
internal fun interface MethodInvoker {
    fun invoke(target: Any?, args: Array<out Any?>?): Any?
}

/**
 * 预热后的**单实参**调用器。
 *
 * 单独一个类型而不是复用 [MethodInvoker]：通知链的最热路径（`@Around` 的每次调用、
 * `@AfterReturning` 的每次成功返回、`@AfterThrowing`）都走这里，
 * 复用数组版本会让每次调用多一次 `arrayOf(...)` 分配 —— 在高频业务下这正是 GC 压力的主要来源。
 */
internal fun interface SingleArgInvoker {
    fun invoke(arg: Any?): Any?
}

/** 预热后的**无实参**调用器（生命周期回调、无参通知）。 */
internal fun interface NoArgInvoker {
    fun invoke(): Any?
}

/**
 * 方法调用器的**预热工厂**：一次性把 `Method` 变成调用器，之后每次调用零反射。
 *
 * ## 为什么要有这一层
 *
 * 改之前，容器里 44 处 `Method.invoke` 散落在 AOP、注入、生命周期、作用域、扫描器里。
 * 每处各自处理「怎么调、怎么解包异常、访问不到怎么办」，必然各有各的偏差：
 * 有的解包 `InvocationTargetException`，有的不解包（于是同一个异常在走反射兜底与走
 * `MethodHandle` 时类型不一样，业务代码 catch 不到）。集中到一个出口，这些差异才消失。
 *
 * ## 三级策略（越靠前越好，逐级降级）
 *
 * 1. **`privateLookupIn` + `unreflect`**（JDK 9+）：连非 public 类、private 方法也能拿到句柄。
 *    插件类都在 unnamed module 上，这条路在真机上几乎必成。
 * 2. **`MethodHandles.lookup()` + `unreflect`**：对 public 类/方法有效（Java 8 上只有这一级）。
 * 3. **`Method.invoke`**：真正的兜底。语义与改造前逐字一致，保证行为不回退。
 *
 * 编译目标是 1.8，因此 `privateLookupIn` 只能按名字探测（见 [PRIVATE_LOOKUP_IN]）。
 *
 * ## 句柄缓存（没有它这套改造反而会变慢）
 *
 * `unreflect` + `asSpreader` + `asType` 是**重建句柄**的重活（首次还要生成 LambdaForm）。
 * 若每次调用都现做，性能会比直接 `Method.invoke` 更差 —— 这一点必须明确：
 * **缓存是这套改造能成立的前提，不是优化项**。缓存粒度是「每个 [Method] 一份已适配到
 * `(Object, Object[])Object` 的未绑定句柄」，绑定接收者只是再 `bindTo` 一次（廉价）。
 *
 * ## 异常语义（关键）
 *
 * 反射路径的 `InvocationTargetException` **统一解包**为原始异常，与 `MethodHandle` 的
 * 原生行为对齐。这样「目标方法抛了什么」对调用方永远是同一个异常实例，
 * 不因本次是走句柄还是走反射而变化。
 */
internal object MethodInvokers {

    private val OBJECT: Class<*> = Any::class.java
    private val ARGS: Class<Array<Any?>> = Array<Any?>::class.java
    private val ARGS_TYPE: MethodType = MethodType.methodType(OBJECT, ARGS)
    private val BOUND_TYPE: MethodType = MethodType.methodType(OBJECT, OBJECT, ARGS)
    private val SINGLE_TYPE: MethodType = MethodType.methodType(OBJECT, OBJECT)
    private val NO_ARG_TYPE: MethodType = MethodType.methodType(OBJECT)
    private val NO_ARGS: Array<Any?> = arrayOfNulls(0)

    /**
     * JDK 9+ 的 `MethodHandles.privateLookupIn(Class, Lookup)`；Java 8 上为 null。
     *
     * 用 `getMethod(name, 参数类型...)` 精确取，不枚举。
     */
    private val PRIVATE_LOOKUP_IN: Method? = try {
        MethodHandles::class.java.getMethod(
            "privateLookupIn",
            Class::class.java,
            MethodHandles.Lookup::class.java,
        )
    } catch (e: Throwable) {
        null
    }

    /**
     * 实例方法的句柄缓存：`(Method)` → 已适配为 `(Object receiver, Object[] args) -> Object` 的**未绑定**句柄。
     */
    private val unboundHandles = ConcurrentHashMap<Method, MethodHandle>()

    /**
     * **原生态**句柄缓存：`(Method)` → 未做任何 `asSpreader` / `asType` 适配的 `unreflect` 结果。
     *
     * 为什么不能复用 [unboundHandles]：那个句柄已经把形参 spread 成 `Object[]` 了。
     * 而 `asType` **不能增减参数个数**（只能改类型），所以想把「已展开的句柄」变回
     * 单参/无参形态是做不到的 —— 尝试的结果是运行期 `ClassCastException`
     * （把单个实参当成 `Object[]`，或反过来）。
     * 单参/无参这两类高频形态必须从原生态句柄 `bindTo` 后再 `asType`：
     * 绑定接收者会减掉 1 个参数，正好把「N 个形参」变成「N-1 个显式参数」，个数天然吻合。
     */
    private val rawHandles = ConcurrentHashMap<Method, MethodHandle>()

    /**
     * 静态方法的句柄缓存：`(Method)` → 已适配为 `(Object[] args) -> Object` 的句柄。
     *
     * 与实例方法分开两个表：静态句柄没有接收者参数，入参形态不同，混在一起每次都要 `asType`。
     */
    private val staticHandles = ConcurrentHashMap<Method, MethodHandle>()

    // ────────────────────────────── 工厂 ──────────────────────────────

    /**
     * 绑定接收者、按实参数组调用：调用时忽略传入的 target。
     *
     * 用于「接收者固定」的场景：代理路径的目标方法、`@Before`/`@After` 通知（切面实例固定）、
     * 注入方法调用。
     */
    fun bind(target: Any, method: Method): MethodInvoker {
        val handle = attempt { unboundHandle(method).bindTo(target) }
            ?: return reflective(method, target)
        val primitives = primitiveIndices(method)
        // 无基本类型形参（绝大多数情况）：直接返回零额外开销的闭包
        if (primitives == null) {
            return MethodInvoker { _, args -> handle.invoke(args ?: NO_ARGS) }
        }
        return MethodInvoker { _, args ->
            rejectNullForPrimitives(method, primitives, args)
            handle.invoke(args ?: NO_ARGS)
        }
    }

    /**
     * 绑定接收者、单实参调用：热路径零数组分配。
     *
     * 用于 `@Around`（收 MethodInvocation）、`@AfterReturning`（收返回值）、
     * `@AfterThrowing`（收异常）。参数个数不为 1 时不会走到句柄（适配失败自动降级）。
     */
    fun bindSingle(target: Any, method: Method): SingleArgInvoker {
        if (method.parameterCount != 1) {
            // 签名不符时保留旧行为：把单个实参包成数组交给目标（反射会报出清晰错误）
            return SingleArgInvoker { arg -> invokeReflectively(method, target, arrayOf(arg)) }
        }
        val handle = attempt { rawHandle(method).bindTo(target).asType(SINGLE_TYPE) }
            ?: return SingleArgInvoker { arg -> invokeReflectively(method, target, arrayOf(arg)) }
        if (!method.parameterTypes[0].isPrimitive) {
            return SingleArgInvoker { arg -> handle.invoke(arg) }
        }
        return SingleArgInvoker { arg ->
            rejectNullForPrimitives(method, intArrayOf(0), arrayOf(arg))
            handle.invoke(arg)
        }
    }

    /**
     * 绑定接收者、无实参调用。
     *
     * 用于生命周期回调（`@PostConstruct` / `@PostEnable` / `@PreDestroy`）与无参通知。
     */
    fun bindNone(target: Any, method: Method): NoArgInvoker {
        if (method.parameterCount != 0) {
            // 签名不符时保留旧行为：直接抛给调用方，而不是默默吞掉参数
            return NoArgInvoker { invokeReflectively(method, target, null) }
        }
        val handle = attempt { rawHandle(method).bindTo(target).asType(NO_ARG_TYPE) }
        return if (handle != null) NoArgInvoker { handle.invoke() }
        else NoArgInvoker { invokeReflectively(method, target, null) }
    }

    /**
     * 不绑定接收者：每次调用传入 target。
     *
     * 用于「一个方法、多个实例」的场景：懒加载代理（首次调用才知道真实实例）、
     * 扫描器把 `ReflexClass` 转成 `Class`（同一个转换方法作用于上千个对象）。
     *
     * 静态方法会自动转到 [static]（静态句柄没有接收者参数）。
     */
    fun unbound(method: Method): MethodInvoker =
        if (Modifier.isStatic(method.modifiers)) static(method) else instanceInvoker(method)

    /**
     * 无接收者的调用器：静态方法用，或接收者已在别处绑定。
     */
    fun static(method: Method): MethodInvoker {
        val handle = if (Modifier.isStatic(method.modifiers)) {
            attempt { staticHandle(method) }
        } else {
            // 非静态方法被当作静态调用：退回反射（反射会报出清晰错误）
            null
        }
        return if (handle != null) MethodInvoker { _, args -> handle.invoke(args ?: NO_ARGS) }
        else reflective(method, null)
    }

    /**
     * 按「宿主类 + 方法名 + JVM 描述符」准备**未绑定**的调用器。
     *
     * 编译期织入路径专用：构建期就把方法名与描述符算好写进字节码，
     * 运行期不需要反射解析方法（只用描述符构造 [MethodType]）。
     */
    fun unboundByName(owner: Class<*>, name: String, descriptor: String): MethodInvoker {
        val type = attempt { MethodType.fromMethodDescriptorString(descriptor, owner.classLoader) }
            ?: return reflectiveByName(owner, name, descriptor)
        val built = attempt {
            val handle = (lookupFor(owner) ?: MethodHandles.lookup()).findVirtual(owner, name, type)
                .asSpreader(ARGS, type.parameterCount())
                .asType(BOUND_TYPE)
            MethodInvoker { target, args -> handle.invoke(target, args ?: NO_ARGS) }
        }
        return built ?: reflectiveByName(owner, name, descriptor)
    }

    // ────────────────────────────── 句柄缓存与构造 ──────────────────────────────

    /** 实例方法：直接包装缓存的未绑定句柄，零额外分配。 */
    private fun instanceInvoker(method: Method): MethodInvoker {
        val handle = attempt { unboundHandle(method) } ?: return reflective(method, null)
        val primitives = primitiveIndices(method)
        if (primitives == null) {
            return MethodInvoker { target, args -> handle.invoke(target, args ?: NO_ARGS) }
        }
        return MethodInvoker { target, args ->
            rejectNullForPrimitives(method, primitives, args)
            handle.invoke(target, args ?: NO_ARGS)
        }
    }

    // ────────────────────────── 基本类型形参的 null 语义 ──────────────────────────

    /**
     * 找出形参中的**基本类型**位置；没有则返回 null（调用方据此返回零开销的闭包）。
     *
     * 这一小段专门解决一个很容易被忽略的语义偏差：
     * 给基本类型形参传 `null` 时，`Method.invoke` 抛 **IllegalArgumentException**
     * （"argument type mismatch"），而 `MethodHandle.asType` 的拆箱会抛 **NPE**。
     * 两者都是抛，但类型不同——上游若写了 `catch (IllegalArgumentException)` 做容错，
     * 改成句柄后会静默失效，表现为“同一个输入，以前能捕获，现在崩了”。
     *
     * 不能因此放弃句柄（代理路径的目标方法带 int/long 参数是**常见热路径**，
     * 一律退回反射会把性能收益全丢掉），也不能不管（异常类型就变异了）。
     * 取舍：**在绑定阶段就分流**——没有基本类型形参时完全不检查（零开销）；
     * 有的话，只在调用时比一下那几个位置的 null，抛与反射同类型的异常。
     */
    private fun primitiveIndices(method: Method): IntArray? {
        val types = method.parameterTypes
        var found: IntArray? = null
        for (i in types.indices) {
            if (types[i].isPrimitive) {
                found = (found ?: IntArray(0)) + i
            }
        }
        return found
    }

    /** 把 null 传给基本类型形参时，抛与反射一致的异常类型。 */
    private fun rejectNullForPrimitives(
        method: Method,
        primitives: IntArray,
        args: Array<out Any?>?,
    ) {
        if (args == null) return
        for (index in primitives) {
            if (index < args.size && args[index] == null) {
                throw IllegalArgumentException(
                    "argument type mismatch: ${method.declaringClass.name}.${method.name}() " +
                        "第 $index 个形参是基本类型 ${method.parameterTypes[index].name}，不能接收 null"
                )
            }
        }
    }

    /**
     * 取（或首次构建）**原生态**句柄（未做形态适配）。
     *
     * 单参 / 无参的绑定式调用器必须从这里出发（理由见 [rawHandles] 的注释）。
     */
    private fun rawHandle(method: Method): MethodHandle =
        rawHandles.computeIfAbsent(method) { handleFor(it) }

    /**
     * 取（或首次构建）**未绑定**实例方法句柄，类型恒为 `(Object receiver, Object[] args) -> Object`。
     *
     * 这是整套改造的性能基石：`unreflect` / `asSpreader` / `asType` 只在这条路径上发生一次，
     * 之后所有调用（不管是代理、织入还是注入）都复用同一个句柄。
     */
    private fun unboundHandle(method: Method): MethodHandle =
        unboundHandles.computeIfAbsent(method) {
            handleFor(it)
                .asSpreader(ARGS, it.parameterCount)
                .asType(BOUND_TYPE)
        }

    /** 静态方法句柄，类型恒为 `(Object[] args) -> Object`。 */
    private fun staticHandle(method: Method): MethodHandle =
        staticHandles.computeIfAbsent(method) {
            handleFor(it)
                .asSpreader(ARGS, it.parameterCount)
                .asType(ARGS_TYPE)
        }

    /**
     * 取到方法句柄：先试私有查找，再试普通查找。
     *
     * 都失败抛 [NoSuchMethodException]（由调用方转到反射兜底）——
     * 句柄拿不到是预期情形（Bootstrap 加载的类、被模块系统封住的包），不是错误。
     */
    private fun handleFor(method: Method): MethodHandle {
        lookupFor(method.declaringClass)?.let { lookup ->
            val handle = attempt { lookup.unreflect(method) }
            if (handle != null) return handle
        }
        attempt { return MethodHandles.lookup().unreflect(method) }
        // 拿到句柄前最后一步：放开访问后再试一次普通查找。
        // 对 Java 8 的非同包 private 成员仍无效，但能让反射兜底路径访问 private 成员。
        attempt { method.isAccessible = true }
        throw NoSuchMethodException("无法为 ${method.declaringClass.name}#${method.name} 取得方法句柄")
    }

    /**
     * 取得对指定类具备私有访问能力的 Lookup；Java 8 或受限模块返回 null。
     */
    private fun lookupFor(type: Class<*>): MethodHandles.Lookup? {
        val factory = PRIVATE_LOOKUP_IN ?: return null
        return attempt {
            factory.invoke(null, type, MethodHandles.lookup()) as? MethodHandles.Lookup
        }
    }

    // ────────────────────────────── 反射兜底 ──────────────────────────────

    /**
     * 反射兜底：与改造前的 `Method.invoke` 逐字对齐，只多做一件事——解包
     * `InvocationTargetException`，让两条路径抛出的异常类型一致。
     */
    private fun reflective(method: Method, target: Any?): MethodInvoker =
        MethodInvoker { _, args -> invokeReflectively(method, target, args) }

    /** 反射调用 + 异常解包。三条兜底路径共用，避免再写第二份解包逻辑。 */
    private fun invokeReflectively(method: Method, target: Any?, args: Array<out Any?>?): Any? {
        attempt { method.isAccessible = true }
        try {
            return method.invoke(target, *((args ?: NO_ARGS) as Array<Any?>))
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    private fun reflectiveByName(owner: Class<*>, name: String, descriptor: String): MethodInvoker {
        val method = attempt {
            val type = MethodType.fromMethodDescriptorString(descriptor, owner.classLoader)
            owner.getDeclaredMethod(name, *type.parameterArray())
        }
        return if (method == null) {
            MethodInvoker { _, _ ->
                throw IllegalStateException("[IoC] 无法定位织入的原始方法 $name$descriptor (${owner.name})")
            }
        } else {
            // 未绑定形态：接收者由调用方每次传入
            MethodInvoker { target, args -> invokeReflectively(method, target, args) }
        }
    }

    /**
     * 引导阶段的容错：句柄准备失败是预期分支，不该让异常冒到调用方。
     * 这里的 `attempt` 接 `Throwable` 一切，恰好匹配「拿不到就降级」的语义。
     */
    private inline fun <T> attempt(block: () -> T): T? = try {
        block()
    } catch (t: Throwable) {
        null
    }

    /** 测试支撑：当前运行时是否支持 `privateLookupIn`（决定 private 成员的覆盖路径）。 */
    internal fun supportsPrivateLookup(): Boolean = PRIVATE_LOOKUP_IN != null

    /** 测试支撑：清空句柄缓存，验证降级路径时使用。 */
    internal fun clearCaches() {
        unboundHandles.clear()
        rawHandles.clear()
        staticHandles.clear()
    }
}
