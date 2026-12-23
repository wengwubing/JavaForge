# JavaForge

一个**能写代码的安卓文件管理器**：像真正的文件管理器一样浏览、新建、重命名、复制、移动、删除文件，点开 `.java` 就是带行号、语法高亮、语法提示、自动补全 import、代码块折叠的代码编辑器，并且内置 Java 编译与运行——支持项目管理、从 Git 克隆、多文件编译和第三方 jar 依赖。

- 版本：**1.1.0**
- 包名：`com.javforge.app`
- 最低系统：Android 8.0（API 26），目标 API 34（Android 14）
- 语言：纯 Java（无 Kotlin、无 AndroidX、无 NDK），APK 约 8 MB（内置 D8 后体积增加）

## 1.1.0 新增

### 项目（project.json）
- 菜单「新建项目」：生成项目目录，包含 `project.json`、`src/Main.java`（带 Java 8 lambda 的示例）、`libs/`
- `project.json` 字段：`name` 项目名、`main` 主类全名（可留空自动探测）、`source` 源码目录（默认 `src`，没有 `src` 时用 `.`）、`libs` 依赖目录（默认 `libs`）
- 没有 `project.json` 的旧目录自动按「当前文件所在目录 = 项目根」多文件编译，兼容 1.0.0 的用法

### 从 Git 克隆（公开仓库）
- 菜单「从 Git 克隆」：输入 `https://github.com/user/repo.git` 这类地址，克隆默认分支到当前目录
- **纯 Java 实现**（`GitClient.java`，不依赖 git 命令、不引入 JGit）：smart HTTP `info/refs` → `git-upload-pack`（want/done）→ 解析 PACK v2（含 OFS_DELTA / REF_DELTA 与 zlib 解压）→ 按 HEAD commit 的 tree 写出工作区文件
- 仅支持公开仓库（无认证）；跳过子模块（gitlink）与符号链接；失败时清理半成品目录
- 克隆后若仓库没有 `project.json`，自动生成一个（有 `src/` 则 `source=src`，否则 `.`）

### 依赖下载（libs/）
- 菜单「下载依赖到 libs/」：
  - **Maven 坐标**：`group:artifact:version[:classifier]`，从 Maven Central（`repo1.maven.org`）下载对应 jar，例如 `com.google.code.gson:gson:2.10.1`
  - **直链 URL**：下载以 `.jar` 结尾的 http(s) 直链（JitPack / GitHub Release 等）
- 校验下载内容以 `PK` 开头（防止把错误页当 jar 存下来），先写 `.part` 再改名

### 多文件 + 多依赖编译
- 一次编译源码目录下全部 `.java`（递归，自动跳过 `build/out/bin/.git/.gradle/node_modules`，上限 500 个源文件）
- 编译时把 `libs/` 下所有 `.jar` 加入 ECJ 的 classpath（上限 200 个）
- 主类探测顺序：`project.json` 的 `main` → 与当前打开文件同名的类 → 其余类中第一个带 `public static void main(String[])` 的类（类加载失败如缺依赖 jar 会自动跳过并提示）
- 输出面板显示：`✔ 编译通过：N 个源文件 → M 个类 · D8 · Java 1.8 · K 个依赖 jar · 已生成 classes.dex`

### Java 8 + D8（Gradle 同款 dexer）
- 语法级别从 Java 7 提升到 **Java 8**：ECJ 3.15 用 `-source 1.8 -target 1.8` 编译，支持 lambda、方法引用、Stream 等；为此在编译桩里补了 `java.lang.invoke.LambdaMetafactory`（`app/compiler-stubs/`）
- dex 转换改用 **D8**（从 build-tools 28 中取的 `d8.jar`，Java 8 级字节码，自举转成 `assets/compiler/d8.zip`），支持 lambda 脱糖（生成 `-$$Lambda$...` 类），与 Gradle 构建 APK 时用的 dexer 是同一个
- D8 通过编程式反射 API 调用：`D8Command.builder()` → `addProgramFiles/addLibraryFiles/setMinApiLevel(26)/setOutput(DexIndexed)` → `build()` → `D8.run(cmd)`（不是调用带 `System.exit` 的 `D8.main`）
- D8 不可用或失败时自动回退到 dx（`toolchain.zip`），dx 不脱糖 lambda，日志里会注明

### IDE 辅助功能
- **语法提示（实时 + 手动）**：输入停顿 0.65 秒自动检查，问题行加红色底色，顶部提示条显示「✘ N 个语法问题：第 X 行 …」，点提示条看详情并可跳到第一处问题；工具栏「语法检查」把完整列表输出到输出面板。检查项：
  - 括号匹配 `{}` `()` `[]`（多余、不配对、缺少闭合）
  - 字符串 / 字符字面量未闭合、块注释未结束
  - 语句末尾可能缺少分号（启发式，避开跨行语句、方法声明、控制流等，避免误报）
