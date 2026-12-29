package top.wcpe.taboolib.ioc.scan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.taboolib.ioc.IocTestContext
import top.wcpe.taboolib.ioc.annotation.Component
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.PostEnable
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.metadata.IocIndexReader

class RealIndexSmokeTest {

    @Test
    fun `索引中末列为空的无参回调在各自的生命周期阶段执行一次`() {
        val type = LifecycleBean::class.java
        val records = listOf(
            "v\t1",
            "c\t${type.name}\tlifecycleBean\tclass\tsingleton\t0\t0\t2147483647\t0\t",
            "k\t${type.name}\t\t0",
            "l\t${type.name}\t启用\tPOST_ENABLE\tvoid\t",
            "l\t${type.name}\t销毁\tPRE_DESTROY\tvoid\t",
            "l\t${type.name}\t初始化\tPOST_CONSTRUCT\tvoid\t"
        )
        val index = requireNotNull(IocIndexReader.read(records.joinToString("\n").byteInputStream()))
        assertEquals(1, index.size)
        val entry = requireNotNull(index.byClassName(type.name))
        assertEquals("lifecycleBean", entry.component?.beanName)
        assertTrue(entry.lifecycleOf("POST_ENABLE").single().parameterTypeNames.isEmpty())

        // 直接注册索引还原的定义，避免反射扫描补齐索引中遗漏的回调。
        val ctx = IocTestContext()
        ctx.registry.register(requireNotNull(IndexedBeanFactory.build(entry, type)))
        ctx.lifecycleManager.initialize()
        val bean = ctx.getSingleton("lifecycleBean") as LifecycleBean
        assertEquals(listOf("初始化"), bean.events)

        ctx.invokePostEnable()
        assertEquals(listOf("初始化", "启用"), bean.events)

        ctx.shutdown()
        assertEquals(listOf("初始化", "启用", "销毁"), bean.events)
    }

    @Component("lifecycleBean")
    class LifecycleBean {
        val events = mutableListOf<String>()

        @PostConstruct
        private fun 初始化() {
            events.add("初始化")
        }

        @PostEnable
        private fun 启用() {
            events.add("启用")
        }

        @PreDestroy
        private fun 销毁() {
            events.add("销毁")
        }
    }
}
