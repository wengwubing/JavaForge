# JavaForge

一个**能写代码的安卓文件管理器**：像真正的文件管理器一样浏览、新建、重命名、复制、移动、删除文件，点开 `.java` 就是带行号与语法高亮的代码编辑器，并且内置 Java 编译器——写完直接编译、直接运行，输出显示在底部面板。

- 版本：**1.0.0**
- 包名：`com.javforge.app`
- 最低系统：Android 8.0（API 26），目标 API 34（Android 14）
- 语言：纯 Java（无 Kotlin、无 AndroidX、无 NDK），APK 约 2.3 MB

## 功能（第一版）

### 文件管理器
- 两种存储位置，一键切换：
  - **私有目录**：应用专属工作区（`Android/data/com.javforge.app/files/workspace`），免授权，首次启动自带 `Hello.java` 示例
  - **内部存储**：手机存储全盘（`/sdcard`）。Android 11+ 需在系统设置里为 JavaForge 打开「允许访问所有文件」；Android 8–10 走普通存储权限
- 浏览目录、返回上级、显示隐藏文件
- 新建文件（自动补 `.java`）、新建文件夹、重命名、删除（文件夹递归删除）、属性（路径 / 类型 / 大小 / 修改时间）
- 复制 / 剪切 → 进目标目录 → 粘贴；同目录粘贴自动生成 `名字 (1).java`，目标重名时询问是否覆盖，禁止粘贴到自身子目录

### 代码编辑器
- 行号（自动换行时只在逻辑行首显示行号）、Java 语法高亮（注释 / 字符串 / 字符 / 注解 / 关键字 / 数字）
- 撤销 / 重做（最多 100 步）、自动换行开关、未保存标记 `*`、返回时提示保存
- UTF-8 读写

### 内置 Java 编译与运行
- **编译**：Eclipse ECJ 3.15（`-source 1.7 -target 1.7`）把 `.java` 编译成 `.class`，编译错误按「文件 + 行号 + 提示」显示在输出面板
- **转 dex**：dx（build-tools 28）把 `.class` 转成 `classes.dex`
- **运行**：`DexClassLoader` 加载 dex，反射调用 `public static void main(String[] args)`，`System.out` / `System.err` 实时输出到面板，未捕获异常以堆栈形式显示
- **停止**：对运行线程 `interrupt()`（代码若不响应中断需等其自行结束）

### 实现原理（为什么设备上能编译）
Android 不能直接执行 JVM 的 `.class` jar，所以构建时做了两件事（见 `app/build.gradle` 的 `prepareCompilerAssets` 任务）：

1. 用 Android SDK 的 `d8` 把 `ecj.jar` 与 `dx.jar` 转成设备可加载的 `toolchain.zip`（内含 `classes.dex`），放进 `assets/compiler/`；运行时释放到 `files/runtime/`，用 `DexClassLoader` 加载并通过反射调用 ECJ 与 dx
2. 从 `android.jar` 裁剪出只含 `java.*` 的编译桩 `core-stubs.jar`（约 0.9 MB），给 ECJ 当 `-bootclasspath` 与 `-classpath`

`d8` 来源在构建时自动从 Google 官方地址下载并缓存；`ecj` 来自 Maven Central。

## 第一版的已知限制

- 语法级别为 **Java 7**（不支持 lambda、方法引用等 Java 8 语法；`invokedynamic` 无法被 dx 转换）
- 一次只编译当前打开的**单个** `.java` 文件，不会连带编译同目录其他文件
- 只能运行**纯 Java 程序**（`java.*` 标准库），不能调用 Android API（Activity、Log 等），也不支持第三方 jar 依赖
- 不支持 stdin 输入（`Scanner(System.in)` 读不到内容）
- 没有代码补全、多标签页、搜索替换（计划放到后续版本）

## 构建

需要：JDK 17、Gradle 8.5、Android SDK（Platform 34、Build-Tools 34.0.0）。

```bash
# 设置 SDK 路径（或写进 local.properties：sdk.dir=/path/to/android-sdk）
export ANDROID_HOME=/path/to/android-sdk
gradle assembleRelease
# 产物：app/build/outputs/apk/release/app-release-unsigned.apk
```

GitHub Actions（`.github/workflows/android.yml`）会在每次 push 时自动构建 debug APK 并上传为 artifact（仓库里不放签名密钥）。

## 源码结构

```
app/src/main/
├── AndroidManifest.xml
├── java/com/javforge/app/
│   ├── MainActivity.java          # 文件管理器主界面
│   ├── EditorActivity.java        # 编辑器 + 编译/运行控制 + 输出面板
│   ├── core/
│   │   ├── JavaCompiler.java      # 反射调用 ECJ/dx，输出 classes.dex 与主类名
│   │   └── FileUtils.java         # 递归复制/删除、UTF-8 读写、大小格式化
│   ├── model/FileEntry.java
│   └── ui/
│       ├── CodeEditText.java      # 行号 + 高亮触发
│       ├── JavaHighlighter.java   # 正则语法高亮
│       └── FileAdapter.java
└── res/                           # 布局、菜单、主题、矢量图标
```

## 验证说明

- 在 JDK 17 + JVM 上验证了完整链路：ECJ 反射调用编译（成功 / 报错两种样例）→ dx 反射调用转 dex → `dexdump` 确认 `classes.dex` 合法，且设备端 `DexClassLoader` 加载工具链的反射签名与 JVM 测试一致
- APK 已做 zipalign + v2/v3 签名，`apksigner verify` 通过
- ART（手机）上的真机运行未在本环境执行，首次安装后建议先打开自带的 `Hello.java` 点「运行」确认

## License

MIT，见 [LICENSE](LICENSE)。
