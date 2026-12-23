# JavaForge

一个**能写代码的安卓文件管理器**：像文件管理器一样浏览/新建/复制/移动/删除文件，点开 `.java` 就是带行号、语法高亮、语法提示、补全 import、代码块折叠的编辑器，并内置 Java 编译与运行。

- 版本：**1.2.0**（versionCode 3）
- 包名：`com.javforge.app`，最低 Android 8.0（API 26），目标 API 34
- 纯 Java（无 Kotlin/AndroidX/NDK），内置 ECJ 3.15（Java 8 语法）+ D8（Gradle 同款 dexer，失败回退 dx）

> 完整版详细说明（1.0.0 ~ 1.2.0 全部功能、限制与验证记录）见源码包里的 `README.md`。

## 1.2.0 新增：Gradle 兼容编译

App 端**识别 Gradle 工程并按 build.gradle 配置**下载 Maven 依赖，再用内置 ECJ(Java 8)+D8 编译运行。**不下载也不运行 Gradle 发行包 / gradlew**（Android 10+ 禁止执行 App 数据目录的二进制，且没有 JDK），不支持 `com.android.application` / `com.android.library`（AGP）打 APK。

- 识别 `build.gradle(.kts)` / `settings.gradle(.kts)` / `gradlew` / `gradle/wrapper/gradle-wrapper.properties`，状态栏显示 `Gradle 8.5` 等 wrapper 版本
- 解析 `settings.gradle` 的 `rootProject.name` 与 `include ':app', ':core'`，多模块源码合并编译（`implementation project(':core')`）
- 插件：`java` / `java-library` / `application`；`sourceSets { main { java { srcDirs = [...] } } }`（排除 `src/test`）；`mainClassName` / `mainClass`
- 仓库：`mavenCentral()`、`google()`、`jcenter()`（回退 Central）、`maven { url '...' }`，自动去重
- 依赖：`implementation` / `api` / `compileOnly` / `runtimeOnly` / `compile` / `runtime`，字符串与 map 写法；`gradle.properties`、根 `ext {}`、`def` 变量用 `${var}` 展开；忽略注释里的依赖、动态版本、`@aar`
- 从仓库下载 jar 到项目 `libs/`（`.part` 临时文件 + `PK` 魔数校验），读取 POM 做基础传递依赖解析（parent、dependencyManagement、properties，跳过 test/provided/optional/classifier，上限 6 层/150 个 jar）
- 下载失败会列出明确清单并终止构建；编译与运行流程和普通项目一致
- 修复 `AndroidManifest.xml` 缺少 `INTERNET` / `ACCESS_NETWORK_STATE` 权限（1.1.0 遗漏）

## 1.1.0 已有功能

- 项目管理：`project.json`（name/main/source/libs）、「新建项目」、「从 Git 克隆」公开仓库（纯 Java GitClient，PACK v2 + OFS/REF delta）
- 依赖下载到 `libs/`：Maven 坐标或直链 URL
- 多文件 + 多依赖编译：一次编译全部 `.java`，`libs/*.jar` 全部加入 classpath；主类顺序：`project.json main` → 当前文件同名类 → 其余
- Java 8 + D8：ECJ `-source 1.8 -target 1.8`，D8 编程式反射调用（`D8Command.builder()` + `D8.run`），支持 lambda 脱糖；D8 失败回退 dx
- IDE：实时语法提示（括号/字符串/块注释/缺分号启发式）、补全 import（索引 `java.*` 桩 + `libs/*.jar`）、代码块折叠/展开（class/方法/for/while/if/try 等，支持嵌套，保存/编译始终写完整原文）

## 1.0.0 已有功能

文件管理器（私有目录 / 内部存储全盘，需「所有文件访问」权限）、编辑器（行号/高亮/撤销重做 100 步/换行开关/未保存提示）、内置编译运行（`DexClassLoader` + 反射调用 `main`，输出面板实时显示，可中断）。

## 已知限制

- Gradle 兼容模式只做文本级解析，不执行 Groovy/Kotlin 脚本逻辑；不支持 AGP、classifier、exclusions、BOM `platform()`、`flatDir`、SNAPSHOT、Kotlin 源码
- Mindustry（像素工厂）模组只能用游戏本体 jar 做编译校验，App 内无法运行依赖游戏环境的模组
- 只能运行纯 Java 程序（`java.*` + 纯 Java jar），不能调用 Android API；不支持 stdin
- 语法提示与 import 补全是轻量启发式，最终以 ECJ 编译结果为准

## 构建

需要 JDK 17、Gradle 8.5、Android SDK（Platform 34、Build-Tools 34.0.0）。`gradle assembleRelease`；首次会缓存 build-tools_r28 的 dx/d8 到 `~/.gradle/caches/javaforge/`。GitHub Actions（`.github/workflows/android.yml`）构建 debug APK 并运行 `tools/Verifier.java`。

## 自动验证（tools/Verifier.java）

在电脑 JVM 上验证核心逻辑（`FileUtils,GitClient,CompilerCore,GradleSupport,JavaLint,ImportHelper,Folding` + `Verifier`）。1.2.0 交付前运行结果：**101 项全部 PASS**（含 Gradle 兼容编译：wrapper 版本、多模块 include、`${gsonVersion}` 展开、注释依赖忽略、gson/commons-text 下载、POM 传递解析 commons-lang3、多模块+Maven 依赖编译出 classes.dex、sourceSets 自定义目录排除 src/test、Android 插件拒绝、缺失依赖报错；另含多文件编译/D8/dx 回退/语法提示/import 补全/折叠/Git 克隆）。需联网访问 Maven Central 与 GitHub。

## 验证说明

- JDK 17 JVM：Verifier 101 项 PASS；`gradle assembleRelease` 编译通过；APK zipalign + v2/v3 签名，`apksigner verify` 通过；`aapt2` 确认 versionName 1.2.0 与 INTERNET 权限
- **真机 ART/UI 未在本环境执行**（无安卓设备）；核心逻辑已由 Verifier 在 JVM 跑通，界面层（Gradle 日志、状态栏标识等）只经过编译检查

## License

MIT，见 [LICENSE](LICENSE)。