- **补全 import**：工具栏「补全 import」（或点提示条里的「未导入：List, Map…」）。类名索引来自 `java.*` 编译桩 + 项目 `libs/*.jar`；自动找出「用到了但没导入、且索引里能找到」的类名（`new X`、`X.member`、`X var =`、`extends/implements`、`catch`、泛型实参、强转、数组等写法），弹窗勾选后插入到 package 之后 / 已有 import 之后；支持 `java.lang` 免导入、排除本文件声明的类、不重复插入
- **代码块折叠 / 展开**：编辑框左侧行号栏（gutter）用 `▾` 标出可折叠的块（`class` / 方法 / `for` / `while` / `if` / `try` / 任意 `{ }` 跨行块），点 `▾` 折叠成 `… // 已折叠 N 行` 并变成 `▸`，再点展开；工具栏「折叠/展开」按光标所在行折叠、已折叠时再按一次全部展开
  - 支持嵌套折叠（外层折叠时内部块自动隐藏）、多层同时折叠、CRLF 换行文件
  - 折叠展示期间编辑框为只读（输入会被还原并提示），真实代码始终完整保存在模型里：**保存 / 编译 / 退出写的都是完整原文**，展开后与原文逐字节一致
  - 撤销 / 重做在折叠状态下会提示先展开

## 1.0.0 已有功能

### 文件管理器
- 两种存储位置，一键切换：私有目录（`Android/data/com.javforge.app/files/workspace`，免授权，自带 `Hello.java`）/ 内部存储（手机存储全盘，Android 11+ 需给 JavaForge 打开「允许访问所有文件」）
- 浏览、返回上级、显示隐藏文件、新建文件/文件夹、重命名、删除（递归）、属性、复制 / 剪切 / 粘贴（重名询问覆盖、同目录粘贴自动 `名字 (1).java`、禁止粘贴到自身子目录）

### 代码编辑器
- 行号（自动换行时只在逻辑行首显示）、Java 语法高亮、撤销 / 重做 100 步、自动换行开关、未保存标记 `*`、返回提示保存、UTF-8 读写

### 内置编译与运行
- ECJ 编译错误按「文件 + 行号 + 提示」显示在输出面板
- `DexClassLoader` 加载 `classes.dex`，按候选顺序反射调用 `main(String[])`，`System.out/err` 实时泵到输出面板，异常堆栈显示在面板
- 「停止」调用运行线程 `interrupt()`

## 已知限制（如实说明）

- **Gradle 构建系统没有内置到 App 里**：Gradle（含 AGP、Kotlin、AAPT2 等）依赖完整 JDK/Android SDK 工具链，无法在手机整机内嵌运行。这里用 **Gradle 同款 D8** 把「ECJ 编译 → D8 转 dex → 加载运行」做成设备端流程来代替；Gradle 工程本身仍用 Gradle/AGP 在电脑（或 GitHub Actions）上构建
- **Mindustry（像素工厂）模组只能编译校验、不能在 App 内运行**：下载游戏本体的依赖 jar 放进 `libs/` 可以编译通过（检查语法/API 调用），但模组运行需要 Mindustry 游戏环境（`arc`/`mindustry` 的初始化与加载器），App 的 `DexClassLoader` 无法直接运行它
- 依赖下载目前支持 Maven Central 坐标与直链 URL，不支持自定义 Maven 仓库（包括需要认证的私有仓库）和依赖的传递解析（一个坐标只下它自己的 jar）
- Git 克隆仅支持公开仓库的默认分支全量克隆，不支持私有仓库 / 指定分支 / 浅克隆 / 子模块，大仓库受手机内存限制
- 只能运行**纯 Java 程序**（`java.*` 标准库 + `libs/` 里纯 Java 的 jar），不能调用 Android API（Activity、Log 等）；不支持 stdin
- D8 来自 build-tools 28（2018 年，class 文件版本最高约 53），Java 8 语法完整支持；更高版本语法（var/record/text block 等）不支持
- 语法提示与 import 补全是基于文本的轻量启发式（不是完整的 Java 解析器），最终仍以 ECJ 编译结果为准；没有代码补全下拉、搜索替换、多标签页

## 实现原理（为什么设备上能编译）

Android 不能直接执行 JVM 的 `.class` jar，构建时由 `app/build.gradle` 的 `prepareCompilerAssets` 任务准备三个资产到 `assets/compiler/`：

1. `toolchain.zip`：用 SDK 的 `d8` 把 `ecj-3.15.0.jar` + `dx.jar`（build-tools 28）转成设备可加载的 dex（约 1.3 MB）
2. `d8.zip`：把 build-tools 28 的 `d8.jar` 自举转成 dex（约 5.9 MB），运行时用另一个 `DexClassLoader` 加载
3. `core-stubs.jar`：从 `android.jar` 裁剪出 `java.*` 编译桩，并用 ECJ 编译加入 `java.lang.invoke.LambdaMetafactory` 桩（1188 个类，约 0.9 MB）

