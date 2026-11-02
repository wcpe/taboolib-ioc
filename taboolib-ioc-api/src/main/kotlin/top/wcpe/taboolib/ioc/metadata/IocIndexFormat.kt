package top.wcpe.taboolib.ioc.metadata

/**
 * 编译期生成的 IoC 元数据索引。
 *
 * ## 为什么需要它
 *
 * 传统做法是运行期用 `Class.getDeclaredMethods()` / `getDeclaredFields()` 枚举成员来找
 * `@Inject` / `@PostConstruct` 等注记。这在单 jar 多平台下有个致命副作用：
 * JVM 解析方法签名时会**强制加载**参数与返回类型，碰到本平台缺失的类就抛
 * `NoClassDefFoundError`。
 *
 * 索引把这步工作搬到**构建期**：插件已用 ASM 扫过全部 class，本来就知道每个类有哪些
 * 注记成员。运行期只需读索引、再按名字精确定位（`getDeclaredField(name)` /
 * `getDeclaredMethod(name, ...)`），**不再枚举任何成员**。
 *
 * ## 存储格式
 *
 * 刻意用**纯文本行格式**而非 JSON / 二进制：
 * - 不引入任何运行期依赖（插件环境对依赖体积敏感）；
 * - 人手可读，出问题时 `unzip -p xxx.jar META-INF/.../ioc-index.txt` 就能看；
 * - 解析是单趟流式，无需建 DOM。
 *
 * 每条记录一行，字段用 `\t` 分隔（类名/成员名里不会出现制表符）。
 * 不存在的字段一律用空串占位，保证字段数量固定、解析不会错位：
 * ```
 * v\t1                                                   # 版本行，必须首行
 * c\t类名\tbeanName\tkind\tscope\tlazy\tprimary\torder\tisAspect\tdependsOn(逗号分隔)
 * f\t类名\t字段名\t类型\t限定名\tlazy\trequired           # 注入字段
 * m\t类名\t方法名\t返回类型\t参数类型(逗号)\t参数限定名(逗号)  # 注入方法
 * l\t类名\t方法名\tPHASE\t返回类型\t参数类型(逗号)          # 生命周期方法
 * p\t类名\t下标\t类型\t限定名\tlazy                     # 构造器参数
 * w\t类名\t字段名\t表达式                                 # @Value 字段
 * k\t类名\t参数类型(逗号)\t是否@Inject                # 构造器
 * b\t配置类\t方法名\tbeanName\t返回类型\t参数类型\t参数限定名  # @Bean 方法
 * ```
 */
object IocIndexFormat {

    /** 索引文件的 jar 内路径。版本号进文件名 —— 格式变更时旧索引自然失效、走回退。 */
    const val RESOURCE_PATH = "META-INF/taboolib-ioc/index-v1.txt"

    const val VERSION = "1"

    /** 字段分隔符。用制表符而非逗号：类名/方法名不会含制表符，而泛型签名可能含逗号。 */
    const val SEPARATOR = "\t"

    // ── 记录类型前缀 ──

    const val RECORD_VERSION = "v"
    const val RECORD_COMPONENT = "c"
    const val RECORD_FIELD = "f"
    const val RECORD_METHOD = "m"
    const val RECORD_LIFECYCLE = "l"
    const val RECORD_CONSTRUCTOR_PARAM = "p"
    const val RECORD_VALUE_FIELD = "w"

    /**
     * 构造器记录：`k\t类名\t参数类型(逗号)\t是否@Inject`
     *
     * 存它是因为构造器选择也依赖 `declaredConstructors` 枚举（同样会解析参数类型）。
     * 运行期按参数类型精确查找（`getDeclaredConstructor(...)`），不再枚举。
     */
    const val RECORD_CONSTRUCTOR = "k"

    /**
     * `@Bean` 方法记录：`b\t配置类名\t方法名\tbeanName\t返回类型\t参数类型(逗号)\t参数限定名(逗号)`
     *
     * 存它是因为 `ConfigurationScanner` 同样靠 `declaredMethods` 枚举找 `@Bean` 方法，
     * 而 `@Bean` 返回类型的成员也需要元数据（那些类型不一定是组件）。
     */
    const val RECORD_BEAN_METHOD = "b"

    /** 生命周期阶段。 */
    object Lifecycle {
        const val POST_CONSTRUCT = "POST_CONSTRUCT"
        const val POST_ENABLE = "POST_ENABLE"
        const val PRE_DESTROY = "PRE_DESTROY"
    }

    /** 组件形态，与静态分析报告里的 `kind` 对齐。 */
    object Kind {
        const val CLASS = "class"
        const val BEAN_METHOD = "beanMethod"
    }
}
