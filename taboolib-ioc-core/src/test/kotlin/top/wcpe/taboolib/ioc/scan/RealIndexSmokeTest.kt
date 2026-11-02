package top.wcpe.taboolib.ioc.scan

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.taboolib.ioc.metadata.IocIndexReader
import java.io.File

/**
 * 用**真实构建产物**验证索引能被完整消费。
 *
 * 单元测试里手写的索引片段容易漏掉真实产物的细节（字段数、空串占位、生命周期归组）。
 * 本用例直接读 ServerProbe 构建出的索引文件（存在时），走一遍完整的
 * `读索引 → 查组件 → 还原 BeanDefinition → 拿生命周期方法` 链路。
 *
 * 文件不存在时自动跳过（不阻塞其他环境的测试）。
 */
class RealIndexSmokeTest {

    private val realIndexFile = File(
        "/home/wxys233/projects/ServerProbe/plugin/build/classes/kotlin/main/META-INF/taboolib-ioc/index-v1.txt",
    )

    @Test
    fun `真实索引能解析出组件与生命周期方法`() {
        if (!realIndexFile.isFile) return   // 没构建过 ServerProbe 的环境跳过

        val index = IocIndexReader.read(realIndexFile.inputStream())
        assertNotNull(index, "真实索引必须能解析（否则运行期会默默回退到反射）")
        assertTrue(index!!.size > 0, "索引里至少得有一个组件")

        // 随便抽一个带 @PostEnable 的组件（Arthas 那个是已知关键组件）
        val className = "top.wcpe.mc.plugin.serverprobe.diagnostics.arthas.ArthasDiagnosticsLifecycle"
        val entry = index.byClassName(className)
        assertNotNull(entry, "索引里必须能查到 $className")
        assertNotNull(entry!!.component, "$className 必须被识别为组件")

        val postEnable = entry.lifecycleOf("POST_ENABLE")
        assertTrue(postEnable.isNotEmpty(), "$className 必须有 @PostEnable 记录，否则控制器永远不会注册")

        // 验证参数类型列表被正确解析为空（空参方法）——
        // 这一步很关键：若被解析成 [""]，运行期会拿一个不存在的参数类型去找方法，静默失败。
        assertTrue(
            postEnable.all { it.parameterTypeNames.isEmpty() },
            "空参方法的参数类型列表必须为空，而不是包含一个空字符串：${postEnable.map { it.parameterTypeNames }}",
        )

        // 注：不在此处继续 Class.forName 还原 Method——本模块的测试类路径里没有 ServerProbe 的类，
        // 那一步只能在真机验证。这里锁死“索引内容本身是否足以驱动还原”。
    }
}
