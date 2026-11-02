package top.wcpe.taboolib.ioc.scan

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.taboolib.ioc.inject.ConstructorResolver

/**
 * 反射健壮性：单 jar 多平台下，组件类的方法签名可能引用当前平台缺失的类型。
 *
 * ## 真实故障链（ServerProbe × taboolib-ioc 1.3.0，Bukkit 端）
 *
 * ```
 * ClassScanner.resolveInjectMethods → clazz.declaredMethods
 *   → JVM 解析方法签名，发现 net.md_5.bungee.api.CommandSender 不存在
 *   → NoClassDefFoundError（Error 不是 Exception，常规 catch 接不住）
 *   → 从 LOAD 阶段冒出 → ComponentVisitor.scanAll 中断
 *   → 后续组件全部未注册 → 依赖它们的 Bean 注入失败 → 插件 onEnable 抛异常自我禁用
 * ```
 *
 * 关键在于：该类**能正常加载**（签名惰性解析），只有调 declaredMethods/declaredFields
 * 才炸。因此不能在扫描前用“类能否加载”筛掉它，必须逐方法/逐字段容错。
 *
 * ## 为什么这些用例必顶
 *
 * 同一 jar 里 `ObjectInjector` 与 `KotlinPropertyAnnotations` 早就对同一个失败模式
 * 做了 `catch (NoClassDefFoundError)` 防御（它们的注释里写得很清楚）。
 * `ClassScanner` 上有 9 处 `declaredMethods`/`declaredFields` 却一处防护也没有——
 * 不是设计如此，而是漏了。这组用例钉住“逐类容错”这个契约。
 */
class ReflectionRobustnessTest {

    private val scanner = ClassScanner(ConstructorResolver())

    private val brokenClass: Class<*>
        get() = BrokenSignatureClassFixture.loadClass("WithBrokenSignature")

    @Test
    fun `签名引用缺失类型的类本身能加载（验证用例现场真实）`() {
        // 若这条失败，说明 fixture 没造出真实现场，后面的用例都是假绿。
        val clazz = brokenClass
        assertNotNull(clazz, "签名残缺的类应能被加载")
        assertEquals("WithBrokenSignature", clazz.simpleName)
        // 确认它确实是个“反射就炸”的类
        assertTrue(
            runCatching { clazz.declaredMethods }.exceptionOrNull() is NoClassDefFoundError,
            "用例前提：该类的 declaredMethods 必须抛 NoClassDefFoundError",
        )
    }

    @Test
    fun `isComponent 不得因签名缺失而抛异常`() {
        assertDoesNotThrow(
            { scanner.isComponent(brokenClass) },
            "isComponent 只读注解，不得触发方法签名解析",
        )
    }

    @Test
    fun `scan 对签名缺失的类不抛异常且仅丢失不可解析的注入点`() {
        // 修复前：scan → resolveInjectMethods → declaredMethods → NoClassDefFoundError 冒泡。
        //
        // 降级粒度是“注入点”，不是“整个组件”：@Component 在本平台仍然有效，
        // 该组件应当照旧注册（否则它会变成永久找不到的 bean），只是签名里引用了其它平台类型
        // 的那些字段/方法无法解析、因而不会被注入。这与 ObjectInjector 的既有容错语义一致。
        //
        // 注：不能写成 assertDoesNotThrow 的“返回值”形式：JUnit 的 Executable / ThrowingSupplier
        // 两个重载在这个上下文里会被推断成返回 Unit 的那个，断言对象就变成了 kotlin.Unit。
        val clazz = brokenClass
        var thrown: Throwable? = null
        var definition: Any? = "未赋值"
        try {
            definition = scanner.scan(clazz)
        } catch (error: Throwable) {
            thrown = error
        }
        assertNull(thrown, "单个类签名残缺不得让整条扫描链崩溃；实际抛出: ${thrown?.javaClass?.name}: ${thrown?.message}")
        assertNotNull(definition, "组件本身合法，应照旧产出 BeanDefinition，不能因此让整个 bean 消失")
        val bean = definition as top.wcpe.taboolib.ioc.bean.BeanDefinition
        assertTrue(bean.injectMethods.isEmpty(), "签名不可解析的注入方法应被跳过")
        assertTrue(bean.injectFields.isEmpty(), "签名不可解析的注入字段应被跳过")
    }

    @Test
    fun `scanInjectMethods 对签名缺失的类返回空列表而不是抛异常`() {
        // 这是 ObjectInjector 走的手动注册路径，同样会调 declaredMethods
        val methods: List<*> = assertDoesNotThrow<Any>(
            { scanner.scanInjectMethods(brokenClass) },
            "手动注册路径也不得播 NoClassDefFoundError",
        ) as List<*>
        assertTrue(methods.isEmpty(), "解析不出来的方法应返回空列表")
    }

    @Test
    fun `scanValueFields 对签名缺失的类返回空列表而不是抛异常`() {
        val fields: List<*> = assertDoesNotThrow<Any>(
            { scanner.scanValueFields(brokenClass) },
            "@Value 字段解析不得播 NoClassDefFoundError",
        ) as List<*>
        assertTrue(fields.isEmpty(), "解析不出的字段应返回空列表")
    }
}
