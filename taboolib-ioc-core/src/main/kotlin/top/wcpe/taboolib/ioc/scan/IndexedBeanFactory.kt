package top.wcpe.taboolib.ioc.scan

import top.wcpe.taboolib.ioc.bean.BeanDefinition
import top.wcpe.taboolib.ioc.bean.BeanScopes
import top.wcpe.taboolib.ioc.bean.InjectField
import top.wcpe.taboolib.ioc.bean.InjectMethod
import top.wcpe.taboolib.ioc.bean.InjectParameter
import top.wcpe.taboolib.ioc.bean.ValueField
import top.wcpe.taboolib.ioc.inject.ConstructorResolver
import top.wcpe.taboolib.ioc.inject.resolveConstructorParameters
import top.wcpe.taboolib.ioc.metadata.IndexedClass
import top.wcpe.taboolib.ioc.metadata.IndexedLifecycle
import top.wcpe.taboolib.ioc.metadata.IocIndexFormat
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 把构建期索引还原为运行期 [BeanDefinition]。
 *
 * ## 这是“零扫描”的核心
 *
 * 构造器记录完整时**不枚举成员**：不调 `getDeclaredMethods()` / `getDeclaredFields()` /
 * `getDeclaredConstructors()`。全部改为按索引里已经写好的**名字与参数类型**去精确查找：
 *
 * ```
 * 成员枚举（会解析全部签名）         →  精确查找（只解析目标成员）
 * clazz.declaredMethods              →  clazz.getDeclaredMethod(name, *paramTypes)
 * clazz.declaredFields               →  clazz.getDeclaredField(name)
 * clazz.declaredConstructors         →  clazz.getDeclaredConstructor(*paramTypes)
 * ```
 *
 * 差别不是“快一点”：单 jar 多平台时，成员枚举会撞上本平台不存在的类型（如 Bukkit 端
 * 引用 `net.md_5.bungee.api.CommandSender`）而抛 `NoClassDefFoundError`；而索引里只含
 * **属于当前平台的组件**（构建期已按 `@PlatformSide` 过滤），精确查找也只会触碰索引里点名
 * 的那些成员，从未被点名的跨平台成员根本不会被解析。
 *
 * ## 降级约定
 *
 * 索引里的成员在运行期找不到（版本对不上 / 混淆 / relocate 后名字变了）时，此**该成员单独跳过**，
 * 不让整个 Bean 失败，更不让它拖垮扫描链。所以这里用 [resolveField]/[resolveMethod] 包了容错。
 */
internal object IndexedBeanFactory {

    /**
     * 构建一个组件的 [BeanDefinition]。
     *
     * @param indexed 构建期索引条目
     * @param type 已经装载的类
     * @return 非本平台（`@PlatformSide` 不含当前平台）或非组件时返回 null
     */
    fun build(indexed: IndexedClass, type: Class<*>): BeanDefinition? {
        val component = indexed.component ?: return null

        // 索引是构建期全量产物，同时包含 Bukkit / Bungee / Velocity 三端组件。
        // 必须与反射路径同样做平台门控，否则会在本平台去构建、注入跨平台组件，
        // 反而制造出本来要避免的 NoClassDefFoundError（真机已验证过这个回归）。
        if (!PlatformGate.isMatched(type)) return null

        val constructor = resolveConstructor(indexed, type)
        val injectFields = indexed.fields.mapNotNull { resolveField(type, it) }
        val injectMethods = indexed.methods.mapNotNull { resolveMethod(type, it) }
        // 旧索引可能只写组件，或只写构造器签名。注册前补齐依赖，保证排序和注入使用相同的参数。
        val types = constructor.parameterTypes
        val params = indexed.constructorParams
        val complete = params.size == types.size && params.indices.all { i ->
            params[i].index == i && loadClass(params[i].typeName) == types[i]
        }
        val constructorParameters = if (complete) {
            params.mapIndexed { i, param -> InjectParameter(types[i], param.qualifier, param.lazy) }
        } else {
            resolveConstructorParameters(constructor)
        }
        val postConstructMethods = resolveLifecycle(indexed, type, IocIndexFormat.Lifecycle.POST_CONSTRUCT)
        val postEnableMethods = resolveLifecycle(indexed, type, IocIndexFormat.Lifecycle.POST_ENABLE)
        val preDestroyMethods = resolveLifecycle(indexed, type, IocIndexFormat.Lifecycle.PRE_DESTROY)
        val valueFields = indexed.valueFields.mapNotNull { entry ->
            resolveRawField(type, entry.fieldName)?.let { ValueField(it, entry.expression) }
        }

        val dependencies = constructorParameters +
            injectFields.map { InjectParameter(it.requiredType, it.nameQualifier, it.lazy) } +
            injectMethods.flatMap { method -> method.parameters }

        return BeanDefinition(
            name = component.beanName,
            type = type,
            constructor = constructor,
            injectFields = injectFields,
            injectMethods = injectMethods,
            postConstruct = postConstructMethods.firstOrNull(),
            postEnable = postEnableMethods.firstOrNull(),
            preDestroy = preDestroyMethods.firstOrNull(),
            constructorParameters = constructorParameters,
            dependencies = dependencies,
            lazyInit = component.lazyInit,
            scope = BeanScopes.normalize(component.scope),
            isAspect = component.isAspect,
            isPrimary = component.primary,
            order = component.order,
            valueFields = valueFields,
            dependsOn = component.dependsOn,
            postConstructMethods = postConstructMethods,
            postEnableMethods = postEnableMethods,
            preDestroyMethods = preDestroyMethods,
        )
    }

