package com.javforge.app.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 编译内核的纯 Java 实现（不依赖 Android API，可在电脑 JVM 上直接测试）：
 *   1) ECJ（Java 8：-source 1.8 -target 1.8）一次编译项目源码目录下全部 .java
 *      classpath / bootclasspath = java.* 编译桩 + 项目 libs/ 下全部 jar
 *   2) D8（Gradle 同款 dexer）把 .class 转成 classes.dex（支持 lambda 脱糖）；
 *      D8 不可用或失败时回退 dx（仅支持不带 lambda 的 Java 8 字节码）
 * 具体 ClassLoader（设备上是 DexClassLoader，电脑上是 URLClassLoader）由 LoaderProvider 提供。
 */
public final class CompilerCore {

    public static final String PROJECT_FILE = "project.json";
    private static final int MAX_SOURCES = 500;
    private static final Set<String> SKIP_DIRS = new HashSet<String>(Arrays.asList(
            "build", "out", "bin", ".git", ".gradle", ".idea", "node_modules"));

    public interface LoaderProvider {
        ClassLoader toolLoader() throws Exception; // 加载 ECJ 与 dx

        ClassLoader d8Loader() throws Exception;   // 加载 D8（没有就抛异常，会触发 dx 回退）
    }

    public static class Config {
        public String name = "";
        public String main = "";
        public String source = "";
        public String libs = "libs";
    }

    public static class Result {
        public boolean ok;
        public String log = "";
        /** 首选主类名（可能为空，需要用 mainCandidates 逐个探测） */
        public String className = "";
        /** 有序的主类候选：project.json 的 main → 当前文件同名类 → 其余类 */
        public List<String> mainCandidates = new ArrayList<String>();
        public List<String> classNames = new ArrayList<String>();
        public File dexDir;
        public File optDir;
        public int classCount;
        public int sourceCount;
        public int libCount;
        public String dexTool = "";
        public String javaLevel = "1.8";
        public String projectName = "";
        public String projectRoot = "";
    }

    private CompilerCore() {
    }

    // ------------------------- 项目配置 -------------------------