运行时释放到 `files/runtime/`。编译由纯 Java 的 `CompilerCore.java` 实现（电脑 JVM 也能直接跑），Android 侧的 `JavaCompiler.java` 只负责释放资产和提供 `DexClassLoader`。

## 构建

需要：JDK 17、Gradle 8.5、Android SDK（Platform 34、Build-Tools 34.0.0）。

```bash
export ANDROID_HOME=/path/to/android-sdk
gradle assembleRelease
# 产物：app/build/outputs/apk/release/app-release-unsigned.apk
```

首次构建 `prepareCompilerAssets` 会从 Google 官方地址下载 build-tools_r28.0.2-linux.zip 缓存到 `~/.gradle/caches/javaforge/`（取 dx.jar 与 d8.jar），并从 Maven Central 解析 ECJ。

GitHub Actions（`.github/workflows/android.yml`）在 push 时构建 debug APK、运行核心验证程序 `tools/Verifier.java` 并上传 APK artifact（仓库里不放签名密钥）。

## 自动验证程序（tools/Verifier.java）

在电脑 JVM 上验证全部核心逻辑（对应 1.1.0 的每项功能）：

```bash
# 1) 准备参数文件：编译桩与 d8_28.jar 可从构建产物/缓存里拿到
#    app/build/generated/compilerAssets/compiler/core-stubs.jar
#    ~/.gradle/caches/javaforge/{dx28.jar,d8_28.jar}
javac -encoding UTF-8 -d out \
  app/src/main/java/com/javforge/app/core/{FileUtils,GitClient,CompilerCore,JavaLint,ImportHelper,Folding}.java \
  tools/Verifier.java
java -cp out Verifier \
  --ecj ~/.gradle/caches/modules-2/files-2.1/org.eclipse.jdt/ecj/3.15.0/*/ecj-3.15.0.jar \
  --dx ~/.gradle/caches/javaforge/dx28.jar \
  --d8 ~/.gradle/caches/javaforge/d8_28.jar \
  --stubs app/build/generated/compilerAssets/compiler/core-stubs.jar \
  --work /tmp/jf-verify \
  --repo https://github.com/wengwubing/JavaForge.git
```

覆盖：多文件 + libs 依赖 jar + lambda → D8 → classes.dex；无 D8 回退 dx；编译错误输出；project.json 解析；语法提示（缺分号/字符串未闭合/括号不配对/块注释/不误报）；import 补全与去重；折叠块识别/嵌套/映射/还原；Git 克隆公开仓库。1.1.0 交付前运行结果：**67 项全部 PASS**。

## 源码结构

```
app/src/main/
├── AndroidManifest.xml
├── java/com/javforge/app/
│   ├── MainActivity.java          # 文件管理器 + 新建项目 / Git 克隆 / 下载依赖
│   ├── EditorActivity.java        # 编辑器 + 语法提示 / 补全 import / 折叠 + 编译运行
│   ├── core/
│   │   ├── CompilerCore.java      # 纯 Java 编译内核：ECJ(1.8) + libs classpath + D8/dx + 主类候选
│   │   ├── JavaCompiler.java      # Android 包装：释放 assets、DexClassLoader、调用 CompilerCore
│   │   ├── GitClient.java         # 纯 Java Git 客户端（smart HTTP + PACK/delta + checkout）
│   │   ├── JavaLint.java          # 轻量语法体检
│   │   ├── ImportHelper.java      # 类名索引 + 缺失 import 检测 + 插入
│   │   ├── Folding.java           # 折叠块扫描 + 折叠渲染 + 行号映射
│   │   └── FileUtils.java
│   ├── model/FileEntry.java
│   └── ui/
│       ├── CodeEditText.java      # 行号 + 高亮 + 错误行底色 + gutter 折叠/展开
│       ├── JavaHighlighter.java
│       └── FileAdapter.java
└── res/
app/compiler-stubs/java/lang/invoke/LambdaMetafactory.java   # 编译桩源码（构建时并入 core-stubs.jar）
tools/Verifier.java                # 核心功能自动验证程序
```

## 验证说明

- JDK 17 JVM 上：`tools/Verifier.java` 67 项全部 PASS；`dexdump` 确认 D8 产物含 `-$$Lambda$Main$…` 脱糖类；另把语法检查跑遍全部 app 源码（0 误报）
- 整个工程 `gradle assembleRelease` 编译通过（Java 8 源级）
- APK 已 zipalign + v2/v3 签名，`apksigner verify` 通过
- **ART（手机）上的真机 UI 运行未在本环境执行**（沙箱没有安卓设备）；核心逻辑已由 Verifier 在 JVM 上逐项跑通，界面层（折叠触摸、提示条等）只经过编译检查，首次安装后建议新建项目 → 运行自带 `Main.java` 确认

## License

MIT，见 [LICENSE](LICENSE)。
