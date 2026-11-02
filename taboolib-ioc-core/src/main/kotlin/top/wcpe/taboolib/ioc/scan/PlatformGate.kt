package top.wcpe.taboolib.ioc.scan

import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide

/**
 * 单 jar 多平台下的“该类型属于当前运行平台吗”门控。
 *
 * ## 为什么必须存在
 *
 * `@PlatformSide` 是这套 IoC 为单 jar 多端设计的核心约束：宿主项目把 Bukkit / Bungee / Velocity 的
 * 组件打进同一个 jar，运行时只能让其中一份生效。
 *
 * 问题在于“判定时机”：
 * - 官方 `ComponentVisitor` 是**先扫描、后判定**，等于先付出代价再决定该不该做；
 * - 而代价可能就是 `NoClassDefFoundError`（`ClassScanner` 一旦解析跨平台签名就炸），
 *   等不到判定那一步。
 *
 * 所以判定必须**前移**到筛选候选类这一步：[isMatched] 只读注解（只访问常量池，
 * **不触发方法签名解析**），因此完全安全。
 *
 * ## 为什么抽成共享对象
 *
 * 同一判定在扫描（[ComponentVisitor]）与注入（`ObjectInjector`）两处都要用。
 * 两处各写一份的历史后果是：`ObjectInjector` 有门控、`ComponentVisitor` 没有，
 * 于是 Bukkit 端扫描阶段先把 Bungee 组件拉进 `ClassScanner` 一路炸掉。
 * 一份实现、两处共用，这类漂移就不会再发生。
 */
internal object PlatformGate {

    /**
     * 未标 `@PlatformSide` 的类默认全平台生效（与 TabooLib 原语义一致）。
     *
     * 读注解失败时**不跳过**：宁可交给下游的反射容错兜底，也不要因一个解析异常
     * 把本来能用的组件静默排除掉（JDK8 解析枚举数组注解会抛 `AnnotationTypeMismatchExceptionProxy`）。
     */
    fun isMatched(clazz: Class<*>): Boolean {
        return try {
            val side = clazz.getAnnotation(PlatformSide::class.java) ?: return true
            side.value.contains(Platform.CURRENT)
        } catch (_: Throwable) {
            true
        }
    }

    /** 类声明的平台集合（未标注返回空）。仅用于日志，不参与判定。 */
    fun declaredSides(clazz: Class<*>): List<String> =
        try {
            clazz.getAnnotation(PlatformSide::class.java)?.value?.map { it.name }.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }

    /** 当前运行平台名；仅用于日志与诊断。 */
    fun currentPlatformName(): String =
        try {
            Platform.CURRENT.name
        } catch (_: Throwable) {
            "UNKNOWN"
        }
}
