package top.wcpe.taboolib.ioc.scan

import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 反射访问的**唯一入口**。禁止在业务代码里直接调 [Class.getDeclaredMethods] / [Class.getDeclaredFields]。
 *
 * ## 为什么必须统一
 *
 * JVM 对方法签名与字段类型是**惰性解析**：一个类可以正常加载，但一旦调用
 * `getDeclaredMethods()`，JVM 会去解析每个方法的参数与返回类型，此时若某个类型不在
 * 当前 classpath 上，就抛 `NoClassDefFoundError`。
 *
 * 这个场景在单 jar 多平台插件里是**常规状态而非异常**：Bukkit 端的 jar 里就包含
 * 引用 `net.md_5.bungee.api.CommandSender` 的类。
 *
 * 历史教训（ServerProbe × taboolib-ioc 1.3.0 真机）：
 * ```
 * ClassScanner.resolveInjectMethods → clazz.declaredMethods
 *   → NoClassDefFoundError → 从 LOAD 阶段冒出 → 整条注入链中断
 *   → 64 个组件全未注册 → 插件 onEnable 抛异常自我禁用
 * ```
 *
 * 同一 jar 里 [top.wcpe.taboolib.ioc.inject.ObjectInjector] 与
 * [top.wcpe.taboolib.ioc.util.KotlinPropertyAnnotations] 早就各自写了
 * `catch (NoClassDefFoundError)`，而 [ClassScanner] 有 9 处裸调用、一处防护也没有。
 * 分散写 try/catch 的必然结果就是漏。集中在两三个函数里，就不会再漏。
 *
 * ## 降级语义
 *
 * 只吞**类型解析类**的 Error（`NoClassDefFoundError` / `TypeNotPresentException` /
 * `GenericSignatureFormatError`）—— 它们完全由“当前 classpath 缺类”决定，与被扫描的业务类
 * 正确性无关，降级是安全的。其余 `Throwable`（如真当的 `ExceptionInInitializerError`）
 * 必须照旧抛出：吞掉会变成沉默的真 bug。
 */
internal object ReflectionAccess {

    /**
     * 读取全部声明方法；签名引用缺失类型时返回空数组。
     *
     * 返回空而不是抛：单个类的方法解析不出来，只意味着“它在本平台的注入点不可知”，
     * 不应连带其它组件一起失败。
     */
    fun declaredMethods(type: Class<*>): Array<Method> =
        toleratingTypeResolution("${type.name}.declaredMethods") { type.declaredMethods } ?: emptyArray()

    /**
     * 读取全部声明字段；字段类型引用缺失时返回空数组。
     *
     * 字段解析失败比方法更常见：字段类型是 `@Inject` 目标，跨平台时几乎必然而出。
     */
    fun declaredFields(type: Class<*>): Array<Field> =
        toleratingTypeResolution("${type.name}.declaredFields") { type.declaredFields } ?: emptyArray()

    /**
     * 读取指定方法（按名与参数类型），签名缺失时返回 null。
     *
     * 这里不吞 `NoSuchMethodException`：那是调用方的语义错误，必须让它看到。
     */
    fun declaredMethod(type: Class<*>, name: String, vararg parameterTypes: Class<*>): Method? =
        toleratingTypeResolution("${type.name}.getDeclaredMethod($name)") {
            type.getDeclaredMethod(name, *parameterTypes)
        }

    /**
     * 统一降级策略：只接住“类型解析”类 Error，其余原样抛出。
     *
     * 刻意**不用** `runCatching`：它会接 `Throwable` 一切，包括真正的编程错误。
     */
    private inline fun <T> toleratingTypeResolution(what: String, block: () -> T): T? =
        try {
            block()
        } catch (error: NoClassDefFoundError) {
            warnSkipped(what, error)
            null
        } catch (error: TypeNotPresentException) {
            warnSkipped(what, error)
            null
        } catch (error: java.lang.reflect.GenericSignatureFormatError) {
            warnSkipped(what, error)
            null
        }

    /**
     * 只提示一次每个失败点，避免组件多时刷屏（真机上曾一次刷出上百行同样的错误）。
     */
    private val warned = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun warnSkipped(what: String, error: Throwable) {
        if (!warned.add(what)) return
        println(
            "[IoC] 反射降级：$what 因类型不在当前 classpath 而被跳过" +
                "（${error.javaClass.simpleName}: ${error.message}）。" +
                "这通常意味着单 jar 多平台插件引用了其它平台的类型，属预期情形；" +
                "该类在本平台的注入点不可知，其余组件不受影响。",
        )
    }

    /** 测试用：重置去重状态，避免用例间相互影响。 */
    internal fun resetWarnings() = warned.clear()
}
