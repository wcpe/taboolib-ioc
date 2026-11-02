package top.wcpe.taboolib.ioc.scan

import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider

/**
 * 构造「方法签名引用了当前平台缺失类型」的类，供反射健壮性测试使用。
 *
 * ## 为什么需要这个工具
 *
 * 单 jar 多平台插件的典型故障：Bukkit 端的某个组件类里有一个方法接
 * `net.md_5.bungee.api.CommandSender`，而 Bukkit 服务端根本没有 Bungee 依赖。
 * 这个类**能正常被加载**（JVM 对方法签名是惰性解析），一旦有人对它调
 * `Class.getDeclaredMethods()` / `getDeclaredFields()`，JVM 才会去解析签名并抛
 * `NoClassDefFoundError`。
 *
 * 这种故障无法用普通 Kotlin/Java 源码在测试里表达：编译器要求 MissingType 必须可解析，
 * 测不到运行时缺失。因此改为「编译出两份 class，再删掉被引用那个」—— 得到的就是
 * 真实场景里那个“类在、被它引用的那个类不在”的状态。
 */
internal object BrokenSignatureClassFixture {

    /** 被引用但不保留的类型名；测试类对它做反射就会抛 NoClassDefFoundError。 */
    const val MISSING_TYPE_NAME = "MissingPlatformType"

    private const val SOURCE = """
        import top.wcpe.taboolib.ioc.annotation.Component;

        @Component
        public class WithBrokenSignature {
            public void handle($MISSING_TYPE_NAME p) { }
            public $MISSING_TYPE_NAME produce() { return null; }
        }
    """

    private const val MISSING_SOURCE = "public class $MISSING_TYPE_NAME { }"

    /**
     * 编译出 WithBrokenSignature 与 MissingPlatformType，然后删除后者。
     *
     * @return 只含 WithBrokenSignature.class 的目录；调用方可据此建独立 ClassLoader。
     */
    fun create(): Path {
        val workDir = Files.createTempDirectory("ioc-broken-signature")
        val sourceDir = Files.createDirectories(workDir.resolve("src"))
        val outputDir = Files.createDirectories(workDir.resolve("out"))

        Files.writeString(sourceDir.resolve("WithBrokenSignature.java"), SOURCE.trimIndent())
        Files.writeString(sourceDir.resolve("$MISSING_TYPE_NAME.java"), MISSING_SOURCE)

        val compiler = ToolProvider.getSystemJavaCompiler()
            ?: error("本用例需要 JDK（而非 JRE）才能调用编译器；请在 JDK 下运行测试")
        // @Component 是测试类的必填前置：scan() 先看 isComponent，不加就测不到解析路径。
        val annotationPath = Path.of(
            top.wcpe.taboolib.ioc.annotation.Component::class.java.protectionDomain.codeSource.location.toURI(),
        )
        val exitCode = compiler.run(
            null,
            null,
            null,
            "-cp", annotationPath.toString(),
            "-d", outputDir.toString(),
            sourceDir.resolve("WithBrokenSignature.java").toString(),
            sourceDir.resolve("$MISSING_TYPE_NAME.java").toString(),
        )
        check(exitCode == 0) { "测试用字节码编译失败（javac exit=$exitCode）" }

        // 关键一步：删掉被引用的类型，制造“类在、它引用的类不在”的现场
        check(Files.deleteIfExists(outputDir.resolve("$MISSING_TYPE_NAME.class"))) {
            "未能删除 $MISSING_TYPE_NAME.class，用例失去意义"
        }
        return outputDir
    }

    /** 用独立 ClassLoader 加载那个签名残缺的类（parent 传 null 防止向上委派找到真类）。 */
    fun loadClass(className: String): Class<*> {
        val dir = create()
        // parent 用本测试的 ClassLoader：需要看到 @Component 注解；
        // 但 WithBrokenSignature 只在 dir 里，不会被委派抢先加载。
        val loader = URLClassLoader(arrayOf<URL>(dir.toUri().toURL()), BrokenSignatureClassFixture::class.java.classLoader)
        return loader.loadClass(className)
    }
}
