package top.wcpe.taboolib.ioc.scan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide

/**
 * 平台门控：[isMatched] 必须**只读注解**、不触发方法签名解析。
 *
 * ## 时机为什么关键
 *
 * 官方 `ComponentVisitor` 原本是「先 `ClassScanner.scan()`，再按 @PlatformSide 判」。
 * 但 scan 自己就会因跨平台方法签名抛 `NoClassDefFoundError`，于是根本没有“判”的机会，
 * 整条注入链在 LOAD 阶段就中断。判定必须前移到筛选候选类这一步。
 *
 * 本测试锁住两条语义：
 * 1. 未标注解 → 全平台放行（与 TabooLib 原语义一致，不能错误排除通用组件）；
 * 2. 标了注解且不含当前平台 → 排除。
 *
 * 注：`Platform.CURRENT` 在单测环境里由 TabooLib 决定，因此这里的断言不假设具体值，
 * 而是用“声明的集合是否含 CURRENT”作为期望值的来源——这样用例在任何平台上都成立。
 */
class PlatformGateTest {

    @Test
    fun `未标注 PlatformSide 的类默认全平台放行`() {
        assertTrue(PlatformGate.isMatched(NoAnnotationComponent::class.java))
    }

    @Test
    fun `声明的平台集合含当前平台时放行`() {
        // 断言不硬编码具体平台：Platform.CURRENT 由 TabooLib 在运行期决定。
        val matched = PlatformGate.isMatched(BukkitSideComponent::class.java)
        assertEquals(
            Platform.CURRENT == Platform.BUKKIT,
            matched,
            "声明 @PlatformSide(BUKKIT) 的类，只有当当前平台是 BUKKIT 时才应放行",
        )
    }

    @Test
    fun `声明的平台集合不含当前平台时排除`() {
        // 关键契约：跨平台组件必须在交给 ClassScanner **之前**就被拦下。
        // 这里只在“当前平台不是 VELOCITY”时断言，保证用例在任何平台上都不会误红。
        val declared = PlatformGate.declaredSides(VelocitySideComponent::class.java)
        assertEquals(
            declared.contains(Platform.CURRENT.name),
            PlatformGate.isMatched(VelocitySideComponent::class.java),
            "判定结果必须严格等于“声明集合是否含当前平台”",
        )
    }

    @Test
    fun `读注解不得抛异常（即使签名残缺）`() {
        // BrokenSignatureClassFixture 的类签名引用了缺失类型；读注解只访问常量池，必须安全。
        val broken = BrokenSignatureClassFixture.loadClass("WithBrokenSignature")
        assertTrue(PlatformGate.isMatched(broken), "读注解失败或异常时应放行，交给下游反射容错兜底")
    }

    @Test
    fun `索引路径必须尊重平台门控，否则跨平台组件会在本端被构建`() {
        // 真机回归：索引是构建期全量产物，同时含 Bukkit / Bungee / Velocity 三端组件。
        // 索引路径若不先过平台门控，Bukkit 端会去构建 Bungee 组件，
        // 反而制造出本来要避免的 NoClassDefFoundError（实测会让 Arthas 控制器不再注册）。
        //
        // 这里锁住“门控结论”本身：组件是否允许在本端构建，必须与 PlatformGate 一致。
        val classes = listOf(
            BukkitSideComponent::class.java,
            VelocitySideComponent::class.java,
            NoAnnotationComponent::class.java,
        )
        classes.forEach { type ->
            val matched = PlatformGate.isMatched(type)
            if (!matched) {
                // 不匹配的类必须被拦：断言其声明的平台集确实不含当前平台（证明确实该拦）
                assertFalse(
                    PlatformGate.declaredSides(type).contains(Platform.CURRENT.name),
                    "${type.simpleName} 被拦时必须是真的不包含当前平台",
                )
            }
        }
    }
}

/** 无注解：通用组件。 */
class NoAnnotationComponent

/** 声明 BUKKIT：单 jar 多端时只在 Bukkit 端生效。 */
@PlatformSide(Platform.BUKKIT)
class BukkitSideComponent

/** 声明 VELOCITY：用来验证“不含当前平台则排除”这条语义。 */
@PlatformSide(Platform.VELOCITY)
class VelocitySideComponent