    /**
     * 解析一个**非组件**类的成员元数据，用于 `@Bean` 方法的返回类型。
     *
     * `@Configuration` 里的 `@Bean` 方法产出的实例，其类型可能带 `@Inject` 字段与生命周期回调；
     * 而这些类型不一定是 `@Component`。旧路径靠 `ConfigurationScanner` 枚举成员拿到它们，
     * 索引路径则用本方法——同样**不枚举成员**。
     *
     * @param indexed 构建期索引条目（非组件，component == null）
     * @param returnType `@Bean` 方法的返回类型
     */
    fun buildBeanMethodProduct(indexed: IndexedClass, returnType: Class<*>, beanName: String): BeanDefinition {
        val injectFields = indexed.fields.mapNotNull { resolveField(returnType, it) }
        val injectMethods = indexed.methods.mapNotNull { resolveMethod(returnType, it) }
        val postConstructMethods = resolveLifecycle(indexed, returnType, IocIndexFormat.Lifecycle.POST_CONSTRUCT)
        val postEnableMethods = resolveLifecycle(indexed, returnType, IocIndexFormat.Lifecycle.POST_ENABLE)
        val preDestroyMethods = resolveLifecycle(indexed, returnType, IocIndexFormat.Lifecycle.PRE_DESTROY)
        val valueFields = indexed.valueFields.mapNotNull { entry ->
            resolveRawField(returnType, entry.fieldName)?.let { ValueField(it, entry.expression) }
        }
        return BeanDefinition(
            name = beanName,
            type = returnType,
            constructor = null,
            injectFields = injectFields,
            injectMethods = injectMethods,
            postConstruct = postConstructMethods.firstOrNull(),
            postEnable = postEnableMethods.firstOrNull(),
            preDestroy = preDestroyMethods.firstOrNull(),
            constructorParameters = emptyList(),
            dependencies = injectFields.map { InjectParameter(it.requiredType, it.nameQualifier, it.lazy) } +
                injectMethods.flatMap { method -> method.parameters },
            valueFields = valueFields,
            postConstructMethods = postConstructMethods,
            postEnableMethods = postEnableMethods,
            preDestroyMethods = preDestroyMethods,
        )
    }

