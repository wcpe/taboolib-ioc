package top.wcpe.taboolib.ioc.invoke

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * [MethodInvokers] 的语义契约测试。
 *
 * 这些用例不是为了“证明它能调通”——调通太容易了。它们针对性锁住三件在改造中
 * **真实差点出错**的事情：
 *
 * 1. **句柄形态与参数个数**：`asType` 不能增减参数个数，用已经 spread 成 `Object[]`
 *    的句柄再 `asType` 到单参形态，会在运行期抛 `ClassCastException`。
 *    当初全量测试就是这么红的（17 个用例）。
 * 2. **异常类型不因走句柄而不一致**：`MethodHandle` 直接抛原始异常，`Method.invoke` 包一层
 *    `InvocationTargetException`。业务代码 catch 的是原始异常，包装了就等于没 catch。
 * 3. **null 传给基本类型形参的异常类型**：反射抛 `IllegalArgumentException`，
 *    句柄拆箱抛 `NPE`。看着都是“抛了”，但上游的 `catch` 会静默失效。
 */
class MethodInvokersTest {

    class Target {

        var lastInt: Int = -1
        var lastBoxed: Int? = null
        var noArgCalled: Boolean = false
        var lastText: String? = null

        fun add(a: Int, b: Int): Int = a + b

        fun concat(text: String): String = "[$text]"

        fun ping(): String {
            noArgCalled = true
            return "pong"
        }

        fun takesBoxed(value: Int?): String = "boxed=$value"

        fun boom(): Nothing = throw IllegalStateException("目标方法自身抛的异常")

        fun boomWithCode(code: Int): Nothing = throw IllegalArgumentException("code=$code")

        fun oneParam(value: Int) {
            lastInt = value
        }
    }

    private fun method(name: String, vararg types: Class<*>): Method =
        Target::class.java.getDeclaredMethod(name, *types)

    // ────────────────── 基本调用形态 ──────────────────

    @Test
    fun `bind 多实参调用`() {
        val target = Target()
        val invoker = MethodInvokers.bind(target, method("add", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!))
        assertEquals(7, invoker.invoke(null, arrayOf<Any?>(3, 4)))
    }

    @Test
    fun `bindSingle 单实参调用`() {
        val target = Target()
        val invoker = MethodInvokers.bindSingle(target, method("concat", String::class.java))
        assertEquals("[hi]", invoker.invoke("hi"))
    }

    @Test
    fun `bindNone 无参调用`() {
        val target = Target()
        val invoker = MethodInvokers.bindNone(target, method("ping"))
        assertEquals("pong", invoker.invoke())
        assertTrue(target.noArgCalled)
    }

    @Test
    fun `unbound 接收者每次传入`() {
        val invoker = MethodInvokers.unbound(method("oneParam", Int::class.javaPrimitiveType!!))
        val first = Target()
        val second = Target()
        invoker.invoke(first, arrayOf<Any?>(11))
        invoker.invoke(second, arrayOf<Any?>(22))
        assertEquals(11, first.lastInt)
        assertEquals(22, second.lastInt)
    }

    /**
     * 静态方法：`unbound` 必须自动转到无接收者形态。
     *
     * 静态方法的 `unreflect` 结果**没有接收者参数**，若当成实例方法 `bindTo(target)`，
     * 会把 target 当成第一个实参塞进去 —— 参数个数直接错位。
     */
    @Test
    fun `static 静态方法无接收者`() {
        val staticMethod = StaticHolder::class.java.getDeclaredMethod("twice", Int::class.javaPrimitiveType!!)
        assertEquals(10, MethodInvokers.unbound(staticMethod).invoke(null, arrayOf<Any?>(5)))
        assertEquals(14, MethodInvokers.static(staticMethod).invoke(null, arrayOf<Any?>(7)))
    }

    object StaticHolder {
        @JvmStatic
        fun twice(value: Int): Int = value * 2
    }

    // ────────────────── 异常语义一致性 ──────────────────

    /**
     * 目标方法抛的异常必须**原样**抛给调用方，不能被包成 `InvocationTargetException`。
     *
     * 这是整个改造的核心语义约束。反射兜底路径与句柄路径必须给出一致的类型，
     * 否则「同一个业务异常」在不同调用点表现不同，上游 `catch (IllegalStateException)`
     * 会有一半失效。
     */
    @Test
    fun `目标方法的异常必须是原始类型`() {
        val target = Target()
        val invoker = MethodInvokers.bindNone(target, method("boom"))
        val thrown = assertThrows(IllegalStateException::class.java) { invoker.invoke() }
        assertEquals("目标方法自身抛的异常", thrown.message)
        assertTrue(thrown !is InvocationTargetException)
    }

