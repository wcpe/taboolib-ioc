package top.wcpe.taboolib.ioc.aop

import top.wcpe.taboolib.ioc.bean.AdviceType
import top.wcpe.taboolib.ioc.bean.Advisor
import top.wcpe.taboolib.ioc.bean.MethodInvocation
import top.wcpe.taboolib.ioc.bean.MethodInvocationChain
import top.wcpe.taboolib.ioc.invoke.MethodInvokers
import java.lang.reflect.Method
import java.util.ArrayDeque

/**
 * 预热后的通知调用器。
 *
 * 入参语义按通知类型约定：
 * - `@Around` → [MethodInvocation]
 * - `@Before` / `@After` → 目标方法参数数组（可为 null）
 * - `@AfterReturning` → 返回值
 * - `@AfterThrowing` → 异常对象
 */
internal fun interface AdviceInvoker {
    fun invoke(payload: Any?): Any?
}

/**
 * 预热后的目标调用器（**按调用传入 target**，因此可被「代理」与「编译期织入」两条路径共用）。
 *
 * 代理路径在准备阶段就把接收者绑定进 `MethodHandle`，忽略传入的 target；
 * 织入路径使用**未绑定**句柄，接收者取每次调用传入的实例。
 */
internal fun interface TargetInvoker {
    fun invoke(target: Any, args: Array<out Any?>?): Any?
}

/**
 * 通知与目标方法调用的**预热工厂**。
 *
 * 句柄获取、访问权限降级与异常解包全部下沉到 [MethodInvokers]——本对象只负责
 * 「把通知的语义形状（单参数 / 无参 / 按目标形参展开）映射到对应的调用器形态」。
 * 改造前这里自带一份 `Method.invoke` 兜底，与 [InterceptorChain]、注入器各写一份，
 * 三处对 `InvocationTargetException` 的处理各不相同；现在只有一处。
 */
internal object AopInvokers {

    fun prepareAdvice(advisor: Advisor): AdviceInvoker {
        val method = advisor.adviceMethod
        val instance = advisor.aspectInstance
        val count = method.parameterCount
        return when (advisor.adviceType) {
            // @Around 收的是 MethodInvocation，恒为单参数——用单参数句柄，热路径不分配实参数组
            AdviceType.AROUND -> {
                val invoker = MethodInvokers.bindSingle(instance, method)
                AdviceInvoker { payload -> invoker.invoke(payload) }
            }

            // @Before / @After 收目标方法的实参数组
            AdviceType.BEFORE, AdviceType.AFTER -> if (count == 0) {
                val invoker = MethodInvokers.bindNone(instance, method)
                AdviceInvoker { invoker.invoke() }
            } else {
                val invoker = MethodInvokers.bind(instance, method)
                AdviceInvoker { payload -> invoker.invoke(null, payload as Array<out Any?>?) }
            }

            // @AfterReturning / @AfterThrowing 收返回值或异常对象
            AdviceType.AFTER_RETURNING, AdviceType.AFTER_THROWING -> when (count) {
                0 -> {
                    val invoker = MethodInvokers.bindNone(instance, method)
                    AdviceInvoker { invoker.invoke() }
                }

                1 -> {
                    val invoker = MethodInvokers.bindSingle(instance, method)
                    AdviceInvoker { payload -> invoker.invoke(payload) }
                }

                // 多参数签名在扫描期已被拒绝（AspectScanner 强制 ≤ 1）。
                // 旧实现是 `method.invoke(instance, payload)` —— 把 payload 当**单个实参**传，
                // 于是个数不对时反射抛 IllegalArgumentException。
                // 这里刻意用 bindSingle 而不是 bind：bindSingle 在 parameterCount != 1 时
                // 自动降级到反射的写法（同样单实参），仍能抛出与改造前一致的异常。
                // 改成 bind（数组展开）会让 payload 被强转成 Array 而抛 ClassCastException，
                // 异常类型变了，上层按 IllegalArgumentException 做的容错就会失效。
                else -> {
                    val invoker = MethodInvokers.bindSingle(instance, method)
                    AdviceInvoker { payload -> invoker.invoke(payload) }
                }
            }
        }
    }

    /** 代理路径：接收者绑定进句柄。 */
    fun prepareTarget(target: Any, method: Method): TargetInvoker {
        val invoker = MethodInvokers.bind(target, method)
        return TargetInvoker { _, args -> invoker.invoke(null, args) }
    }

