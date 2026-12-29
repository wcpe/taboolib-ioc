# 测试指南

## 模块职责

- `taboolib-ioc-test`：对外发布的测试支撑模块。
- `taboolib-ioc-example`：示例插件测试，演示注入、生命周期与全链路启动。
- `test-v1_12` / `test-v1_20`：Bukkit 版本兼容测试。

## 可复用能力

`taboolib-ioc-test` 提供以下入口：

- `IocTestContext`：独立 IoC 测试上下文，不依赖 `BeanContainer` 单例。
- `TabooLibIocTest`：类似 `@SpringBootTest` 的测试注解。
- `TabooLibIocTestContext`：TabooLib 生命周期引导上下文。
- `IocAutowired`：测试字段自动注入标记。

## 启动链路

默认测试流程会模拟以下顺序：

1. `CONST`
2. `INIT`
3. `LOAD`
4. `ENABLE`
5. `ACTIVE`
6. 关闭时执行 `onDisable`
7. `DISABLE`

如果启用 `observable = true`，测试运行时会输出每一步的观测日志，方便排查生命周期顺序。

默认不会触发 PrimitiveLoader 自动下载，测试优先使用 Gradle 缓存中的依赖。若你确实需要对齐原始加载器链路，再显式开启 `enablePrimitiveBootstrap = true`。

## 依赖方式

推荐在测试模块中加入：

```kotlin
dependencies {
    testImplementation(project(":taboolib-ioc-core"))
    testImplementation(project(":taboolib-ioc-api"))
    testImplementation(project(":taboolib-ioc-annotation"))
    testImplementation(project(":taboolib-ioc-test"))
}
```

## 示例

```kotlin
@TabooLibIocTest(
    DemoService::class,
    targetLifeCycle = LifeCycle.ACTIVE,
    invokePostEnable = true,
    observable = true,
    enablePrimitiveBootstrap = false
)
class DemoTest {

    @IocAutowired
    lateinit var service: DemoService
}
```

## 发布说明

正式版使用 Maven 分组 `top.wcpe.taboolib.ioc`，包含以下五个模块。

- `taboolib-ioc`
- `taboolib-ioc-annotation`
- `taboolib-ioc-api`
- `taboolib-ioc-core`
- `taboolib-ioc-test`

示例模块和 `test-v1_12` / `test-v1_20` 仅用于仓库内部验证，不参与发布。

### 发布正式版

1. 在仓库的 Actions Secrets 中配置 `WCPE_MAVEN_USERNAME` 和 `WCPE_MAVEN_PASSWORD`。凭据仅在上传 Maven 时映射为同名 Gradle 工程属性。不要将值写进配置文件、命令行或工作流日志。
2. 在已合入 `main` 且通过测试的提交上推送 `vX.Y.Z` 标签。工作流校验提交归属，去掉标签的 `v` 后将版本传给 Gradle。无需修改仓库中的 `gradle.properties`。
3. [发布工作流](https://github.com/wcpe/taboolib-ioc/actions/workflows/release.yml) 会构建并运行全量测试，先在隔离仓库检查五个模块的坐标、传递依赖和文件摘要，再上传至 [Maven 正式库](https://maven.wcpe.top/repository/maven-releases/top/wcpe/taboolib/ioc/)。回读校验成功后，GitHub Release 复用同一批注解、API 和核心实现 JAR。

涉及发布流程的 PR 使用 `0.0.0` 在临时目录演练五个模块的打包和检查，不使用发布凭据，也不写入正式库或创建 Release。完整构建和真服测试由 Tests 工作流执行。

### 失败后重试

- 只有 GitHub Release 失败时，在该次运行中选择“重新运行失败的作业”，复用已验证的三个附件。
- 如需重新执行整个流程，从 `main` 手动触发并填写已存在的正式标签。工作流逐个比对 POM、Gradle 模块元数据、主 JAR 和源码 JAR。四个文件完全一致的模块会跳过，完全缺失的模块会补发。
- 若同一模块只有部分文件或内容冲突，工作流会中止。先核对正式库和原始构建记录，不要移动标签或覆盖已有版本。