    private static final Pattern PAIR = Pattern.compile("\"(name|main|source|libs)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    /** 解析 project.json 的顶层字符串字段；文件不存在/损坏时返回 null */
    public static Config parseConfig(String json) {
        if (json == null) {
            return null;
        }
        Config cfg = null;
        try {
            Matcher m = PAIR.matcher(json);
            while (m.find()) {
                if (cfg == null) {
                    cfg = new Config();
                }
                String k = m.group(1);
                String v = unescapeJson(m.group(2));
                if ("name".equals(k)) {
                    cfg.name = v;
                } else if ("main".equals(k)) {
                    cfg.main = v;
                } else if ("source".equals(k)) {
                    cfg.source = v;
                } else if ("libs".equals(k)) {
                    cfg.libs = v;
                }
            }
        } catch (Exception e) {
            return null;
        }
        if (cfg == null) {
            return new Config(); // 文件存在但没有已知字段（例如 {}）
        }
        return cfg;
    }

    private static String unescapeJson(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 'n':
                        sb.append('\n');
                        break;
                    case 't':
                        sb.append('\t');
                        break;
                    case 'r':
                        sb.append('\r');
                        break;
                    case 'b':
                        sb.append('\b');
                        break;
                    case 'f':
                        sb.append('\f');
                        break;
                    default:
                        sb.append(n);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static Config readConfig(File projectRoot) {
        Config cfg = null;
        File f = new File(projectRoot, PROJECT_FILE);
        if (f.isFile()) {
            try {
                cfg = parseConfig(FileUtils.readText(f));
            } catch (IOException ignored) {
            }
        }
        if (cfg == null) {
            cfg = new Config();
        }
        cfg.name = cfg.name == null ? "" : cfg.name.trim();
        cfg.main = cfg.main == null ? "" : cfg.main.trim();
        cfg.source = cfg.source == null ? "" : cfg.source.trim();
        cfg.libs = cfg.libs == null ? "" : cfg.libs.trim();
        if (cfg.name.isEmpty()) {
            cfg.name = projectRoot.getName();
        }
        if (cfg.source.isEmpty()) {
            cfg.source = new File(projectRoot, "src").isDirectory() ? "src" : ".";
        }
        if (cfg.libs.isEmpty()) {
            cfg.libs = "libs";
        }
        return cfg;
    }

    /** 从某个文件/目录向上找最近的含 project.json 的目录，找不到返回 null */
    public static File findProjectRoot(File start) {
        File dir = start != null && start.isFile() ? start.getParentFile() : start;
        int depth = 0;
        while (dir != null && depth < 8) {
            if (new File(dir, PROJECT_FILE).isFile()) {
                return dir;
            }
            dir = dir.getParentFile();
            depth++;
        }
        return null;
    }

    // ------------------------- 构建入口 -------------------------

    /**
     * @param projectRoot 项目根目录（没有 project.json 时传源文件所在目录，即兼容旧的“单目录多文件”）
     * @param currentFile 当前打开的文件（用于决定首选主类，可为 null）
     * @param stubsJar    java.* 编译桩 jar
     * @param buildBase   构建中间产物目录（每次构建会清空重建）
     */
    public static Result buildProject(File projectRoot, File currentFile, File stubsJar, File buildBase,
                                      LoaderProvider loaders) {
        return buildInternal(projectRoot, currentFile, stubsJar, buildBase, loaders, null, null, null);
    }

    /**
     * Gradle 兼容编译：源码目录与主类由 GradleSupport 解析 build.gradle 得到，
     * 其余流程（ECJ Java 8 编译 + D8/dx 转 dex + 主类候选）与普通项目完全一致。
     */
    public static Result buildGradleProject(File projectRoot, File currentFile, File stubsJar, File buildBase,
                                            LoaderProvider loaders, List<File> sourceRoots, String mainClass,
                                            String projectName) {
        return buildInternal(projectRoot, currentFile, stubsJar, buildBase, loaders, sourceRoots, mainClass, projectName);
    }

    private static Result buildInternal(File projectRoot, File currentFile, File stubsJar, File buildBase,
                                        LoaderProvider loaders, List<File> gradleSourceRoots, String gradleMainClass,
                                        String gradleProjectName) {
        Result r = new Result();
        r.projectRoot = projectRoot == null ? "" : projectRoot.getAbsolutePath();
        if (stubsJar == null || !stubsJar.isFile()) {
            r.log = "编译桩 core-stubs.jar 不存在";
            return r;
        }
        if (projectRoot == null || !projectRoot.isDirectory()) {
            r.log = "项目目录不存在";
            return r;
        }
        if (buildBase == null) {
            r.log = "构建目录为空";
            return r;
        }

        Config cfg = readConfig(projectRoot);
        r.projectName = cfg.name;
        String mainFromCfg = cfg.main;

        File sourceRoot = resolveInside(projectRoot, cfg.source);
        if (sourceRoot == null || !sourceRoot.isDirectory()) {
            sourceRoot = projectRoot;
        }
        File libsRoot = resolveInside(projectRoot, cfg.libs);
        if (libsRoot == null) {
            libsRoot = new File(projectRoot, "libs");
        }

        // ---- 收集源文件与依赖 jar ----
        List<File> sources = new ArrayList<File>();
        if (gradleSourceRoots != null) {
            r.projectName = gradleProjectName == null || gradleProjectName.isEmpty() ? projectRoot.getName() : gradleProjectName;
            mainFromCfg = gradleMainClass == null ? "" : gradleMainClass;
            Set<String> seen = new HashSet<String>();
            for (File root : gradleSourceRoots) {
                List<File> tmp = new ArrayList<File>();
                collectFiles(root, ".java", tmp, MAX_SOURCES);
                for (File f : tmp) {
                    String key;
                    try {
                        key = f.getCanonicalPath();
                    } catch (IOException e) {
                        key = f.getAbsolutePath();
                    }
                    if (seen.add(key) && sources.size() < MAX_SOURCES) {
                        sources.add(f);
                    }
                }
            }
        } else {
            collectFiles(sourceRoot, ".java", sources, MAX_SOURCES);
        }
        if (sources.isEmpty()) {
            r.ok = false;
            r.log = gradleSourceRoots != null
                    ? "没有找到 .java 源文件（Gradle 模块源码目录均为空）"
                    : "没有找到 .java 源文件（源码目录：" + sourceRoot.getAbsolutePath() + "）";
            return r;
        }
        List<File> libs = new ArrayList<File>();
        if (libsRoot.isDirectory()) {
            collectFiles(libsRoot, ".jar", libs, 200);
        } else {
            File fallbackLibs = new File(projectRoot, "libs");
            if (!fallbackLibs.equals(libsRoot) && fallbackLibs.isDirectory()) {
                collectFiles(fallbackLibs, ".jar", libs, 200);
            }
        }
        r.sourceCount = sources.size();
        r.libCount = libs.size();

        FileUtils.deleteRecursive(buildBase);
        File classesDir = new File(buildBase, "classes");
        File dexDir = new File(buildBase, "dex");
        File optDir = new File(buildBase, "opt");
        classesDir.mkdirs();
        dexDir.mkdirs();
        optDir.mkdirs();

        // ---- 第 1 步：ECJ 把全部 .java 一起编译（Java 8）----
        StringBuilder cp = new StringBuilder(stubsJar.getAbsolutePath());
        for (File jar : libs) {
            cp.append(File.pathSeparator).append(jar.getAbsolutePath());
        }

        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        boolean compileOk;
        try {
            ClassLoader loader = loaders.toolLoader();
            List<String> argList = new ArrayList<String>();
            argList.addAll(Arrays.asList(
                    "-source", "1.8", "-target", "1.8",
                    "-encoding", "UTF-8",
                    "-nowarn", "-proc:none",
                    "-bootclasspath", stubsJar.getAbsolutePath(),
                    "-classpath", cp.toString(),
                    "-d", classesDir.getAbsolutePath()));
            for (File s : sources) {
                argList.add(s.getAbsolutePath());
            }
            String[] ecjArgs = argList.toArray(new String[0]);

            Class<?> mainCls = loader.loadClass("org.eclipse.jdt.internal.compiler.batch.Main");
            Class<?> progressCls = loader.loadClass("org.eclipse.jdt.core.compiler.CompilationProgress");
            Constructor<?> ctor = mainCls.getConstructor(
                    PrintWriter.class, PrintWriter.class, boolean.class, java.util.Map.class, progressCls);
            Object ecj = ctor.newInstance(pw, pw, Boolean.FALSE, null, null);
            Method compile = mainCls.getMethod("compile", String[].class);
            Object ret = compile.invoke(ecj, (Object) ecjArgs);
            compileOk = Boolean.TRUE.equals(ret);
        } catch (Throwable t) {
            compileOk = false;
            sw.write("\n编译器内部错误：" + describe(t));
        }
        pw.flush();
        r.log = sw.toString().trim();
        if (!compileOk) {
            r.ok = false;
            if (r.log.isEmpty()) {
                r.log = "编译失败（编译器未给出错误信息）";
            }
            return r;
        }

        r.classCount = countClasses(classesDir);
        if (r.classCount == 0) {
            r.ok = false;
            r.log = "编译结束但未生成 .class 文件";
            return r;
        }
        collectClassNames(classesDir, "", r.classNames);
        Collections.sort(r.classNames);
        buildMainCandidates(r, mainFromCfg, currentFile);

        // ---- 第 2 步：D8（首选）或 dx（回退）转 dex ----
        File outDex = new File(dexDir, "classes.dex");
        StringBuilder dexLog = new StringBuilder();
        boolean dexOk = false;
        String usedTool = "";

        // 2a) D8：把 classes 打成 jar 作为输入
        File classesJar = new File(buildBase, "classes.jar");
        try {
            zipDirectory(classesDir, classesJar);
            String d8Log = captureRun(new CapturedRun() {
                @Override
                public void run() throws Exception {
                    runD8(loaders.d8Loader(), classesJar, stubsJar, dexDir);
                }
            });
            if (outDex.isFile() && outDex.length() > 0) {
                dexOk = true;
                usedTool = "D8";
                if (!d8Log.isEmpty()) {
                    dexLog.append(d8Log);
                }
            } else {
                dexLog.append(d8Log).append("\nD8 未产出 classes.dex");
            }
        } catch (Throwable t) {
            dexLog.append("D8 失败：").append(describe(unwrap(t)));
        }

        // 2b) 回退 dx（先清理 D8 可能留下的半成品）
        if (!dexOk) {
            FileUtils.deleteRecursive(dexDir);
            dexDir.mkdirs();
            final File fDexDir = dexDir;
            StringBuilder dxLog = new StringBuilder();
            try {
                String log2 = captureRun(new CapturedRun() {
                    @Override
                    public void run() throws Exception {
                        runDx(loaders.toolLoader(), classesDir, outDex);
                    }
                });
                if (outDex.isFile() && outDex.length() > 0) {
                    dexOk = true;
                    usedTool = "dx";
                    dxLog.append(log2);
                } else {
                    dxLog.append(log2);
                }
            } catch (Throwable t) {
                dxLog.append("dx 失败：").append(describe(unwrap(t)));
            }
            if (dexOk) {
                dexLog.insert(0, "D8 不可用，已回退到 dx（不脱糖 lambda，仅建议用于不含 lambda 的代码）\n");
            } else {
                r.ok = false;
                StringBuilder sb = new StringBuilder(r.log);
                if (dexLog.length() > 0) {
                    sb.append("\n").append(dexLog.toString().trim());
                }
                if (dxLog.length() > 0) {
                    sb.append("\n").append(dxLog.toString().trim());
                }
                sb.append("\nDEX 转换失败（D8 与 dx 均不可用）");
                r.log = sb.toString().trim();
                return r;
            }
        }

        String dlog = dexLog.toString().trim();
        if (!dlog.isEmpty()) {
            r.log = r.log.isEmpty() ? dlog : r.log + "\n" + dlog;
        }
        r.ok = true;
        r.dexDir = dexDir;
        r.optDir = optDir;
        r.dexTool = usedTool;
        r.className = r.mainCandidates.isEmpty() ? "" : r.mainCandidates.get(0);
        return r;
    }

    private interface CapturedRun {
        void run() throws Exception;
    }

    /** 在捕获 System.out/err 的情况下执行一段可能抛异常的逻辑，返回捕获到的日志 */
    private static String captureRun(CapturedRun run) throws Exception {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream oldOut = System.out;
        PrintStream oldErr = System.err;
        Throwable error = null;
        try {
            PrintStream cap = new PrintStream(buf, true, "UTF-8");
            System.setOut(cap);
            System.setErr(cap);
            run.run();
        } catch (Throwable t) {
            error = t;
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
        }
        String log = "";
        try {
            log = buf.toString("UTF-8").trim();
        } catch (IOException ignored) {
        }
        if (error != null) {
            String prefix = log.isEmpty() ? "" : log + "\n";
            throw new Exception(prefix + describe(unwrap(error)));
        }
        return log;
    }

    // ------------------------- D8（反射，设备/电脑通用） -------------------------

    private static void runD8(ClassLoader loader, File classesJar, File stubs, File dexDir) throws Exception {
        Class<?> pathCls = Class.forName("java.nio.file.Path");
        Class<?> pathsCls = Class.forName("java.nio.file.Paths");
        Method pathsGet = pathsCls.getMethod("get", String.class, String[].class);
        Object pProgram = pathsGet.invoke(null, classesJar.getAbsolutePath(), new String[0]);
        Object pLib = pathsGet.invoke(null, stubs.getAbsolutePath(), new String[0]);
        Object pOut = pathsGet.invoke(null, dexDir.getAbsolutePath(), new String[0]);

        Class<?> d8CommandCls = loader.loadClass("com.android.tools.r8.D8Command");
        Object builder = d8CommandCls.getMethod("builder").invoke(null);
        Class<?> builderCls = builder.getClass();

        Method addProgram = builderCls.getMethod("addProgramFiles", Collection.class);
        addProgram.invoke(builder, Collections.singletonList(pProgram));
        Method addLib = builderCls.getMethod("addLibraryFiles", Collection.class);
        addLib.invoke(builder, Collections.singletonList(pLib));
        Method setMinApi = builderCls.getMethod("setMinApiLevel", int.class);
        setMinApi.invoke(builder, 26);
        Class<?> outputModeCls = loader.loadClass("com.android.tools.r8.OutputMode");
        Object dexIndexed = Enum.valueOf((Class) outputModeCls, "DexIndexed");
        Method setOutput = builderCls.getMethod("setOutput", pathCls, outputModeCls);
        setOutput.invoke(builder, pOut, dexIndexed);

        Object command = builderCls.getMethod("build").invoke(builder);
        Class<?> d8Cls = loader.loadClass("com.android.tools.r8.D8");
        Method run = d8Cls.getMethod("run", d8CommandCls);
        run.invoke(null, command);
    }

    // ------------------------- dx（回退，反射） -------------------------

    private static void runDx(ClassLoader loader, File classesDir, File outDex) throws Exception {
        Class<?> mainCls = loader.loadClass("com.android.dx.command.dexer.Main");
        Class<?> argsCls = loader.loadClass("com.android.dx.command.dexer.Main$Arguments");
        Object dxArgs = argsCls.getConstructor().newInstance();
        Method parse = argsCls.getDeclaredMethod("parse", String[].class);
        parse.setAccessible(true);
        parse.invoke(dxArgs, (Object) new String[]{
                "--min-sdk-version=26",
                "--output=" + outDex.getAbsolutePath(),
                classesDir.getAbsolutePath()
        });
        Method run = mainCls.getMethod("run", argsCls);
        Object res = run.invoke(null, dxArgs);
        int code = res instanceof Integer ? ((Integer) res).intValue() : -1;
        if (code != 0) {
            throw new IOException("dx 返回 " + code);
        }
    }

    // ------------------------- 辅助 -------------------------

    private static File resolveInside(File root, String rel) {
        try {
            File f = new File(root, rel);
            String rc = root.getCanonicalPath();
            String fc = f.getCanonicalPath();
            if (fc.equals(rc) || fc.startsWith(rc + File.separator)) {
                return f;
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static void collectFiles(File dir, String suffix, List<File> out, int limit) {
        if (dir == null || !dir.isDirectory() || out.size() >= limit) {
            return;
        }
        File[] list = dir.listFiles();
        if (list == null) {
            return;
        }
        Arrays.sort(list);
        for (File f : list) {
            if (out.size() >= limit) {
                return;
            }
            if (f.isDirectory()) {
                if (SKIP_DIRS.contains(f.getName())) {
                    continue;
                }
                collectFiles(f, suffix, out, limit);
            } else if (f.getName().toLowerCase().endsWith(suffix)) {
                out.add(f);
            }
        }
    }

    private static void buildMainCandidates(Result r, String mainFromCfg, File currentFile) {
        List<String> ordered = new ArrayList<String>();
        if (mainFromCfg != null && !mainFromCfg.isEmpty() && r.classNames.contains(mainFromCfg)) {
            ordered.add(mainFromCfg);
        }
        if (currentFile != null) {
            String base = currentFile.getName();
            if (base.endsWith(".java")) {
                base = base.substring(0, base.length() - 5);
            }
            for (String cn : r.classNames) {
                if (ordered.contains(cn)) {
                    continue;
                }
                int dot = cn.lastIndexOf('.');
                String simple = dot >= 0 ? cn.substring(dot + 1) : cn;
                if (simple.equals(base)) {
                    ordered.add(cn);
                }
            }
        }
        for (String cn : r.classNames) {
            if (!ordered.contains(cn)) {
                ordered.add(cn);
            }
        }
        r.mainCandidates = ordered;
    }

    private static void zipDirectory(File srcDir, File zipFile) throws IOException {
        if (zipFile.exists()) {
            zipFile.delete();
        }
        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile));
        try {
            addZipEntries(srcDir, srcDir, zos);
        } finally {
            zos.close();
        }
    }

    private static void addZipEntries(File root, File dir, ZipOutputStream zos) throws IOException {
        File[] list = dir.listFiles();
        if (list == null) {
            return;
        }
        Arrays.sort(list);
        for (File f : list) {
            if (f.isDirectory()) {
                addZipEntries(root, f, zos);
            } else {
                String rel = root.toURI().relativize(f.toURI()).getPath();
                zos.putNextEntry(new ZipEntry(rel));
                InputStream in = new FileInputStream(f);
                try {
                    FileUtils.copyStream(in, zos);
                } finally {
                    in.close();
                }
                zos.closeEntry();
            }
        }
    }

    private static void collectClassNames(File dir, String pkg, List<String> out) {
        File[] list = dir.listFiles();
        if (list == null) {
            return;
        }
        for (File f : list) {
            if (f.isDirectory()) {
                collectClassNames(f, pkg.isEmpty() ? f.getName() : pkg + "." + f.getName(), out);
            } else if (f.getName().endsWith(".class")) {
                String cn = f.getName().substring(0, f.getName().length() - 6);
                out.add(pkg.isEmpty() ? cn : pkg + "." + cn);
            }
        }
    }

    public static String describe(Throwable t) {
        Throwable c = unwrap(t);
        String msg = c.getMessage();
        return c.getClass().getName() + (msg == null ? "" : ": " + msg);
    }

    public static Throwable unwrap(Throwable t) {
        Throwable c = t;
        int guard = 0;
        while (c instanceof InvocationTargetException && c.getCause() != null && guard++ < 8) {
            c = c.getCause();
        }
        return c;
    }

    public static int countClasses(File dir) {
        int count = 0;
        File[] list = dir.listFiles();
        if (list == null) {
            return 0;
        }
        for (File f : list) {
            if (f.isDirectory()) {
                count += countClasses(f);
            } else if (f.getName().endsWith(".class")) {
                count++;
            }
        }
        return count;
    }
}
