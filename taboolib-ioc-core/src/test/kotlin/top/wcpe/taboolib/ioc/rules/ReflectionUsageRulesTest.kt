package top.wcpe.taboolib.ioc.rules

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.streams.asSequence

/**
 * 架构约束：**反射只能通过 [top.wcpe.taboolib.ioc.scan.ReflectionAccess] 调用**。
 *
 * ## 为什么做成测试而不是写在文档里
 *
 * 这个缺陷真实发生过：`ClassScanner` 有 9 处 `declaredMethods`/`declaredFields` 裸调用、
 * 一处容错都没有；而同一个 jar 里 `ObjectInjector`、`KotlinPropertyAnnotations` 对同一个
 * 失败模式（单 jar 多端引用它平台类 → `NoClassDefFoundError`）都写了防御。
 * 分散写 try/catch，必然会在新增代码处漏掉——靠人盯 code review 拦不住。
 *
 * 做成测试后，违规会直接让 `./gradlew build`（CI 跑的就是它）变红，代价是写代码的人
 * 当场就能看到，而不是上线后某个服主的插件自我禁用。
 *
 * ## 规则边界
 *
 * 禁止的是**会触发类型解析**的反射：
 * - `Class.getDeclaredMethods()` / `getDeclaredFields()`
 *   —— JVM 会解析方法参数/返回类型与字段类型，引用缺失类型即抛 `NoClassDefFoundError`
 *
 * 允许的（不触发签名解析）：
 * - `Class.getDeclaredMethod(name, ...)` / `getDeclaredField(name)` —— 只查指定成员
 * - `isAnnotationPresent` / `getAnnotation` —— 只读常量池
 * - `Class.forName` —— 只做装载，不解析成员
 *
 * 注：`getDeclaredMethod` 也会解析**签名中已声明的参数类型**，因此若需严苛场景仍应走
 * `ReflectionAccess.declaredMethod`（它已带容错）。本检查先把最高频、最危险的两种卡死。
 */
class ReflectionUsageRulesTest {

    /** 允许出现裸反射的文件（白名单必须带理由）。 */
    private val allowedFiles = mapOf(
        "ReflectionAccess.kt" to "反射的统筹入口，所有容错逻辑就在这个文件里",
        "ComponentVisitor.kt" to "须通过反射调用 TabooLib 的 ProjectScannerKt（跨版本兼容），只调 Class.forName/methods",
        "KotlinPropertyAnnotations.kt" to "Kotlin 属性注解载体查找，自带 NoClassDefFoundError 防御",
        "ObjectInjector.kt" to "object 字段注入，自带逐类 Throwable 防御",
    )

    /**
     * 会触发 JVM 类型解析、必须走 ReflectionAccess 的调用。
     *
     * 先剥掉合法的 `ReflectionAccess.declaredXxx(...)` 前缀再匹配：
     * 否则正确的调用点（`ReflectionAccess.declaredMethods(clazz)`）会被自己的规则误判。
     */
    private val forbiddenPatterns = listOf(
        Regex("""\.declaredMethods\b"""),
        Regex("""\.declaredFields\b"""),
    )

    /** 合法前缀：这些出现之处说明已经走了统一入口或反射目标本就不是 Class。 */
    private val allowedPrefixes = listOf(
        "ReflectionAccess.declaredMethods",
        "ReflectionAccess.declaredFields",
        "ReflectionAccess.declaredMethod",
    )

    private fun isViolation(line: String): Boolean {
        // 把合法前缀从行里剔除后仍有裸调用，才算违规
        var remaining = line
        allowedPrefixes.forEach { prefix -> remaining = remaining.replace(prefix, "__ALLOWED__") }
        return forbiddenPatterns.any { it.containsMatchIn(remaining) }
    }

    @Test
    fun `业务代码不得直接调用 declaredMethods 或 declaredFields`() {
        val violations = mutableListOf<String>()
        mainSources().forEach { file ->
            val name = file.fileName.toString()
            if (allowedFiles.containsKey(name)) return@forEach
            // 去掉注释：注释里提到 `declaredMethods` 是说明，不是在调用
            val code = stripComments(Files.readString(file))
            code.lineSequence().forEachIndexed { index, line ->
                if (isViolation(line)) {
                    violations += "${file.fileName}:${index + 1}  ${line.trim()}"
                }
            }
        }
        assertTrue(violations.isEmpty()) {
            """
            发现绕过 ReflectionAccess 的裸反射调用（${violations.size} 处）：
            ${violations.joinToString("\n") { "  $it" }}

            declaredMethods / declaredFields 会让 JVM 解析全部类型引用；单 jar 多平台时
            必然撞上本平台缺失的类（如 Bukkit 端引用 net.md_5.bungee.api.CommandSender），
            抛 NoClassDefFoundError 并从 LOAD 阶段冒泡，中断整条注入链。

            改用 top.wcpe.taboolib.ioc.scan.ReflectionAccess.declaredMethods(clazz) /
            .declaredFields(clazz)：它只吞类型解析类 Error，其余原样抛出。

            确需例外时，把文件名加进本测试的 allowedFiles 并写明理由。
            """.trimIndent()
        }
    }

