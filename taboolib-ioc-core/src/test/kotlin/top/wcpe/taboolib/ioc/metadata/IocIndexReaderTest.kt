package top.wcpe.taboolib.ioc.metadata

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

/**
 * 索引格式的解析/容错约定。
 *
 * 这些用例存在的理由：索引是**构建期产物**，格式漂移或损坏时运行期绝不能崩，
 * 只能返回 null 让调用方回退到反射扫描。否则一个构建问题会变成“插件启动不了”。
 */
class IocIndexReaderTest {

    private fun read(vararg lines: String): IocIndex? =
        IocIndexReader.read(ByteArrayInputStream(lines.joinToString("\n").toByteArray()))

    @Test
    fun `正常索引能解析出组件与成员`() {
        val index = read(
            "v\t1",
            "c\tcom.example.Foo\tfoo\tclass\tsingleton\t0\t0\t2147483647\t0\t",
            "f\tcom.example.Foo\tbar\tcom.example.Bar\tq1\t0\t1",
            "m\tcom.example.Foo\tsetBar\tvoid\tcom.example.Bar\t",
            "l\tcom.example.Foo\tinit\tPOST_CONSTRUCT\tvoid\t",
            "k\tcom.example.Foo\tcom.example.Bar\t1",
            "w\tcom.example.Foo\tport\t\${'$'}{server.port}",
        )
        assertNotNull(index)
        assertEquals(1, index!!.size)

        val entry = index.byClassName("com.example.Foo")
        assertNotNull(entry)
        assertEquals("foo", entry!!.component?.beanName)
        assertEquals(1, entry.fields.size)
        assertEquals("q1", entry.fields.first().qualifier)
        assertEquals(1, entry.methods.size)
        assertEquals(1, entry.lifecycleOf(IocIndexFormat.Lifecycle.POST_CONSTRUCT).size)
        assertEquals(1, entry.constructors.size)
        assertTrue(entry.constructors.first().isInjectAnnotated)
        assertEquals(1, entry.valueFields.size)
    }

    @Test
    fun `缺少版本行时返回 null`() {
        assertNull(read("c\tcom.example.Foo\tfoo\tclass\tsingleton\t0\t0\t1\t0\t"))
    }

    @Test
    fun `版本不匹配时返回 null（让新版索引自然回退）`() {
        assertNull(read("v\t999", "c\tcom.example.Foo\tfoo\tclass\tsingleton\t0\t0\t1\t0\t"))
    }

    @Test
    fun `索引里没有组件时返回 null`() {
        assertNull(read("v\t1", "f\tcom.example.Foo\tbar\tcom.example.Bar\t\t0\t1"))
    }

    @Test
    fun `损坏的行不影响其余记录`() {
        val index = read(
            "v\t1",
            "c\tcom.example.Foo\tfoo\tclass\tsingleton\t0\t0\t1\t0\t",
            "f\t只有两个字段",   // 字段数不足 → 该行丢弃
            "f\tcom.example.Foo\tbar\tcom.example.Bar\t\t0\t1",
            "q\t未知记录类型\t忽略我",
        )
        assertNotNull(index)
        assertEquals(1, index!!.byClassName("com.example.Foo")?.fields?.size)
    }

    @Test
    fun `注释与空行被忽略`() {
        val index = read(
            "# 注释",
            "",
            "v\t1",
            "c\tcom.example.Foo\tfoo\tclass\tsingleton\t0\t0\t1\t0\t",
        )
        assertNotNull(index)
        assertEquals(1, index!!.size)
    }

    @Test
    fun `流为 null 时返回 null`() {
        assertNull(IocIndexReader.read(null))
    }

    @Test
    fun `非组件类也能按类名查到（供 @Bean 返回类型用）`() {
        val index = read(
            "v\t1",
            "c\tcom.example.Config\tconfig\tclass\tsingleton\t0\t0\t1\t0\t",
            "f\tcom.example.Product\tname\tjava.lang.String\t\t0\t1",
        )
        assertNotNull(index)
        // Product 不是组件，但它的成员元数据必须能查到
        assertNotNull(index!!.byClassName("com.example.Product"))
        assertEquals(1, index.byClassName("com.example.Product")!!.fields.size)
        assertEquals(1, index.size, "非组件类不应被算作组件")
        assertFalse(index.components.any { it.className == "com.example.Product" })
    }
}