    /**
     * 织入路径：按「宿主类 + 方法名 + 描述符」准备**未绑定**句柄（接收者由调用方传入）。
     *
     * @param owner 宿主类
     * @param name 方法名（织入后原始方法体的名字，形如 `xxx$ioc$original`）
     * @param descriptor JVM 方法描述符，如 `(I)I`
     */
    fun prepareUnboundTarget(owner: Class<*>, name: String, descriptor: String): TargetInvoker {
        val invoker = MethodInvokers.unboundByName(owner, name, descriptor)
        return TargetInvoker { target, args -> invoker.invoke(target, args) }
    }
}

/**
 * 一个被切面命中的方法对应的**预热调用计划**：通知已按类型分好组、目标方法已绑定句柄，
 * 运行期不再做切点匹配、不再建链、不再反射。
 *
 * 同一个计划可被**代理**路径（每个 Bean 一份）与**编译期织入**路径（每个类一份）共用。
 */
internal class AopPlan(
    private val before: Array<AdviceInvoker>,
    private val around: Array<AdviceInvoker>,
    private val after: Array<AdviceInvoker>,
    private val afterReturning: Array<AdviceInvoker>,
    private val afterThrowing: Array<AdviceInvoker>,
    private val targetInvoker: TargetInvoker,
    val method: Method
) {

    fun execute(target: Any, args: Array<out Any?>?): Any? {
        val invocation = INVOCATIONS.acquire()
        try {
            invocation.bind(this, target, args)
            for (i in before.indices) {
                before[i].invoke(args)
            }
            var result: Any? = null
            var thrown: Throwable? = null
            try {
                result = if (around.isNotEmpty()) invocation.proceed() else invokeTarget(target, args)
            } catch (t: Throwable) {
                thrown = t
            } finally {
                for (i in after.indices) {
                    runCatching { after[i].invoke(args) }
                }
            }
            if (thrown != null) {
                for (i in afterThrowing.indices) {
                    runCatching { afterThrowing[i].invoke(thrown) }
                }
                throw thrown
            }
            for (i in afterReturning.indices) {
                runCatching { afterReturning[i].invoke(result) }
            }
            return result
        } finally {
            INVOCATIONS.release(invocation)
        }
    }

    /** 由 [ReusableInvocation.proceed] 驱动：依次走完 @Around 链，最后落到目标方法。 */
    internal fun proceedFrom(invocation: ReusableInvocation): Any? {
        val index = invocation.cursor
        if (index < around.size) {
            invocation.cursor = index + 1
            return around[index].invoke(invocation)
        }
        return invokeTarget(invocation.target, invocation.arguments)
    }

    private fun invokeTarget(target: Any, args: Array<out Any?>?): Any? = targetInvoker.invoke(target, args)
}

/**
 * 可**重复绑定**的 [MethodInvocation] 实现 —— 热路径上不再每次新建对象。
 *
 * 复用是安全的：实例按线程池化（`acquire`/`release`），嵌套的受切调用会各自拿到
 * 独立实例；绑定后 `target` / `method` / `arguments` 始终对应当前这次调用。
 */
internal class ReusableInvocation : MethodInvocation(PLACEHOLDER_TARGET, PLACEHOLDER_METHOD, null, PLACEHOLDER_CHAIN) {

    private var plan: AopPlan? = null

    var cursor: Int = 0

    fun bind(plan: AopPlan, target: Any, args: Array<out Any?>?) {
        this.plan = plan
        this.cursor = 0
        this.target = target
        this.method = plan.method
        this.arguments = args
    }

    override fun proceed(): Any? {
        val current = plan ?: error("MethodInvocation 未绑定调用计划")
        return current.proceedFrom(this)
    }

    companion object {
        private val PLACEHOLDER_TARGET: Any = Any()
        private val PLACEHOLDER_METHOD: Method = Any::class.java.getDeclaredMethod("hashCode")
        private val PLACEHOLDER_CHAIN = object : MethodInvocationChain {
            override fun proceed(invocation: MethodInvocation): Any? =
                error("占位调用链不应被调用")
        }
    }
}

/** 线程局部的小对象池（按需增长、有上限，避免异常路径把池撑爆）。 */
private object INVOCATIONS {

    private const val MAX_POOLED = 8

    private val pool = ThreadLocal.withInitial { ArrayDeque<ReusableInvocation>(2) }

    fun acquire(): ReusableInvocation = pool.get().pollLast() ?: ReusableInvocation()

    fun release(invocation: ReusableInvocation) {
        val deque = pool.get()
        if (deque.size < MAX_POOLED) {
            deque.addLast(invocation)
        }
    }
}
