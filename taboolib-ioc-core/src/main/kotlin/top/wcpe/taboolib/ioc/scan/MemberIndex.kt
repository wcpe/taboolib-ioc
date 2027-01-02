package top.wcpe.taboolib.ioc.scan

import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.PostEnable
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Resource
import top.wcpe.taboolib.ioc.annotation.Value
import top.wcpe.taboolib.ioc.bean.BeanDefinition
import top.wcpe.taboolib.ioc.metadata.IndexedClass
import top.wcpe.taboolib.ioc.metadata.IocIndexFormat
import java.io.DataInputStream
import java.io.IOException

/** 仅对通过平台筛选的当前类作选择，不把残缺的索引和反射结果拼成一份定义。 */
internal fun ClassScanner.scanWithIndex(type: Class<*>, entry: IndexedClass?): BeanDefinition? {
    if (entry?.component == null) return scan(type)
    if (!PlatformGate.isMatched(type)) return null
    if (!MemberIndex.matches(type, entry)) return scan(type)
    val bean = IndexedBeanFactory.build(entry, type) ?: return null
    // 即使字节码相符，精确查找也可能因运行时缺少签名中的类型而失败。
    val callbacks = bean.postConstructMethods.size + bean.postEnableMethods.size + bean.preDestroyMethods.size
    return if (bean.injectFields.size != entry.fields.size || bean.injectMethods.size != entry.methods.size ||
        bean.valueFields.size != entry.valueFields.size || callbacks != entry.lifecycle.size
    ) scan(type) else bean
}

/**
 * v1 没有成员计数或摘要，合法的末行被删与原本没有该成员在文本中无法区分。
 * 对照定义类的 RuntimeVisibleAnnotations，不枚举反射成员、不解析无关平台的签名。
 * 仅比较注入、值字段和生命周期的种类、名称、描述符及重数，构造器沿用原有解析策略。
 */
private object MemberIndex {

    private data class Member(val role: String, val name: String, val descriptor: String)

    private fun descriptor(type: Class<*>) = "L${type.name.replace('.', '/')};"

    // 从真实类型推导，以兼容插件的包重定位。
    private val roles = mapOf(
        descriptor(Inject::class.java) to "inject",
        descriptor(Resource::class.java) to "inject",
        descriptor(Value::class.java) to "value",
        descriptor(PostConstruct::class.java) to IocIndexFormat.Lifecycle.POST_CONSTRUCT,
        descriptor(PostEnable::class.java) to IocIndexFormat.Lifecycle.POST_ENABLE,
        descriptor(PreDestroy::class.java) to IocIndexFormat.Lifecycle.PRE_DESTROY,
    )

    private fun jvmType(type: String): String = when (type) {
        "void" -> "V"
        "boolean" -> "Z"
        "byte" -> "B"
        "char" -> "C"
        "short" -> "S"
        "int" -> "I"
        "long" -> "J"
        "float" -> "F"
        "double" -> "D"
        else -> when {
            type.endsWith("[]") -> "[" + jvmType(type.dropLast(2))
            type.startsWith("[") -> type.replace('.', '/')
            else -> "L${type.replace('.', '/')};"
        }
    }

    private fun signature(params: List<String>, result: String) =
        params.joinToString("", "(", ")") { jvmType(it) } + jvmType(result)

    fun matches(type: Class<*>, entry: IndexedClass): Boolean {
        if (type.name != entry.className) return false
        val expected = mutableSetOf<Member>()
        entry.fields.forEach { expected += Member("inject", it.fieldName, jvmType(it.typeName)) }
        entry.valueFields.forEach { expected += Member("value", it.fieldName, "") }
        entry.methods.forEach { expected += Member("inject", it.methodName, signature(it.parameterTypeNames, it.returnTypeName)) }
        entry.lifecycle.forEach { expected += Member(it.phase, it.methodName, signature(it.parameterTypeNames, it.returnTypeName)) }
        if (expected.size != entry.fields.size + entry.valueFields.size + entry.methods.size + entry.lifecycle.size) return false

        val name = type.name.replace('.', '/')
        return try {
            val stream = type.getResourceAsStream("/$name.class") ?: return false
            DataInputStream(stream.buffered()).use { input ->
                val pool = input.constantPool()
                input.readUnsignedShort() // access_flags
                val owner = pool[input.readUnsignedShort()] as? Int ?: return false
                if (pool[owner] != name) return false
                input.readUnsignedShort() // super_class
                input.skipFully(2 * input.readUnsignedShort())
                input.members(pool, expected) && input.members(pool, expected) && expected.isEmpty()
            }
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IndexOutOfBoundsException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** JVMS 4.4。只留 UTF-8 和类名索引，未知标签直接放弃该类的索引。 */
    private fun DataInputStream.constantPool(): Array<Any?> {
        require(readInt() == 0xCAFEBABE.toInt())
        readInt() // minor_version, major_version
        val pool = arrayOfNulls<Any>(readUnsignedShort())
        var i = 1
        while (i < pool.size) {
            when (readUnsignedByte()) {
                1 -> pool[i] = readUTF()
                7 -> pool[i] = readUnsignedShort()
                8, 16, 19, 20 -> skipFully(2)
                15 -> skipFully(3)
                3, 4, 9, 10, 11, 12, 17, 18 -> skipFully(4)
                5, 6 -> {
                    skipFully(8)
                    i++
                }
                else -> throw IOException("未知常量池标签")
            }
            i++
        }
        return pool
    }

    /** JVMS 4.5、4.6。方法体、调试表和其他属性按长度跳过。 */
    private fun DataInputStream.members(pool: Array<Any?>, remaining: MutableSet<Member>): Boolean {
        repeat(readUnsignedShort()) {
            readUnsignedShort()
            val name = pool[readUnsignedShort()] as? String ?: return false
            val desc = pool[readUnsignedShort()] as? String ?: return false
            repeat(readUnsignedShort()) {
                val attribute = pool[readUnsignedShort()]
                val length = readInt()
                if (attribute != "RuntimeVisibleAnnotations" || name == "<init>") {
                    skipFully(length)
                } else {
                    repeat(readUnsignedShort()) {
                        val role = roles[pool[readUnsignedShort()] as? String ?: return false]
                        if (role != null && !remaining.remove(Member(role, name, if (role == "value") "" else desc))) return false
                        skipPairs(0)
                    }
                }
            }
        }
        return true
    }

    /** JVMS 4.7.16.1。嵌套注解是参数值，不能算成该成员的注解。 */
    private fun DataInputStream.skipPairs(depth: Int) {
        repeat(readUnsignedShort()) {
            readUnsignedShort()
            skipValue(depth)
        }
    }

    private fun DataInputStream.skipValue(depth: Int) {
        require(depth < 64)
        when (readUnsignedByte().toChar()) {
            'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 's', 'c' -> skipFully(2)
            'e' -> skipFully(4)
            '@' -> {
                readUnsignedShort()
                skipPairs(depth + 1)
            }
            '[' -> repeat(readUnsignedShort()) { skipValue(depth + 1) }
            else -> throw IOException("未知注解参数类型")
        }
    }

    private fun DataInputStream.skipFully(length: Int) {
        require(length >= 0)
        var left = length
        while (left > 0) {
            val count = skipBytes(left)
            if (count == 0) throw IOException("类文件不完整")
            left -= count
        }
    }
}
