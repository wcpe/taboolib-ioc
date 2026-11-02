package top.wcpe.taboolib.ioc.metadata

/**
 * 索引中的一条注入字段记录（纯数据，不含反射对象）。
 */
data class IndexedField(
    val ownerClassName: String,
    val fieldName: String,
    val typeName: String,
    val qualifier: String?,
    val lazy: Boolean,
    val required: Boolean,
)

/** 索引中的一条注入方法记录。 */
data class IndexedMethod(
    val ownerClassName: String,
    val methodName: String,
    val returnTypeName: String,
    val parameterTypeNames: List<String>,
    val parameterQualifiers: List<String?>,
)

/** 索引中的一条生命周期回调记录。 */
data class IndexedLifecycle(
    val ownerClassName: String,
    val methodName: String,
    val phase: String,
    val returnTypeName: String,
    val parameterTypeNames: List<String>,
)

/** 索引中的一条构造器参数记录。 */
data class IndexedConstructorParam(
    val ownerClassName: String,
    val index: Int,
    val typeName: String,
    val qualifier: String?,
    val lazy: Boolean,
)

/**
 * 索引中的一个构造器：参数类型 + 是否标了 `@Inject`。
 *
 * 运行期按参数类型精确查找（`getDeclaredConstructor(...)`），不枚举 `declaredConstructors`。
 */
data class IndexedConstructor(
    val ownerClassName: String,
    val parameterTypeNames: List<String>,
    val isInjectAnnotated: Boolean,
)

/** 索引中的一条 `@Value` 字段记录。 */
data class IndexedValueField(
    val ownerClassName: String,
    val fieldName: String,
    val expression: String,
)

/**
 * 索引中的一条 `@Bean` 方法记录（`@Configuration` 类里的工厂方法）。
 */
data class IndexedBeanMethod(
    val ownerClassName: String,
    val methodName: String,
    val beanName: String,
    val returnTypeName: String,
    val parameterTypeNames: List<String>,
    val parameterQualifiers: List<String?>,
)

/** 索引中的一个组件记录。 */
data class IndexedComponent(
    val className: String,
    val beanName: String,
    val kind: String,
    val scope: String,
    val lazyInit: Boolean,
    val primary: Boolean,
    val order: Int,
    val isAspect: Boolean,
    val dependsOn: List<String>,
)

/**
 * 单个类在索引中的全部元数据（组件 + 成员 + 构造器参数 + 生命周期）。
 */
data class IndexedClass(
    val className: String,
    val component: IndexedComponent?,
    val fields: List<IndexedField>,
    val methods: List<IndexedMethod>,
    val lifecycle: List<IndexedLifecycle>,
    val constructorParams: List<IndexedConstructorParam>,
    val valueFields: List<IndexedValueField>,
    val constructors: List<IndexedConstructor>,
    val beanMethods: List<IndexedBeanMethod> = emptyList(),
) {
    fun lifecycleOf(phase: String): List<IndexedLifecycle> = lifecycle.filter { it.phase == phase }
}

/**
 * 构建期生成的 IoC 索引（已解析为结构化数据）。
 *
 * 只存**名字**，不存 `Class`/`Field`/`Method`。运行期由
 * [IocIndexReader] 按类名装载后解析成员。
 */
class IocIndex(private val classes: List<IndexedClass>) {

    /**
     * 按类名索引**全部**条目（含非组件类）。
     *
     * 不限于组件：`@Configuration` 里 `@Bean` 方法的返回类型可能带 `@Inject` 字段，
     * 那些类本身不是组件，但同样需要元数据才能“零枚举”地解析。
     */
    private val byName: Map<String, IndexedClass> = classes.associateBy { it.className }

    /** 全部**组件**（带 `@Component` 族注解的类），按类名排序以保证确定性。 */
    val components: List<IndexedComponent> get() = classes.mapNotNull { it.component }

    val size: Int get() = components.size

    /** 按类名查元数据（含非组件类的成员信息）。 */
    fun byClassName(className: String): IndexedClass? = byName[className]

    fun contains(className: String): Boolean = byName.containsKey(className)
}