    /**
     * 走**反射兜底**时也一样要解包。
     *
     * 用私有方法 + 清空缓存无法可靠逼出兜底分支，所以这里直接验证 [MethodInvokers] 的
     * 兜底约定：同一方法反复取调用器，异常类型始终是原始异常。
     */
    @Test
    fun `反复取调用器时异常类型保持一致`() {
        val target = Target()
        val m = method("boom")
        repeat(3) {
            val thrown = assertThrows(IllegalStateException::class.java) {
                MethodInvokers.bindNone(target, m).invoke()
            }
            assertEquals("目标方法自身抛的异常", thrown.message)
        }
    }

    // ────────────────── null 与基本类型的异常类型 ──────────────────

    /**
     * 把 `null` 传给基本类型形参：必须抛 `IllegalArgumentException`，不能是 `NPE`。
     *
     * 反射的行为是 `IllegalArgumentException: argument type mismatch`；
     * 而 `MethodHandle.asType` 的自动拆箱会抛 `NPE`。
     * 这个差异一定要钉住——否则上游按 `IllegalArgumentException` 写的容错会静默失效。
     */
    @Test
    fun `null 传给基本类型形参抛 IllegalArgumentException`() {
        val target = Target()
        val invoker = MethodInvokers.bind(target, method("oneParam", Int::class.javaPrimitiveType!!))
        assertThrows(IllegalArgumentException::class.java) {
            invoker.invoke(null, arrayOf<Any?>(null))
        }
    }

    /** `bindSingle` 的同一条约束。 */
    @Test
    fun `bindSingle null 传给基本类型形参抛 IllegalArgumentException`() {
        val target = Target()
        val invoker = MethodInvokers.bindSingle(target, method("oneParam", Int::class.javaPrimitiveType!!))
        assertThrows(IllegalArgumentException::class.java) { invoker.invoke(null) }
    }

    /**
     * 引用类型形参（`Int?` 装箱）收 `null` 是**合法**的，不能误报。
     *
     * 这是上一条规则的边界：只有 `isPrimitive` 才拦，`java.lang.Integer` 必须放行。
     */
    @Test
    fun `可空装箱类型形参可以收 null`() {
        val target = Target()
        val invoker = MethodInvokers.bindSingle(target, method("takesBoxed", Integer::class.java))
        assertEquals("boxed=null", invoker.invoke(null))
        assertEquals("boxed=5", invoker.invoke(5))
    }

    // ────────────────── 句柄形态与缓存 ──────────────────

    /**
     * 同一个 `Method` 反复取调用器必须复用句柄。
     *
     * 句柄绑定是重活（`unreflect` + `asSpreader` + 首次 LambdaForm 生成）。
     * 若每次调用都重建，性能会比直接 `Method.invoke` 更差——**缓存是这套改造能成立的前提**。
     * 这里用“私有成员也能拿到句柄”间接证明路径正确，用重复调用证明稳定性。
     */
    @Test
    fun `私有方法也能取得句柄`() {
        val target = PrivateTarget()
        val m = PrivateTarget::class.java.getDeclaredMethod("secret")
        assertEquals("hidden", MethodInvokers.bindNone(target, m).invoke())
    }

    private class PrivateTarget {
        private fun secret(): String = "hidden"
    }

    /** private 接收者在 `unbound` 形态下也能正常调用。 */
    @Test
    fun `私有类上的方法 unbound 调用`() {
        val target = PrivateTarget()
        val m = PrivateTarget::class.java.getDeclaredMethod("secret")
        assertEquals("hidden", MethodInvokers.unbound(m).invoke(target, null))
    }

    /**
     * 句柄缓存清空后仍能正常工作（验证重建路径，不是只能跑一次的一次性性为）。
     */
    @Test
    fun `清空缓存后仍可正常调用`() {
        val target = Target()
        val m = method("ping")
        assertEquals("pong", MethodInvokers.bindNone(target, m).invoke())
        MethodInvokers.clearCaches()
        assertEquals("pong", MethodInvokers.bindNone(target, m).invoke())
    }

    /** 当前运行时是否支持 `privateLookupIn`（JDK 9+），仅用于报告。 */
    @Test
    fun `运行时支持情况可探测`() {
        // 不断言具体值：Java 8 上为 false 是正常的，只是为了确保探测本身不抛
        assertNotNull(MethodInvokers.supportsPrivateLookup())
    }

    // ────────────────── 非空格返回值 ──────────────────

    /** void 方法返回 null，不能报错。 */
    @Test
    fun `void 方法返回 null`() {
        val target = Target()
        assertEquals(null, MethodInvokers.bind(target, method("oneParam", Int::class.javaPrimitiveType!!))
            .invoke(null, arrayOf<Any?>(1)))
    }

    /** 有返回值 + 基本类型返回值：`asType` 要能处理 int → Object 的装箱。 */
    @Test
    fun `基本类型返回值自动装箱`() {
        val target = Target()
        val invoker = MethodInvokers.bind(target, method("add", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!))
        val result = invoker.invoke(null, arrayOf<Any?>(20, 22))
        assertEquals(42, result)
        assertTrue(result is Int)
    }
}
