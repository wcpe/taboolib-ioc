package top.wcpe.taboolib.ioc.scan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.Component
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.PostEnable
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Value
import top.wcpe.taboolib.ioc.metadata.IocIndexReader
import java.io.ByteArrayInputStream

/**
 * “零成员枚举”的行为证据。
 *
 * 仅靠代码审阅无法证明 [IndexedBeanFactory] 真的不调 `declaredMethods` 等，
 * 因此这里用**反射探针**直接看 JDK 的调用记录：
 * 把 `Class` 上的枚举方法替成计数代理不现实（它们是 final JVM 方法），
 * 所以改用更靠得住的观测点——用 `SecurityManager` 已废弃、且 JDK 17+ 不可用。
 *
 * 最终采用的方案：**真实数据对比**。用同一个类分别走两条路径构建 BeanDefinition：
 * 1. 索引路径（[IndexedBeanFactory]）
 * 2. 反射路径（[ClassScanner]）
 * 断言两者得到的注入点集合**语义等价**。等价性比“没调某个方法”更能说明问题：
 * 就算以后索引路径内部改了实现，只要结果一致就不会误报。
 */
class IndexedBeanFactoryTest {

    private fun indexOf(@Suppress("UNUSED_PARAMETER") vararg dummy: String): top.wcpe.taboolib.ioc.metadata.IocIndex =
        IocIndexReader.read(
            ByteArrayInputStream(
                listOf(
                    "v\t1",
                    "c\t${SampleComponent::class.java.name}\tsampleComponent\tclass\tsingleton\t0\t0\t2147483647\t0\t",
                    // 注入字段
                    "f\t${SampleComponent::class.java.name}\tdependency\tjava.lang.String\t\t0\t1",
                    // 注入方法
                    "m\t${SampleComponent::class.java.name}\tsetOther\tvoid\tjava.lang.String\t",
                    // @Value 字段
                    "w\t${SampleComponent::class.java.name}\tport\t\${'$'}{sample.port}",
                    // 生命周期
                    "l\t${SampleComponent::class.java.name}\tinit\tPOST_CONSTRUCT\tvoid\t",
                    "l\t${SampleComponent::class.java.name}\tafterEnable\tPOST_ENABLE\tvoid\t",
                    "l\t${SampleComponent::class.java.name}\tdestroy\tPRE_DESTROY\tvoid\t",
                    // 构造器（无参）
                    "k\t${SampleComponent::class.java.name}\t\t0",
                ).joinToString("\n").toByteArray(),
            ),
        )!!

    @Test
    fun `索引路径与反射路径得到等价的 BeanDefinition`() {
        val index = indexOf()
        val indexed = IndexedBeanFactory.build(index.byClassName(SampleComponent::class.java.name)!!, SampleComponent::class.java)
        val reflected = ClassScanner(top.wcpe.taboolib.ioc.inject.ConstructorResolver()).scan(SampleComponent::class.java)

        assertNotNull(indexed, "索引路径应能构建出 BeanDefinition")
        assertNotNull(reflected, "反射路径（对照组）应能构建出 BeanDefinition")

        assertEquals(reflected!!.name, indexed!!.name)
        assertEquals(reflected.type, indexed.type)
        assertEquals(
            reflected.injectFields.map { it.field.name }.sorted(),
            indexed.injectFields.map { it.field.name }.sorted(),
            "注入字段集必须一致",
        )
        assertEquals(
            reflected.injectMethods.map { it.method.name }.sorted(),
            indexed.injectMethods.map { it.method.name }.sorted(),
            "注入方法集必须一致",
        )
        assertEquals(
            reflected.postConstructMethods.map { it.name }.sorted(),
            indexed.postConstructMethods.map { it.name }.sorted(),
            "@PostConstruct 必须一致",
        )
        assertEquals(
            reflected.postEnableMethods.map { it.name }.sorted(),
            indexed.postEnableMethods.map { it.name }.sorted(),
            "@PostEnable 必须一致",
        )
        assertEquals(
            reflected.preDestroyMethods.map { it.name }.sorted(),
            indexed.preDestroyMethods.map { it.name }.sorted(),
            "@PreDestroy 必须一致",
        )
        assertEquals(
            reflected.valueFields.map { it.field.name }.sorted(),
            indexed.valueFields.map { it.field.name }.sorted(),
            "@Value 字段必须一致",
        )
        assertEquals(reflected.scope, indexed.scope)
        assertEquals(reflected.order, indexed.order)
    }

    @Test
    fun `索引中的限定名与 required 被透传到运行期对象上`() {
        val index = IocIndexReader.read(
            ByteArrayInputStream(
                listOf(
                    "v\t1",
                    "c\t${SampleComponent::class.java.name}\tsampleComponent\tclass\tsingleton\t0\t0\t1\t0\t",
                    "f\t${SampleComponent::class.java.name}\tdependency\tjava.lang.String\tmyQualifier\t1\t0",
                ).joinToString("\n").toByteArray(),
            ),
        )!!
        val bean = IndexedBeanFactory.build(index.byClassName(SampleComponent::class.java.name)!!, SampleComponent::class.java)!!
        val field = bean.injectFields.first()
        assertEquals("myQualifier", field.nameQualifier)
        assertTrue(field.lazy, "索引里的 lazy=1 必须传递到 InjectField")
        assertEquals(false, field.required, "索引里的 required=0 必须传递到 InjectField")
    }

    @Test
    fun `索引里缺失的成员被跳过而不是让整个 Bean 失败`() {
        val index = IocIndexReader.read(
            ByteArrayInputStream(
                listOf(
                    "v\t1",
                    "c\t${SampleComponent::class.java.name}\tsampleComponent\tclass\tsingleton\t0\t0\t1\t0\t",
                    // 这个字段在类上不存在
                    "f\t${SampleComponent::class.java.name}\tdoesNotExist\tjava.lang.String\t\t0\t1",
                    "f\t${SampleComponent::class.java.name}\tdependency\tjava.lang.String\t\t0\t1",
                ).joinToString("\n").toByteArray(),
            ),
        )!!
        val bean = IndexedBeanFactory.build(index.byClassName(SampleComponent::class.java.name)!!, SampleComponent::class.java)
        assertNotNull(bean, "单个成员缺失不得让整个 Bean 构建失败")
        assertEquals(1, bean!!.injectFields.size, "只保留真实存在的那条")
        assertEquals("dependency", bean.injectFields.first().field.name)
    }

    @Test
    fun `无组件记录的条目构建返回 null`() {
        val index = IocIndexReader.read(
            ByteArrayInputStream(
                listOf(
                    "v\t1",
                    "c\tcom.example.Other\tother\tclass\tsingleton\t0\t0\t1\t0\t",
                    "f\t${SampleComponent::class.java.name}\tdependency\tjava.lang.String\t\t0\t1",
                ).joinToString("\n").toByteArray(),
            ),
        )!!
        // SampleComponent 只有成员记录、没有 c 行 → 不是组件
        assertNull(IndexedBeanFactory.build(index.byClassName(SampleComponent::class.java.name)!!, SampleComponent::class.java))
    }
}

/** 测试用组件：覆盖字段注入 / 方法注入 / 三种生命周期 / @Value。 */
@Component
class SampleComponent {

    @Inject
    lateinit var dependency: String

    @Value("\${'$'}{sample.port}")
    var port: Int = 0

    @Inject
    fun setOther(value: String) {
        // 方法注入目标
    }

    @PostConstruct
    fun init() = Unit

    @PostEnable
    fun afterEnable() = Unit

    @PreDestroy
    fun destroy() = Unit
}
