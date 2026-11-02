package top.wcpe.taboolib.ioc.metadata

import java.io.BufferedReader
import java.io.InputStream

/**
 * 读取构建期生成的 IoC 索引。
 *
 * ## 设计约束
 *
 * 1. **不抛异常**：索引损坏/格式不对时返回 null，让调用方回退到反射扫描。
 *    构建产物格式漂移不应该让插件启动失败，只能让它慢一点。
 * 2. **单趟流式**：不建 DOM 中间结构，逐行解析直接聚合到 [IndexedClass]。
 * 3. **未知记录一律跳过**：向未来兼容——新版插件写了新记录类型，旧版运行期能忽略它而不报错。
 */
object IocIndexReader {

    /**
     * 从资源流读索引。
     *
     * @return 解析成功返回索引；流为 null、版本不匹配、或没有任何组件时返回 null
     */
    fun read(stream: InputStream?): IocIndex? {
        stream ?: return null
        return runCatching { parse(stream.bufferedReader(Charsets.UTF_8)) }.getOrNull()
    }

    /**
     * 从类路径读索引。
     *
     * ## 为什么用锚点类的 ClassLoader
     *
     * 插件环境（Bukkit/Bungee/Velocity）里 `Thread.contextClassLoader` 指向**服务端自身**的
     * 加载器，而不是插件的加载器 —— 用它 `getResourceAsStream` 找不到插件 jar 内的资源。
     * 之前就是这样：索引确实打进了 jar，真机上却报「未找到构建期索引」，默默回退到反射。
     * `IocIndexReader` 自身所属的 ClassLoader 必然能看见同一 jar 内的资源，用它才是对的。
     */
    fun readFromClasspath(classLoader: ClassLoader? = IocIndexReader::class.java.classLoader): IocIndex? =
        read(classLoader?.getResourceAsStream(IocIndexFormat.RESOURCE_PATH))

    private fun parse(reader: BufferedReader): IocIndex? {
        var versionSeen = false

        val components = LinkedHashMap<String, MutableComponent>()

        reader.useLines { lines ->
            lines.forEach { rawLine ->
                if (rawLine.isEmpty() || rawLine.startsWith("#")) return@forEach
                val parts = rawLine.split(IocIndexFormat.SEPARATOR)
                when (parts[0]) {
                    IocIndexFormat.RECORD_VERSION -> {
                        if (parts.size < 2 || parts[1] != IocIndexFormat.VERSION) return null
                        versionSeen = true
                    }

                    // 组件行除了建立组件，也建立该类在聚合表里的位置
                    IocIndexFormat.RECORD_COMPONENT -> {
                        val component = parseComponent(parts) ?: return@forEach
                        holder(components, component.className).component = component
                    }

                    IocIndexFormat.RECORD_FIELD -> parseField(parts)?.let {
                        holder(components, it.ownerClassName).fields += it
                    }

                    IocIndexFormat.RECORD_METHOD -> parseMethod(parts)?.let {
                        holder(components, it.ownerClassName).methods += it
                    }

                    IocIndexFormat.RECORD_LIFECYCLE -> parseLifecycle(parts)?.let {
                        holder(components, it.ownerClassName).lifecycle += it
                    }

                    IocIndexFormat.RECORD_CONSTRUCTOR_PARAM -> parseConstructorParam(parts)?.let {
                        holder(components, it.ownerClassName).constructorParams += it
                    }

                    IocIndexFormat.RECORD_VALUE_FIELD -> parseValueField(parts)?.let {
                        holder(components, it.ownerClassName).valueFields += it
                    }

                    IocIndexFormat.RECORD_CONSTRUCTOR -> parseConstructor(parts)?.let {
                        holder(components, it.ownerClassName).constructors += it
                    }

                    IocIndexFormat.RECORD_BEAN_METHOD -> parseBeanMethod(parts)?.let {
                        holder(components, it.ownerClassName).beanMethods += it
                    }

                    // 未知记录类型：新版可能新增，忽略即可（向未来兼容）
                    else -> Unit
                }
            }
        }

        if (!versionSeen) return null
        val classes = components.values.map { it.build() }
        if (classes.none { it.component != null }) return null
        return IocIndex(classes)
    }

    private fun holder(accumulator: MutableMap<String, MutableComponent>, className: String): MutableComponent =
        accumulator.getOrPut(className) { MutableComponent(className) }

    private fun parseComponent(parts: List<String>): IndexedComponent? {
        // c\t类名\tbeanName\tkind\tscope\tlazy\tprimary\torder\tisAspect\tdependsOn
        if (parts.size < 9) return null
        return IndexedComponent(
            className = parts[1],
            beanName = parts[2].ifEmpty { deriveBeanName(parts[1]) },
            kind = parts[3].ifEmpty { IocIndexFormat.Kind.CLASS },
            scope = parts[4].ifEmpty { "singleton" },
            lazyInit = parts[5] == "1",
            primary = parts[6] == "1",
            order = parts[7].toIntOrNull() ?: Int.MAX_VALUE,
            isAspect = parts[8] == "1",
            dependsOn = parts.getOrNull(9)?.takeIf { it.isNotEmpty() }?.split(',') ?: emptyList(),
        )
    }

