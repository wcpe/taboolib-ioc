package top.wcpe.taboolib.ioc.rules

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import top.wcpe.taboolib.ioc.bean.BeanContainer
import java.nio.file.Files
import java.nio.file.Paths

/** 按实际调用的声明类、方法名和签名检查核心模块的反射入口。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReflectionUsageRulesTest {

    private val enumerationAllowed = setOf(
        "top.wcpe.taboolib.ioc.scan.ReflectionAccess", // 统一处理成员类型解析失败
        "top.wcpe.taboolib.ioc.scan.ComponentVisitor", // 兼容不同版本的类扫描器
        "top.wcpe.taboolib.ioc.scan.ComponentVisitorKt", // 同一文件中的顶层扫描函数
        "top.wcpe.taboolib.ioc.util.KotlinPropertyAnnotations", // 自行处理属性注解载体的类型缺失
        "top.wcpe.taboolib.ioc.inject.ObjectInjector" // 对每个对象分别处理反射失败
    )
    private val invocationAllowed = setOf(
        "top.wcpe.taboolib.ioc.invoke.MethodInvokers" // 句柄不可用时统一回退到反射并解包异常
    )

    private data class MethodRef(val owner: String, val name: String, val descriptor: String)

    private val enumeration = setOf(
        MethodRef("java/lang/Class", "getDeclaredMethods", "()[Ljava/lang/reflect/Method;"),
        MethodRef("java/lang/Class", "getDeclaredFields", "()[Ljava/lang/reflect/Field;")
    )
    private val invocation = MethodRef(
        "java/lang/reflect/Method", "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"
    )

    private val classes = mutableSetOf<String>()
    private val enumerationViolations = mutableListOf<String>()
    private val invocationViolations = mutableListOf<String>()

    init {
        // Gradle 为主代码、测试和依赖分别提供类路径，只遍历核心模块主代码的产物目录。
        val source = requireNotNull(BeanContainer::class.java.protectionDomain.codeSource)
        val root = Paths.get(source.location.toURI())
        check(Files.isDirectory(root)) { "无法定位核心模块主代码的编译目录" }
        Files.walk(root).use { files ->
            files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }
                .forEach { file ->
                    Files.newInputStream(file).use { stream -> 检查调用(ClassReader(stream)) }
                }
        }
        check(BeanContainer::class.java.name in classes) { "编译目录缺少核心容器类" }
    }

    private fun 检查调用(reader: ClassReader) {
        val caller = reader.className.replace('/', '.')
        classes.add(caller)
        // 所有嵌套类和编译器生成的匿名类沿用所属顶层类的规则。
        val outer = caller.substringBefore('$')
        reader.accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?
            ): MethodVisitor {
                val method = name
                return object : MethodVisitor(Opcodes.ASM9) {
                    private var line = -1

                    override fun visitLineNumber(line: Int, start: Label) {
                        this.line = line
                    }

                    override fun visitMethodInsn(
                        opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean
                    ) {
                        记录调用(MethodRef(owner, name, descriptor))
                    }

                    // 方法引用也可能以动态调用的目标句柄形式出现。
                    override fun visitInvokeDynamicInsn(
                        name: String, descriptor: String, bootstrapMethodHandle: Handle, vararg bootstrapMethodArguments: Any
                    ) {
                        bootstrapMethodArguments.filterIsInstance<Handle>().forEach {
                            记录调用(MethodRef(it.owner, it.name, it.desc))
                        }
                    }

                    private fun 记录调用(target: MethodRef) {
                        val violations = when {
                            target in enumeration && outer !in enumerationAllowed -> enumerationViolations
                            target == invocation && outer !in invocationAllowed -> invocationViolations
                            else -> return
                        }
                        violations += "$caller.$method:$line → ${target.owner}.${target.name}"
                    }
                }
            }
        }, ClassReader.SKIP_FRAMES)
    }

    @Test
    fun `枚举声明的方法和字段必须经过统一反射入口`() {
        assertTrue(enumerationViolations.isEmpty()) {
            "请通过 ReflectionAccess 枚举成员，避免跨平台类型缺失中断扫描。\n" +
                enumerationViolations.sorted().joinToString("\n")
        }
    }

    @Test
    fun `成员枚举白名单中的类必须存在`() {
        val stale = enumerationAllowed - classes
        assertTrue(stale.isEmpty()) { "成员枚举白名单中的类已失效 $stale" }
    }

    @Test
    fun `反射调用方法必须经过统一调用器`() {
        assertTrue(invocationViolations.isEmpty()) {
            "请通过 MethodInvokers 调用方法，确保目标方法的异常统一解包。\n" +
                invocationViolations.sorted().joinToString("\n")
        }
    }

    @Test
    fun `反射调用白名单中的类必须存在`() {
        val stale = invocationAllowed - classes
        assertTrue(stale.isEmpty()) { "反射调用白名单中的类已失效 $stale" }
    }
}
