package top.wcpe.taboolib.ioc.scan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import top.wcpe.taboolib.ioc.annotation.Component
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.inject.ConstructorResolver
import top.wcpe.taboolib.ioc.metadata.IocIndexReader

class MemberIndexTest {

    @Component
    class Provider {
        @Inject lateinit var tool: String
        var registrations = 0

        @PostConstruct
        fun register() {
            check(tool == "test")
            registrations++
        }

        @PreDestroy
        fun stop() = Unit
    }

    private val owner = Provider::class.java.name
    private val header = "c\t$owner\tfromIndex\tclass\tsingleton\t0\t0\t2147483647\t0\t"
    private val field = "f\t$owner\ttool\tjava.lang.String\t\t0\t1"
    private val register = "l\t$owner\tregister\tPOST_CONSTRUCT\tvoid\t"
    private val stop = "l\t$owner\tstop\tPRE_DESTROY\tvoid\t"
    private val scanner = ClassScanner(ConstructorResolver())

    private fun resolve(vararg members: String) = run {
        val data = (listOf("v\t1", header) + members).joinToString("\n")
        val index = requireNotNull(IocIndexReader.read(data.byteInputStream()))
        requireNotNull(scanner.scanWithIndex(Provider::class.java, index.byClassName(owner)))
    }

    @Test
    fun `完整的组件使用索引且回调只执行一次`() {
        val bean = resolve(field, register, stop)
        assertEquals("fromIndex", bean.name)
        val instance = Provider()
        bean.injectFields.single().field.apply { isAccessible = true }.set(instance, "test")
        bean.postConstructMethods.single().invoke(instance)
        assertEquals(1, instance.registrations)
        assertEquals("stop", bean.preDestroyMethods.single().name)
    }

    @Test
    fun `删除注册回调后按类回退并找回生命周期`() {
        val bean = resolve(field, stop)
        assertEquals("register", bean.postConstructMethods.single().name)
        assertEquals("provider", bean.name)
    }

    @Test
    fun `截断字段记录后必须恢复注入且不能只保留回调`() {
        val bean = resolve("f\t$owner", register, stop)
        assertEquals("tool", bean.injectFields.single().field.name)
        assertEquals("register", bean.postConstructMethods.single().name)
    }

    @Test
    fun `错类型错阶段和重复记录均按类回退`() {
        for (def in listOf(
            resolve(field.replace("java.lang.String", "java.lang.Integer"), register, stop),
            resolve(field, register.replace("POST_CONSTRUCT", "POST_ENABLE"), stop),
            resolve(field, register, register, stop),
            resolve(field, register, stop, "f\t$owner\tbogus\tint\t\t0\t1"),
        )) {
            assertEquals("provider", def.name)
            assertEquals(String::class.java, def.injectFields.single().requiredType)
            assertEquals("register", def.postConstructMethods.single().name)
            assertTrue(def.postEnableMethods.isEmpty())
        }
    }

    @Test
    fun `多组件索引只回退受损类并保留健康类索引`() {
        val other = SampleComponent::class.java
        val otherName = other.name
        val data = listOf(
            "v\t1", header, field, register, stop,
            "c\t$otherName\tbadIndex\tclass\tsingleton\t0\t0\t0\t0\t",
            "f\t$otherName\tdependency\tjava.lang.String\t\t0\t1",
        ).joinToString("\n")
        val index = requireNotNull(IocIndexReader.read(data.byteInputStream()))
        val broken = requireNotNull(scanner.scanWithIndex(other, index.byClassName(other.name)))
        assertEquals("sampleComponent", broken.name)
        assertEquals("setOther", broken.injectMethods.single().method.name)
        assertEquals("port", broken.valueFields.single().field.name)
        assertEquals("afterEnable", broken.postEnableMethods.single().name)
        assertEquals("fromIndex", scanner.scanWithIndex(Provider::class.java, index.byClassName(owner))?.name)
    }

    @Test
    fun `完整索引不解析无关注解参数或缺失平台的方法签名`() {
        val internalName = "fixture/Isolated"
        val bytes = ClassWriter(0).run {
            visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
            visitAnnotation(Type.getDescriptor(Component::class.java), true).visitEnd()
            visitField(Opcodes.ACC_PUBLIC, "tool", "Ljava/lang/String;", null, null).apply {
                visitAnnotation(Type.getDescriptor(Inject::class.java), true).apply {
                    visit("required", false)
                    visitEnd()
                }
                visitAnnotation("Lfixture/Unrelated;", true).apply {
                    visitArray("nested").apply {
                        visitAnnotation(null, "Lfixture/Nested;").apply {
                            visitEnum("value", "Lfixture/MissingEnum;", "ANY")
                            visitEnd()
                        }
                        visitEnd()
                    }
                    visitEnd()
                }
                visitEnd()
            }
            visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(Opcodes.RETURN)
                visitMaxs(1, 1)
                visitEnd()
            }
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_NATIVE, "unused", "(Lfixture/Missing;)V", null, null).visitEnd()
            visitEnd()
            toByteArray()
        }
        val loader = object : ClassLoader(javaClass.classLoader) {
            var missingLookups = 0
            fun define() = defineClass("fixture.Isolated", bytes, 0, bytes.size)
            override fun getResourceAsStream(name: String) =
                if (name == "$internalName.class") bytes.inputStream() else super.getResourceAsStream(name)
            override fun findClass(name: String): Class<*> {
                if (name == "fixture.Missing") missingLookups++
                return super.findClass(name)
            }
        }
        val type = loader.define()
        val data = listOf(
            "v\t1", header.replace(owner, type.name),
            "f\t${type.name}\ttool\tjava.lang.String\t\t0\t0",
            "k\t${type.name}\t\t0",
        ).joinToString("\n")
        val index = requireNotNull(IocIndexReader.read(data.byteInputStream()))
        val definition = requireNotNull(scanner.scanWithIndex(type, index.byClassName(type.name)))
        assertEquals("fromIndex", definition.name)
        assertEquals(false, definition.injectFields.single().required)
        assertEquals(0, loader.missingLookups)
    }
}