    private fun parseField(parts: List<String>): IndexedField? {
        // f\t类名\t字段名\t类型\t限定名\tlazy\trequired
        if (parts.size < 7) return null
        return IndexedField(
            ownerClassName = parts[1],
            fieldName = parts[2],
            typeName = parts[3],
            qualifier = parts[4].takeIf { it.isNotEmpty() },
            lazy = parts[5] == "1",
            required = parts[6] != "0",
        )
    }

    private fun parseMethod(parts: List<String>): IndexedMethod? {
        // m\t类名\t方法名\t返回类型\t参数类型(逗号)\t参数限定名(逗号)
        if (parts.size < 4) return null
        return IndexedMethod(
            ownerClassName = parts[1],
            methodName = parts[2],
            returnTypeName = parts[3],
            parameterTypeNames = splitOrEmpty(parts.getOrNull(4)),
            parameterQualifiers = splitOrEmpty(parts.getOrNull(5)).map { it.ifEmpty { null } },
        )
    }

    private fun parseLifecycle(parts: List<String>): IndexedLifecycle? {
        // l\t类名\t方法名\tPHASE\t返回类型\t参数类型(逗号)
        if (parts.size < 5) return null
        val phase = parts[3]
        if (phase != IocIndexFormat.Lifecycle.POST_CONSTRUCT &&
            phase != IocIndexFormat.Lifecycle.POST_ENABLE &&
            phase != IocIndexFormat.Lifecycle.PRE_DESTROY
        ) {
            return null
        }
        return IndexedLifecycle(
            ownerClassName = parts[1],
            methodName = parts[2],
            phase = phase,
            returnTypeName = parts[4],
            parameterTypeNames = splitOrEmpty(parts.getOrNull(5)),
        )
    }

    private fun parseConstructorParam(parts: List<String>): IndexedConstructorParam? {
        // p\t类名\t下标\t类型\t限定名\tlazy
        if (parts.size < 5) return null
        return IndexedConstructorParam(
            ownerClassName = parts[1],
            index = parts[2].toIntOrNull() ?: return null,
            typeName = parts[3],
            qualifier = parts.getOrNull(4)?.takeIf { it.isNotEmpty() },
            lazy = parts.getOrNull(5) == "1",
        )
    }

    private fun parseValueField(parts: List<String>): IndexedValueField? {
        // w\t类名\t字段名\t表达式
        if (parts.size < 4) return null
        return IndexedValueField(
            ownerClassName = parts[1],
            fieldName = parts[2],
            expression = parts[3],
        )
    }

    private fun splitOrEmpty(value: String?): List<String> =
        value?.takeIf { it.isNotEmpty() }?.split(',') ?: emptyList()

    private fun parseBeanMethod(parts: List<String>): IndexedBeanMethod? {
        // b\t配置类名\t方法名\tbeanName\t返回类型\t参数类型(逗号)\t参数限定名(逗号)
        if (parts.size < 5) return null
        return IndexedBeanMethod(
            ownerClassName = parts[1],
            methodName = parts[2],
            beanName = parts[3].ifEmpty { parts[2] },
            returnTypeName = parts[4],
            parameterTypeNames = splitOrEmpty(parts.getOrNull(5)),
            parameterQualifiers = splitOrEmpty(parts.getOrNull(6)).map { it.ifEmpty { null } },
        )
    }

    private fun parseConstructor(parts: List<String>): IndexedConstructor? {
        // k\t类名\t参数类型(逗号)\t是否@Inject
        if (parts.size < 4) return null
        return IndexedConstructor(
            ownerClassName = parts[1],
            parameterTypeNames = splitOrEmpty(parts[2]),
            isInjectAnnotated = parts[3] == "1",
        )
    }

    /** 索引缺失 beanName 时按 JavaBean 惯例从类名推导（首字母小写）。 */
    private fun deriveBeanName(className: String): String {
        val simple = className.substringAfterLast('.', className)
        return simple.replaceFirstChar { it.lowercaseChar() }
    }

    private class MutableComponent(val className: String) {
        var component: IndexedComponent? = null
        val fields = mutableListOf<IndexedField>()
        val methods = mutableListOf<IndexedMethod>()
        val lifecycle = mutableListOf<IndexedLifecycle>()
        val constructorParams = mutableListOf<IndexedConstructorParam>()
        val valueFields = mutableListOf<IndexedValueField>()
        val constructors = mutableListOf<IndexedConstructor>()
        val beanMethods = mutableListOf<IndexedBeanMethod>()

        fun build(): IndexedClass = IndexedClass(
            className = className,
            component = component,
            fields = fields.sortedBy { it.fieldName },
            methods = methods.sortedBy { it.methodName },
            lifecycle = lifecycle.sortedWith(compareBy({ it.phase }, { it.methodName })),
            constructorParams = constructorParams.sortedBy { it.index },
            valueFields = valueFields.sortedBy { it.fieldName },
            constructors = constructors,
            beanMethods = beanMethods,
        )
    }
}