    @Test
    fun `白名单不得引用已不存在的文件`() {
        val existing = mainSources().map { it.fileName.toString() }.toSet()
        val stale = allowedFiles.keys.filterNot { it in existing }
        assertTrue(stale.isEmpty()) {
            "白名单条目已失效（文件不存在或已改名），请清理：$stale" +
                "——过期白名单会让同名新文件意外绕过检查"
        }
    }

    private fun mainSources(): List<Path> {
        val root = locateCoreModule()
        val sourceDir = root.resolve("src/main/kotlin")
        check(Files.isDirectory(sourceDir)) { "找不到主源码目录: $sourceDir" }
        return Files.walk(sourceDir).use { stream ->
            stream.asSequence()
                .filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                .toList()
        }
    }

    /** 允许直接 `Method.invoke` 的类（唯一入口，兜底逻辑就在这里）。 */
    private val methodInvokeAllowed = setOf("MethodInvokers")

    /**
     * ## 规则二：禁止业务代码直接调 `Method.invoke`
     *
     * 为什么必须做成规则：改造前容器里有 44 处 `Method.invoke`，散落在 AOP、注入、
     * 生命周期、作用域、扫描器里。它们各自处理「怎么解包 `InvocationTargetException`」——
     * 有的解包，有的不解包。于是**同一个异常，走句柄路径与走反射路径抛出的类型不一样**，
     * 业务代码 catch 到的是 `InvocationTargetException` 而不是它真正抛的那个异常。
     * 这种缺陷不报错、不崩，只让上游 `catch (MyException e)` 静默失效。
     * 集中到 [top.wcpe.taboolib.ioc.invoke.MethodInvokers] 后，异常语义才统一。
     *
     * ## 为什么查字节码而不是查源码（这条规则踩过坑）
     *
     * 第一版写成「先找出声明为 `Method` 的标识符，再看它有没有 `.invoke(`」。
     * 用一个 `for (method in preDestroyMethods) { method.invoke(instance) }` 去验证——
     * **规则没报**。因为循环变量没有显式类型标注，源码里根本看不出 `method` 是 `Method`。
     * 也就是说那种写法看着在守，实际对最常见的形态（循环变量、`val` 推断、解构）全部漏报。
     * 一条从不触发的规则，与没有规则等价。
     *
     * 字节码不靠猜：`Method.invoke` 在常量池里就是一个确定的方法引用。这里对每个 class
     * 做**字节级预筛**（先看原始字节里有没有 `java/lang/reflect/Method` 字串，绝大多数类
     * 一次内存比较就排除），再用 `javap -c` 确认真的是 `Method.invoke` 调用点。
     * 这样变量叫什么、怎么写循环、有没有类型标注，全都不影响。
     */
    @Test
    fun `业务代码不得直接调用 Method点invoke`() {
        val classesDir = locateClassesDir()
        val offenders = mutableListOf<String>()
        Files.walk(classesDir).use { stream ->
            stream.asSequence()
                .filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }
                .forEach { classFile ->
                    val binaryName = classesDir.relativize(classFile).toString()
                        .removeSuffix(".class")
                        .replace('/', '.')
                    val topLevel = binaryName.substringBefore('$')
                    if (topLevel.substringAfterLast('.') in methodInvokeAllowed) return@forEach
                    // 字节级预筛：常量池里连字符串都没有，就不可能调它
                    if (!containsAscii(classFile, "java/lang/reflect/Method")) return@forEach
                    if (javapReferencesMethodInvoke(classFile)) {
                        offenders += binaryName
                    }
                }
        }
        assertTrue(offenders.isEmpty()) {
            """
            发现直接调用 Method.invoke 的类（${offenders.size} 个）：
            ${offenders.joinToString("\n") { "  $it" }}

            Method.invoke 会把目标方法抛的异常包一层 InvocationTargetException，而 MethodHandle
            直接抛原始异常。两条路径混用，同一个异常对调用方就是两种类型，上游的
            catch (XxxException) 会静默失效——不报错、不崩溃，只是行为悄悄变了。

            改用 top.wcpe.taboolib.ioc.invoke.MethodInvokers 的工厂：
              MethodInvokers.bind(target, method).invoke(null, args)   // 接收者固定 + 实参数组
              MethodInvokers.bindSingle(target, method).invoke(arg)    // 接收者固定 + 单实参（零分配）
              MethodInvokers.bindNone(target, method).invoke()         // 接收者固定 + 无参
              MethodInvokers.unbound(method).invoke(target, args)      // 接收者每次不同
              MethodInvokers.static(method).invoke(null, args)         // 静态方法

            它会自动选 MethodHandle（privateLookupIn → lookup → 反射兜底），
            并把异常统一解包为原始异常。确需绕过时把类名加进 methodInvokeAllowed 并写明理由。
            """.trimIndent()
        }
    }

    @Test
    fun `Method点invoke 白名单不得引用已不存在的类`() {
        // 归一成点分二进制名再比：类文件路径是 `top/wcpe/.../MethodInvokers.class`，
        // 拿斜杠分隔的路径去和 `MethodInvokers` 比永远对不上（这个错误当前已经犯过一次）。
        val existing = binaryNames(locateClassesDir())
        val stale = methodInvokeAllowed.filterNot { name ->
            // 匹配“类名本身”或它的嵌套 / 内部 lambda 类（`MethodInvokers$rawHandle$1`）。
            existing.any { full ->
                val simple = full.substringAfterLast('.')
                simple == name || simple.startsWith("$name\$")
            }
        }
        assertTrue(stale.isEmpty()) { "白名单条目已失效，请清理：$stale" }
    }

    /** 编译产物里的全部类，统一归一为点分二进制名（外部类与内部类都保留完整名）。 */
    private fun binaryNames(classesDir: Path): List<String> {
        val names = ArrayList<String>()
        Files.walk(classesDir).use { stream ->
            stream.asSequence()
                .filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }
                .forEach { classFile ->
                    names += classesDir.relativize(classFile).toString()
                        .removeSuffix(".class")
                        .replace('/', '.')
                }
        }
        return names
    }

    /** 在原始字节中查找 ASCII 子串（不做解码，大小写敏感）。 */
    private fun containsAscii(file: Path, needle: String): Boolean {
        val haystack = Files.readAllBytes(file)
        val target = needle.toByteArray(Charsets.UTF_8)
        outer@ for (i in 0..haystack.size - target.size) {
            for (j in target.indices) {
                if (haystack[i + j] != target[j]) continue@outer
            }
            return true
        }
        return false
    }

    /**
     * 用 `javap -c` 看真实反汇编，确认该 class 真的引用了 `Method.invoke`。
     *
     * 为什么要多这一步：字节预筛只能证明「常量池里出现过 `java/lang/reflect/Method`」——
     * `ReflectionAccess.declaredMethods`、`Method` 类型的字段/参数都会命中它，
     * 但那些都不等于“调了 `invoke`”。预筛负责快，javap 负责准。
     */
    private fun javapReferencesMethodInvoke(classFile: Path): Boolean {
        val javap = Paths.get(System.getProperty("java.home"), "bin", "javap").toString()
        val process = ProcessBuilder(javap, "-p", "-c", classFile.toString())
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        return output.contains("java/lang/reflect/Method.invoke")
    }

    /**
     * 定位编译产物目录：与 [locateCoreModule] 同一套容错（执行目录因运行方式而异）。
     * 找不到就明确报错——静默跳过等于检查失效。
     */
    private fun locateClassesDir(): Path {
        val module = locateCoreModule()
        val candidates = listOf(
            module.resolve("build/classes/kotlin/main"),
            module.resolve("build/classes/kotlin/jvm/main"),
        )
        return candidates.firstOrNull { Files.isDirectory(it) }
            ?: error(
                "找不到编译产物目录，无法检查 Method.invoke 用法。候选：$candidates" +
                    "（本规则查字节码，必须先编译：./gradlew :taboolib-ioc-core:test）"
            )
    }

    /**
     * 定位 core 模块根：测试工作目录因执行方式而异（模块目录 / 仓库根），
     * 两个候选都找不到就明确报错，而不是静默跳过——静默跳过等于检查失效。
     */
    private fun locateCoreModule(): Path {
        val candidates = listOf(
            Paths.get("").toAbsolutePath(),
            Paths.get("").toAbsolutePath().parent,
            Paths.get("").toAbsolutePath().parent?.parent,
        ).filterNotNull()
        candidates.forEach { candidate ->
            val direct = candidate.resolve("src/main/kotlin")
            if (Files.isDirectory(direct)) return candidate
            val nested = candidate.resolve("taboolib-ioc-core/src/main/kotlin")
            if (Files.isDirectory(nested)) return candidate.resolve("taboolib-ioc-core")
        }
        error("无法定位 taboolib-ioc-core 模块目录，当前工作目录=${Paths.get("").toAbsolutePath()}")
    }

    /** 去掉行注释与块注释，避免把说明文字判成违规代码。 */
    private fun stripComments(source: String): String =
        source
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .lineSequence()
            .joinToString("\n") { line ->
                val marker = line.indexOf("//")
                // 粗略处理即可：本检查只关心是否出现裸调用，字符串里的 // 极少见
                if (marker >= 0) line.substring(0, marker) else line
            }
}