    /** 完整索引精确查找，旧索引缺失或签名过期时才按反射扫描规则选择构造器。 */
    private fun resolveConstructor(indexed: IndexedClass, type: Class<*>): Constructor<*> {
        val candidates = indexed.constructors.sortedWith(
            // 与 ConstructorResolver 同口径：参数多者优先（便于解析依赖），@Inject 优先
            compareByDescending<top.wcpe.taboolib.ioc.metadata.IndexedConstructor> { it.isInjectAnnotated }
                .thenByDescending { it.parameterTypeNames.size },
        )
        candidates.forEach { candidate ->
            val parameterTypes = candidate.parameterTypeNames.map { loadClass(it) ?: return@forEach }
            runCatching { type.getDeclaredConstructor(*parameterTypes.toTypedArray()) }
                .getOrNull()?.let { return it }
        }
        // 不能直接取无参构造器，否则会跳过同时存在的 @Inject 构造器。
        return ConstructorResolver().resolve(type)
    }

    /** 按名字精确取字段。 */
    private fun resolveRawField(type: Class<*>, fieldName: String): Field? =
        runCatching { type.getDeclaredField(fieldName).also { it.isAccessible = true } }.getOrNull()

    /**
     * 按名字 + 索引中的类型名取字段，并组装为 [InjectField]。
     *
     * 类型与元数据均以**索引为准**：即使在当前平台 `field.type` 不可解析（那正是要避开的情形），
     * 也不影响它被记录与应用。元数据直接来自索引条目参数，不依赖任何全局可变状态。
     */
    private fun resolveField(type: Class<*>, indexed: top.wcpe.taboolib.ioc.metadata.IndexedField): InjectField? {
        val field = resolveRawField(type, indexed.fieldName) ?: return null
        return InjectField(
            field = field,
            requiredType = loadClass(indexed.typeName) ?: field.type,
            nameQualifier = indexed.qualifier,
            lazy = indexed.lazy,
            required = indexed.required,
        )
    }

    /** 按名字 + 参数类型精确取方法。 */
    private fun resolveMethod(type: Class<*>, indexed: top.wcpe.taboolib.ioc.metadata.IndexedMethod): InjectMethod? {
        val parameterTypes = indexed.parameterTypeNames.map { loadClass(it) ?: return null }
        val method = runCatching {
            type.getDeclaredMethod(indexed.methodName, *parameterTypes.toTypedArray()).also { it.isAccessible = true }
        }.getOrNull() ?: return null

        val parameters = parameterTypes.mapIndexed { index, parameterType ->
            InjectParameter(
                type = parameterType,
                nameQualifier = indexed.parameterQualifiers.getOrNull(index),
            )
        }
        return InjectMethod(method, parameters)
    }

    /** 按生命周期阶段取全部回调方法。 */
    private fun resolveLifecycle(indexed: IndexedClass, type: Class<*>, phase: String): List<Method> =
        indexed.lifecycleOf(phase).mapNotNull { entry -> resolveLifecycleMethod(type, entry) }

    private fun resolveLifecycleMethod(type: Class<*>, entry: IndexedLifecycle): Method? {
        val parameterTypes = entry.parameterTypeNames.map { loadClass(it) ?: return null }
        return runCatching {
            type.getDeclaredMethod(entry.methodName, *parameterTypes.toTypedArray()).also { it.isAccessible = true }
        }.getOrNull()
    }

    /**
     * 装载类型。用本插件的 ClassLoader（而非默认的 system loader），
     * 否则 relocate 后的类与运行期注入的库都看不到。
     *
     * 装载失败返回 null：调用方均按“跳过该成员”处理。
     */
    private fun loadClass(typeName: String): Class<*>? {
        if (typeName.isEmpty() || typeName == "void") return Void.TYPE
        return PRIMITIVES[typeName] ?: runCatching {
            Class.forName(typeName, false, IndexedBeanFactory::class.java.classLoader)
        }.getOrNull()
    }

    private val PRIMITIVES = mapOf(
        "boolean" to Boolean::class.javaPrimitiveType!!,
        "byte" to Byte::class.javaPrimitiveType!!,
        "char" to Char::class.javaPrimitiveType!!,
        "short" to Short::class.javaPrimitiveType!!,
        "int" to Int::class.javaPrimitiveType!!,
        "long" to Long::class.javaPrimitiveType!!,
        "float" to Float::class.javaPrimitiveType!!,
        "double" to Double::class.javaPrimitiveType!!,
    )
}
