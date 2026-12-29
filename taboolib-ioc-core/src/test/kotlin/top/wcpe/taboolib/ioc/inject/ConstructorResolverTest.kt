package top.wcpe.taboolib.ioc.inject

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import top.wcpe.taboolib.ioc.IocTestContext
import top.wcpe.taboolib.ioc.annotation.*
import top.wcpe.taboolib.ioc.bean.BeanDefinition
import top.wcpe.taboolib.ioc.bean.BeanRegistry
import top.wcpe.taboolib.ioc.metadata.IocIndexReader
import top.wcpe.taboolib.ioc.scan.IndexedBeanFactory

/**
 * ConstructorResolver 测试
 */
class ConstructorResolverTest {

    @Test
    fun `Inject 标注的构造函数优先`() {
        val ctx = IocTestContext()
        ctx.register(CtorDepA::class.java)
        ctx.register(MultiCtorBean::class.java)
        ctx.initialize()

        val bean = ctx.getBean(MultiCtorBean::class.java)
        assertNotNull(bean)
        assertEquals("injected", bean!!.source)
    }

    @Test
    fun `唯一构造函数自动选择`() {
        val ctx = IocTestContext()
        ctx.register(CtorDepA::class.java)
        ctx.register(SingleCtorBean::class.java)
        ctx.initialize()

        val bean = ctx.getBean(SingleCtorBean::class.java)
        assertNotNull(bean)
        assertNotNull(bean!!.dep)
    }

    @Test
    fun `无参构造函数回退`() {
        val ctx = IocTestContext()
        ctx.register(NoArgBean::class.java)
        ctx.initialize()

        val bean = ctx.getBean(NoArgBean::class.java)
        assertNotNull(bean)
    }

    @Test
    fun `Named 构造函数参数注入`() {
        val ctx = IocTestContext()
        ctx.registerBean("greeting", "Hello IoC")
        ctx.register(NamedCtorBean::class.java)
        ctx.initialize()

        val bean = ctx.getBean(NamedCtorBean::class.java)
        assertNotNull(bean)
        assertEquals("Hello IoC", bean!!.message)
    }

    @Test
    fun `旧索引缺少构造器和参数记录时仍能给私有构造器注入指定依赖`() {
        val definition = 构建索引定义(PrivateCtorBean::class.java)
        assertEquals("selected", definition.constructorParameters.single().nameQualifier)
        assertEquals(CtorDepA::class.java, definition.dependencies.single().type)

        val dependency = CtorDepA()
        val bean = 创建注入器(dependency).instantiate(definition) as PrivateCtorBean
        assertSame(dependency, bean.dep)
    }

    @Test
    fun `旧索引回退后缺少依赖仍报告对应组件的实例化异常`() {
        val definition = 构建索引定义(PrivateCtorBean::class.java)
        val exception = assertThrows(BeanInstantiationException::class.java) {
            创建注入器(null).instantiate(definition)
        }
        assertEquals(definition.name, exception.beanName)
    }

    @Test
    fun `完整索引保留仅在参数记录中指定的限定名`() {
        val type = SingleCtorBean::class.java
        val definition = 构建索引定义(
            type,
            "k\t${type.name}\t${CtorDepA::class.java.name}\t0",
            "p\t${type.name}\t0\t${CtorDepA::class.java.name}\tselected\t0"
        )
        assertNotNull(definition.constructor)

        val dependency = CtorDepA()
        val bean = 创建注入器(dependency).instantiate(definition) as SingleCtorBean
        assertSame(dependency, bean.dep)
    }

    @Test
    fun `旧索引没有构造器记录时带注入标记的构造器优先于无参构造器`() {
        val definition = 构建索引定义(MultiCtorBean::class.java)
        val dependency = CtorDepA()
        val bean = 创建注入器(dependency, null).instantiate(definition) as MultiCtorBean
        assertSame(dependency, bean.dep)
    }

    @Test
    fun `只有构造器签名的索引从注解补齐参数限定名`() {
        val type = PrivateCtorBean::class.java
        val definition = 构建索引定义(type, "k\t${type.name}\t${CtorDepA::class.java.name}\t1")
        val dependency = CtorDepA()
        val bean = 创建注入器(dependency).instantiate(definition) as PrivateCtorBean
        assertSame(dependency, bean.dep)
    }

    private fun 构建索引定义(type: Class<*>, vararg records: String): BeanDefinition {
        val lines = listOf("v\t1", "c\t${type.name}\tconsumer\tclass\tsingleton\t0\t0\t1\t0\t") + records
        val index = requireNotNull(IocIndexReader.read(lines.joinToString("\n").byteInputStream()))
        return requireNotNull(IndexedBeanFactory.build(requireNotNull(index.byClassName(type.name)), type))
    }

    private fun 创建注入器(dependency: CtorDepA?, qualifier: String? = "selected"): Injector {
        val provider: (Class<*>, String?) -> Any? = { type, name ->
            if (type == CtorDepA::class.java && name == qualifier) dependency else null
        }
        return Injector(FieldInjector(BeanRegistry(), provider), provider)
    }

    // ==================== 测试用 Bean ====================

    @Component
    class CtorDepA

    @Service
    class MultiCtorBean @Inject constructor(val dep: CtorDepA) {
        val source: String = "injected"

        constructor() : this(CtorDepA()) {
            // 不应被选择
        }
    }

    @Service
    class SingleCtorBean(val dep: CtorDepA)

    @Service
    class PrivateCtorBean @Inject private constructor(@Named("selected") val dep: CtorDepA)

    @Service
    class NoArgBean

    @Service
    class NamedCtorBean @Inject constructor(
        @Named("greeting") val message: String
    )
}
