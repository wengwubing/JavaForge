package com.javforge.app.core;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Gradle 兼容编译支持（纯 Java，不依赖 Android API，可在电脑 JVM 上测试）：
 *   - 读取 gradle/wrapper/gradle-wrapper.properties 里的 Gradle 版本（仅用于显示，不下载 Gradle 本体）
 *   - 解析 settings.gradle(.kts) 的 include 多模块、build.gradle(.kts) 的 java / java-library / application
 *     插件、sourceSets 源码目录、mainClass、repositories 与 implementation/api/compileOnly/runtimeOnly 依赖
 *   - 从 Maven Central（或 build.gradle 里声明的 maven 仓库）下载依赖 jar 到项目 libs/，
 *     并解析 POM 做基本的传递依赖解析（compile/runtime scope、parent、dependencyManagement、properties）
 *   - 真正的编译由 CompilerCore 用 ECJ（Java 8）+ D8 完成
 *
 * 不支持：Android 插件（com.android.application / com.android.library）与 AGP、Kotlin DSL 的任意脚本逻辑、
 *        动态版本（+ / latest.release / SNAPSHOT 仓库）、classifier 依赖、exclusions、Groovy 代码块计算。
 */
public final class GradleSupport {

    public interface Progress {
        void onProgress(String message);
    }

    public static final String MAVEN_CENTRAL = "https://repo1.maven.org/maven2";
    public static final String GOOGLE_MAVEN = "https://dl.google.com/dl/android/maven2";
    private static final String USER_AGENT = "JavaForge/1.2.0";
    private static final int MAX_DEPTH = 6;
    private static final int MAX_JARS = 150;
    private static final int MAX_POM_DEPTH = 4;

    private GradleSupport() {
    }

    // ======================= 数据结构 =======================

    public static final class Dependency {
        public final String group;
        public final String name;
        public final String version;
        public final String configuration;

        public Dependency(String group, String name, String version, String configuration) {
            this.group = group;
            this.name = name;
            this.version = version;
            this.configuration = configuration;
        }

        public String coord() {
            return group + ":" + name + ":" + version;
        }
    }

    public static final class Module {
        public String name = ":"; // Gradle 模块名，例如 ":"、":app"、":core"
        public File dir;
        public boolean javaPlugin;
        public boolean applicationPlugin;
        public boolean androidPlugin;
        public String mainClass = "";
        public final List<File> sourceDirs = new ArrayList<File>();
        public final List<Dependency> deps = new ArrayList<Dependency>();
        public final List<String> projectDeps = new ArrayList<String>();

        public boolean hasJavaFiles() {
            for (File d : sourceDirs) {
                if (containsJava(d)) {
                    return true;
                }
            }
            return false;
        }
    }

    public static final class Project {
        public File root;
        public boolean isGradle;
        public String wrapperVersion = "";
        public String wrapperUrl = "";
        public String projectName = "";
        public String mainClass = "";
        public boolean androidOnly;
        public final List<Module> modules = new ArrayList<Module>();
        public final List<Module> buildable = new ArrayList<Module>();
        public final List<File> sourceDirs = new ArrayList<File>();
        public final List<String> repositories = new ArrayList<String>();
        public final List<String> notes = new ArrayList<String>();
        public final List<String> resolveErrors = new ArrayList<String>();

        public boolean hasJavaSource() {
            return !sourceDirs.isEmpty();
        }
    }

    // ======================= 对外入口 =======================

    public static boolean isGradleProject(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return false;
        }
        return new File(dir, "build.gradle").isFile()
                || new File(dir, "build.gradle.kts").isFile()
                || new File(dir, "settings.gradle").isFile()
                || new File(dir, "settings.gradle.kts").isFile()
                || new File(dir, "gradlew").isFile()
                || new File(dir, "gradle/wrapper/gradle-wrapper.properties").isFile();
    }

    /** 给编辑器状态栏用的简短标识：Gradle 8.5 / Gradle 项目；不是 Gradle 工程返回 null */
    public static String quickLabel(File dir) {
        if (!isGradleProject(dir)) {
            return null;
        }
        String v = "";
        File props = new File(dir, "gradle/wrapper/gradle-wrapper.properties");
        if (props.isFile()) {
            try {
                v = parseWrapperVersion(FileUtils.readText(props));
            } catch (IOException ignored) {
            }
        }
        return v.isEmpty() ? "Gradle 项目" : "Gradle " + v;
    }

    public static String parseWrapperVersion(String propertiesText) {
        if (propertiesText == null) {
            return "";
        }
        String url = "";
        for (String line : propertiesText.split("\r?\n")) {
            String t = line.trim();
            if (t.startsWith("#") || t.startsWith("!")) {
                continue;
            }
            int eq = t.indexOf('=');
            if (eq > 0 && t.substring(0, eq).trim().equals("distributionUrl")) {
                url = t.substring(eq + 1).trim().replace("\\:", ":");
                break;
            }
        }
        if (url.isEmpty()) {
            return "";
        }
        Matcher m = Pattern.compile("gradle-([0-9][0-9A-Za-z._-]*?)-(?:bin|all)\\.zip").matcher(url);
        if (m.find()) {
            return m.group(1);
        }
        m = Pattern.compile("gradle-([0-9][0-9A-Za-z._-]*)").matcher(url);
        if (m.find()) {
            return m.group(1);
        }
        return "";
    }

    /** 解析 Gradle 工程：wrapper 版本、模块、源码目录、依赖、仓库、mainClass */
    public static Project parse(File projectRoot, Progress cb) {
        Project pr = new Project();
        pr.root = projectRoot;
        pr.isGradle = isGradleProject(projectRoot);
        if (!pr.isGradle) {
            return pr;
        }

        // 1) wrapper 版本
        File wprops = new File(projectRoot, "gradle/wrapper/gradle-wrapper.properties");
        if (wprops.isFile()) {
            try {
                String text = FileUtils.readText(wprops);
                pr.wrapperVersion = parseWrapperVersion(text);
                pr.wrapperUrl = findDistributionUrl(text);
            } catch (IOException ignored) {
            }
        }
        if (!pr.wrapperVersion.isEmpty()) {
            progress(cb, "Gradle wrapper 版本：" + pr.wrapperVersion
                    + "（兼容模式：不下载 Gradle 发行包，按 build.gradle 配置用内置 ECJ + D8 编译）");
        } else {
            progress(cb, "未在 gradle-wrapper.properties 中找到版本号，按普通 Gradle 工程解析");
        }

        // 2) settings.gradle(.kts)：项目名与 include 模块
        String settingsText = readFirst(projectRoot, "settings.gradle", "settings.gradle.kts");
        String settingsClean = stripComments(settingsText);
        pr.projectName = matchFirst(settingsClean, "rootProject\\.name\\s*=\\s*['\"]([^'\"]+)['\"]");
        if (pr.projectName.isEmpty()) {
            pr.projectName = projectRoot.getName();
        }
        List<String> modNames = parseIncludes(settingsClean);

        // 3) 根属性 + 根 build.gradle 的 ext / def
        Map<String, String> rootProps = new HashMap<String, String>();
        File gp = new File(projectRoot, "gradle.properties");
        if (gp.isFile()) {
            try {
                for (String line : FileUtils.readText(gp).split("\r?\n")) {
                    String t = line.trim();
                    if (t.startsWith("#") || t.startsWith("!")) {
                        continue;
                    }
                    int eq = t.indexOf('=');
                    if (eq > 0) {
                        rootProps.put(t.substring(0, eq).trim(), t.substring(eq + 1).trim());
                    }
                }
            } catch (IOException ignored) {
            }
        }
        File rootBuild = findBuildFile(projectRoot);
        String rootClean = stripComments(readTextQuiet(rootBuild));
        collectRepositories(rootClean, pr);
        rootProps.putAll(parseVariables(rootClean));

        // 4) 根模块是否存在 java / 源码
        boolean rootIsModule = false;
        if (modNames.isEmpty()) {
            rootIsModule = true;
            modNames.add(":");
        } else {
            String rootHas = rootClean + "\n" + stripComments(settingsClean);
            if (rootBuild != null && (hasJavaPlugin(rootClean) || rootClean.contains("mainClassName") || rootClean.contains("mainClass"))
                    && !hasAndroidPlugin(rootClean)) {
                rootIsModule = true;
            } else if (new File(projectRoot, "src/main/java").isDirectory()) {
                rootIsModule = true;
            }
            if (!rootHas.isEmpty() && rootBuild == null && new File(projectRoot, "src/main/java").isDirectory()) {
                rootIsModule = true;
            }
        }

        int androidModules = 0;
        Set<String> seenDirs = new HashSet<String>();
        for (String mn : modNames) {
            if (":".equals(mn) && !rootIsModule) {
                continue;
            }
            String rel = mn.startsWith(":") ? mn.substring(1) : mn;
            File dir = rel.isEmpty() ? projectRoot : new File(projectRoot, rel.replace(':', File.separatorChar));
            if (!dir.isDirectory()) {
                pr.notes.add("settings 里 include 的模块目录不存在：" + mn);
                continue;
            }
            String key;
            try {
                key = dir.getCanonicalPath();
            } catch (IOException e) {
                key = dir.getAbsolutePath();
            }
            if (!seenDirs.add(key)) {
                continue;
            }
            Module m = parseModule(projectRoot, mn, dir, rootProps, pr);
            pr.modules.add(m);
            if (m.androidPlugin && !m.javaPlugin) {
                androidModules++;
                pr.notes.add("跳过 Android 模块 " + m.name + "（com.android.application / library 需要 AGP 与 Android SDK，App 内无法构建）");
                continue;
            }
            if (m.javaPlugin || m.hasJavaFiles()) {
                if (!m.javaPlugin) {
                    pr.notes.add("模块 " + m.name + " 未声明 java 插件，但发现 Java 源码，按 Java 模块编译");
                }
                pr.buildable.add(m);
                for (File sd : m.sourceDirs) {
                    if (sd.isDirectory() && !pr.sourceDirs.contains(sd)) {
                        pr.sourceDirs.add(sd);
                    }
                }
                if (pr.mainClass.isEmpty() && !m.mainClass.isEmpty()) {
                    pr.mainClass = m.mainClass;
                }
            }
        }

        // 5) 模块间 project(':x') 依赖检查
        Set<String> included = new HashSet<String>();
        for (Module m : pr.modules) {
            included.add(m.name);
        }
        for (Module m : pr.buildable) {
            for (String pd : m.projectDeps) {
                if (!included.contains(pd)) {
                    pr.notes.add("模块 " + m.name + " 依赖的 " + pd + " 不在 settings.gradle 的 include 列表里");
                }
            }
        }

        if (pr.buildable.isEmpty()) {
            pr.androidOnly = androidModules > 0;
            if (pr.androidOnly && pr.notes.isEmpty()) {
                pr.notes.add("项目只包含 Android 模块，无法在 App 内构建");
            }
        }
        if (pr.repositories.isEmpty()) {
            pr.repositories.add(MAVEN_CENTRAL);
        }
        return pr;
    }

    // ======================= 模块解析 =======================

    private static Module parseModule(File root, String name, File dir, Map<String, String> rootProps, Project pr) {
        Module m = new Module();
        m.name = name;
        m.dir = dir;
        String raw = "";
        File bf = findBuildFile(dir);
        if (bf != null) {
            raw = readTextQuiet(bf);
        }
        String clean = stripComments(raw);
        Map<String, String> vars = new HashMap<String, String>(rootProps);
        vars.putAll(parseVariables(clean));

        collectRepositories(clean, pr);

        m.javaPlugin = hasJavaPlugin(clean);
        m.androidPlugin = hasAndroidPlugin(clean);
        m.applicationPlugin = Pattern.compile("id\\s*\\(?\\s*['\"]application['\"]").matcher(clean).find()
                || Pattern.compile("mainClassName\\s*=").matcher(clean).find()
                || !mainClassOf(clean).isEmpty();

        // 源码目录：默认 src/main/java + sourceSets 自定义 srcDirs/srcDir
        File def = new File(dir, "src/main/java");
        if (def.isDirectory()) {
            m.sourceDirs.add(def);
        }
        if (clean.contains("sourceSets")) {
            List<String> dirs = new ArrayList<String>();
            Matcher mm = Pattern.compile("srcDirs\\s*(?:=|\\.set\\s*\\(\\s*)?\\s*\\[([^\\]]*)\\]").matcher(clean);
            while (mm.find()) {
                dirs.addAll(quotedStrings(mm.group(1)));
            }
            mm = Pattern.compile("srcDirs\\s*(?:=|\\+=|\\.set\\s*\\(\\s*|\\()?\\s*['\"]([^'\"]+)['\"]").matcher(clean);
            while (mm.find()) {
                dirs.add(mm.group(1));
            }
            mm = Pattern.compile("srcDir\\s*\\(?\\s*['\"]([^'\"]+)['\"]").matcher(clean);
            while (mm.find()) {
                dirs.add(mm.group(1));
            }
            for (String s : dirs) {
                String low = s.toLowerCase(java.util.Locale.ROOT);
                if (low.contains("src/test") || low.contains("androidtest")) {
                    continue; // 测试源码不参与主编译
                }
                File sd = new File(s);
                if (!sd.isAbsolute()) {
                    sd = new File(dir, s);
                }
                if (sd.isDirectory() && !m.sourceDirs.contains(sd)) {
                    m.sourceDirs.add(sd);
                }
            }
        }

        // mainClass
        String mc = mainClassOf(clean);
        if (!mc.isEmpty()) {
            m.mainClass = mc;
        }

        // 依赖
        Matcher pm = Pattern.compile("project\\s*\\(\\s*['\"](:[^'\"]+)['\"]\\s*\\)").matcher(clean);
        while (pm.find()) {
            String pn = pm.group(1).trim();
            if (!m.projectDeps.contains(pn)) {
                m.projectDeps.add(pn);
            }
        }
        Set<String> seen = new HashSet<String>();
        // implementation 'g:a:v' / implementation("g:a:v") / platform('...') 由坐标拆分里识别（platform 的 BOM 跳过）
        Matcher dm = Pattern.compile("\\b(implementation|api|compileOnly|runtimeOnly|compile|runtime)\\b\\s*(?:\\(\\s*)?(?:platform\\s*\\(\\s*|enforcedPlatform\\s*\\(\\s*)?['\"]([^'\"]+)['\"]").matcher(clean);
        while (dm.find()) {
            String conf = dm.group(1);
            String rawCoord = expandVars(dm.group(2), vars);
            addDependency(m, conf, rawCoord, seen, pr);
        }
        // map notation: implementation group: 'g', name: 'a', version: 'v'
        Matcher gm = Pattern.compile("\\b(implementation|api|compileOnly|runtimeOnly|compile|runtime)\\b\\s*\\(?\\s*group\\s*:\\s*['\"]([^'\"]+)['\"]\\s*,\\s*name\\s*:\\s*['\"]([^'\"]+)['\"]\\s*(?:,\\s*version\\s*:\\s*['\"]([^'\"]+)['\"])?").matcher(clean);
        while (gm.find()) {
            String conf = gm.group(1);
            String g = expandVars(gm.group(2), vars);
            String a = expandVars(gm.group(3), vars);
            String v = gm.group(4) == null ? "" : expandVars(gm.group(4), vars);
            addDependency(m, conf, g + ":" + a + ":" + v, seen, pr);
        }
        return m;
    }

    private static void addDependency(Module m, String conf, String coord, Set<String> seen, Project pr) {
        String c = coord.trim();
        if (c.isEmpty() || c.startsWith("project(")) {
            return;
        }
        int at = c.indexOf('@');
        if (at >= 0) {
            if (!c.substring(at + 1).equals("jar")) {
                pr.notes.add("跳过非 jar 依赖：" + c + "（仅支持 jar）");
            }
            c = c.substring(0, at);
        }
        String[] p = c.split(":");
        if (p.length < 3 || p[0].isEmpty() || p[1].isEmpty() || p[2].isEmpty()) {
            pr.notes.add("跳过缺少版本或格式不支持的依赖：" + coord);
            return;
        }
        String g = p[0].trim(), a = p[1].trim(), v = p[2].trim();
        if (g.indexOf('$') >= 0 || a.indexOf('$') >= 0 || v.indexOf('$') >= 0) {
            pr.notes.add("跳过含未知变量的依赖：" + coord);
            return;
        }
        if (v.endsWith("+") || v.toLowerCase(java.util.Locale.ROOT).contains("latest.") || v.contains("[")
                || v.contains(",") || v.toUpperCase(java.util.Locale.ROOT).endsWith("-SNAPSHOT")) {
            pr.notes.add("跳过动态版本依赖：" + coord + "（请改为固定版本）");
            return;
        }
        String key = g + ":" + a + ":" + v;
        if (!seen.add(key)) {
            return;
        }
        m.deps.add(new Dependency(g, a, v, conf));
    }

    // ======================= 依赖下载 + 传递解析 =======================

    /**
     * 把 build.gradle 声明的依赖（含 POM 里的传递依赖）下载到 libsDir。
     * 下载失败的坐标记录在 project.resolveErrors 里。
     */
    public static List<File> resolveDependencies(Project pr, File libsDir, Progress cb) {
        pr.resolveErrors.clear();
        List<File> result = new ArrayList<File>();
        if (!libsDir.exists() && !libsDir.mkdirs()) {
            pr.resolveErrors.add("无法创建依赖目录：" + libsDir.getAbsolutePath());
            return result;
        }
        List<DepTask> queue = new ArrayList<DepTask>();
        for (Module m : pr.buildable) {
            for (Dependency d : m.deps) {
                queue.add(new DepTask(d, 0));
            }
        }
        if (queue.isEmpty()) {
            return result;
        }
        Set<String> visited = new HashSet<String>();
        int idx = 0;
        while (idx < queue.size() && result.size() < MAX_JARS) {
            DepTask t = queue.get(idx++);
            Dependency d = t.dep;
            String key = d.coord();
            if (!visited.add(key)) {
                continue;
            }
            File jar = new File(libsDir, d.name + "-" + d.version + ".jar");
            if (!(jar.isFile() && jar.length() > 0)) {
                progress(cb, "下载依赖 " + key + " …");
                boolean ok = downloadArtifact(pr.repositories, d.group, d.name, d.version, "jar", jar, cb);
                if (!ok) {
                    pr.resolveErrors.add(key);
                    continue;
                }
            }
            result.add(jar);
            if (t.depth < MAX_DEPTH && queue.size() < MAX_JARS) {
                PomInfo pom = loadPom(pr.repositories, d.group, d.name, d.version, 0);
                if (pom != null) {
                    for (String[] td : pom.deps) {
                        String tg = td[0], ta = td[1], tv = td[2];
                        if (tg.isEmpty() || ta.isEmpty() || tv.isEmpty()) {
                            continue;
                        }
                        if (tg.indexOf('$') >= 0 || ta.indexOf('$') >= 0 || tv.indexOf('$') >= 0) {
                            continue;
                        }
                        queue.add(new DepTask(new Dependency(tg, ta, tv, "transitive"), t.depth + 1));
                    }
                }
            }
        }
        return result;
    }

    private static final class DepTask {
        final Dependency dep;
        final int depth;

        DepTask(Dependency d, int depth) {
            this.dep = d;
            this.depth = depth;
        }
    }

    private static boolean downloadArtifact(List<String> repos, String g, String a, String v, String ext, File out, Progress cb) {
        String rel = g.replace('.', '/') + "/" + a + "/" + v + "/" + a + "-" + v + "." + ext;
        for (String repo : repos) {
            String url = joinUrl(repo, rel);
            HttpURLConnection conn = null;
            File tmp = new File(out.getParentFile(), out.getName() + ".part");
            try {
                conn = open(url);
                int code = conn.getResponseCode();
                if (code != 200) {
                    continue;
                }
                InputStream in = conn.getInputStream();
                FileOutputStream fos = new FileOutputStream(tmp);
                try {
                    FileUtils.copyStream(in, fos);
                } finally {
                    try {
                        fos.close();
                    } catch (IOException ignored) {
                    }
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
                if (!hasZipMagic(tmp)) {
                    tmp.delete();
                    continue;
                }
                if (out.exists()) {
                    out.delete();
                }
                if (!tmp.renameTo(out)) {
                    FileUtils.copyRecursive(tmp, out);
                    tmp.delete();
                }
                if (out.isFile() && out.length() > 0) {
                    return true;
                }
            } catch (IOException ignored) {
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return false;
    }

    private static boolean hasZipMagic(File f) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            return in.read() == 'P' && in.read() == 'K';
        } catch (IOException e) {
            return false;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ======================= POM 解析（传递依赖） =======================

    private static final class PomInfo {
        String group = "";
        String artifact = "";
        String version = "";
        String parentG = "";
        String parentA = "";
        String parentV = "";
        final Map<String, String> props = new LinkedHashMap<String, String>();
        final Map<String, String> managed = new LinkedHashMap<String, String>();
        final List<String[]> deps = new ArrayList<String[]>(); // {g, a, v} 已过滤 scope/optional
    }

    private static PomInfo loadPom(List<String> repos, String g, String a, String v, int depth) {
        byte[] bytes = fetchPomBytes(repos, g, a, v);
        if (bytes == null) {
            return null;
        }
        PomInfo raw;
        try {
            raw = parsePomXml(bytes);
        } catch (Throwable t) {
            return null;
        }
        if (raw.group.isEmpty()) raw.group = g;
        if (raw.artifact.isEmpty()) raw.artifact = a;
        if (raw.version.isEmpty()) raw.version = v;

        PomInfo parent = null;
        if (depth < MAX_POM_DEPTH && !raw.parentG.isEmpty() && !raw.parentA.isEmpty() && !raw.parentV.isEmpty()) {
            parent = loadPom(repos, raw.parentG, raw.parentA, raw.parentV, depth + 1);
        }
        PomInfo out = new PomInfo();
        out.group = raw.group;
        out.artifact = raw.artifact;
        out.version = raw.version;
        Map<String, String> props = new LinkedHashMap<String, String>();
        Map<String, String> managed = new LinkedHashMap<String, String>();
        if (parent != null) {
            props.putAll(parent.props);
            managed.putAll(parent.managed);
        }
        props.putAll(raw.props);
        // 内置属性
        props.put("project.groupId", out.group);
        props.put("pom.groupId", out.group);
        props.put("project.artifactId", out.artifact);
        props.put("pom.artifactId", out.artifact);
        props.put("project.version", out.version);
        props.put("pom.version", out.version);
        props.put("version", out.version);
        if (!raw.parentV.isEmpty()) {
            props.put("project.parent.version", raw.parentV);
            props.put("parent.version", raw.parentV);
        }
        if (!raw.parentG.isEmpty()) {
            props.put("project.parent.groupId", raw.parentG);
        }
        // 解析属性里的嵌套 ${}
        for (int round = 0; round < 4; round++) {
            boolean changed = false;
            for (Map.Entry<String, String> e : new ArrayList<Map.Entry<String, String>>(props.entrySet())) {
                String resolved = resolveProps(e.getValue(), props);
                if (!resolved.equals(e.getValue())) {
                    props.put(e.getKey(), resolved);
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
        }
        out.props.putAll(props);

        // dependencyManagement：子 POM 覆盖父 POM
        for (Map.Entry<String, String> e : raw.managed.entrySet()) {
            String val = resolveProps(e.getValue(), props);
            if (!val.contains("${")) {
                managed.put(e.getKey(), val);
            }
        }
        out.managed.putAll(managed);

        // 依赖
        for (String[] rd : raw.deps) {
            String dg = resolveProps(rd[0], props);
            String da = resolveProps(rd[1], props);
            String dv = resolveProps(rd[2], props);
            String scope = rd[3];
            String optional = rd[4];
            String type = rd[5];
            String classifier = rd[6];
            if (dg.isEmpty() || da.isEmpty() || dg.contains("${") || da.contains("${")) {
                continue;
            }
            if (dv.isEmpty()) {
                String mv = managed.get(dg + ":" + da);
                if (mv != null) {
                    dv = resolveProps(mv, props);
                }
            }
            if (dv.isEmpty() || dv.contains("${")) {
                continue;
            }
            if ("test".equals(scope) || "provided".equals(scope) || "system".equals(scope) || "import".equals(scope)) {
                continue;
            }
            if ("true".equalsIgnoreCase(optional)) {
                continue;
            }
            if (type != null && !type.isEmpty() && !"jar".equals(type) && !"bundle".equals(type)) {
                continue;
            }
            if (classifier != null && !classifier.isEmpty()) {
                continue; // 不支持 classifier 传递依赖
            }
            out.deps.add(new String[]{dg, da, dv});
        }
        return out;
    }

    private static byte[] fetchPomBytes(List<String> repos, String g, String a, String v) {
        String rel = g.replace('.', '/') + "/" + a + "/" + v + "/" + a + "-" + v + ".pom";
        for (String repo : repos) {
            HttpURLConnection conn = null;
            try {
                conn = open(joinUrl(repo, rel));
                if (conn.getResponseCode() != 200) {
                    continue;
                }
                InputStream in = conn.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try {
                    FileUtils.copyStream(in, bos);
                } finally {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
                return bos.toByteArray();
            } catch (IOException ignored) {
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return null;
    }

    private static PomInfo parsePomXml(byte[] bytes) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(false);
        dbf.setExpandEntityReferences(false);
        try {
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        } catch (Throwable ignored) {
        }
        Document doc = dbf.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
        Element root = doc.getDocumentElement();
        PomInfo p = new PomInfo();
        p.group = childText(root, "groupId");
        p.artifact = childText(root, "artifactId");
        p.version = childText(root, "version");
        Element parent = childElement(root, "parent");
        if (parent != null) {
            p.parentG = childText(parent, "groupId");
            p.parentA = childText(parent, "artifactId");
            p.parentV = childText(parent, "version");
            if (p.group.isEmpty()) {
                p.group = p.parentG;
            }
            if (p.version.isEmpty()) {
                p.version = p.parentV;
            }
        }
        Element propsEl = childElement(root, "properties");
        if (propsEl != null) {
            NodeList nl = propsEl.getChildNodes();
            for (int i = 0; i < nl.getLength(); i++) {
                Node n = nl.item(i);
                if (n instanceof Element) {
                    p.props.put(n.getNodeName(), n.getTextContent() == null ? "" : n.getTextContent().trim());
                }
            }
        }
        // dependencyManagement
        Element dm = childElement(root, "dependencyManagement");
        if (dm != null) {
            Element deps = childElement(dm, "dependencies");
            if (deps != null) {
                for (Element dep : childElements(deps, "dependency")) {
                    String dg = childText(dep, "groupId");
                    String da = childText(dep, "artifactId");
                    String dv = childText(dep, "version");
                    if (dg.isEmpty()) dg = p.group;
                    if (dv.isEmpty()) dv = p.version;
                    if (!dg.isEmpty() && !da.isEmpty() && !dv.isEmpty()) {
                        p.managed.put(dg + ":" + da, dv);
                    }
                }
            }
        }
        Element depsEl = childElement(root, "dependencies");
        if (depsEl != null) {
            for (Element dep : childElements(depsEl, "dependency")) {
                String dg = childText(dep, "groupId");
                String da = childText(dep, "artifactId");
                String dv = childText(dep, "version");
                String scope = childText(dep, "scope");
                if (scope.isEmpty()) scope = "compile";
                String optional = childText(dep, "optional");
                String type = childText(dep, "type");
                String classifier = childText(dep, "classifier");
                if (dg.isEmpty()) dg = p.group;
                if (dv.isEmpty()) dv = p.version;
                p.deps.add(new String[]{dg, da, dv, scope, optional, type, classifier});
            }
        }
        return p;
    }

    private static Element childElement(Element parent, String tag) {
        NodeList nl = parent.getChildNodes();
        for (int i = 0; i < nl.getLength(); i++) {
            Node n = nl.item(i);
            if (n instanceof Element && n.getNodeName().equals(tag)) {
                return (Element) n;
            }
        }
        return null;
    }

    private static List<Element> childElements(Element parent, String tag) {
        List<Element> out = new ArrayList<Element>();
        NodeList nl = parent.getChildNodes();
        for (int i = 0; i < nl.getLength(); i++) {
            Node n = nl.item(i);
            if (n instanceof Element && n.getNodeName().equals(tag)) {
                out.add((Element) n);
            }
        }
        return out;
    }

    private static String childText(Element parent, String tag) {
        Element e = childElement(parent, tag);
        if (e == null) {
            return "";
        }
        String t = e.getTextContent();
        return t == null ? "" : t.trim();
    }

    private static String resolveProps(String s, Map<String, String> props) {
        if (s == null || s.indexOf("${") < 0) {
            return s == null ? "" : s;
        }
        String cur = s;
        for (int round = 0; round < 5; round++) {
            Matcher m = Pattern.compile("\\$\\{([^}]+)\\}").matcher(cur);
            if (!m.find()) {
                break;
            }
            StringBuffer sb = new StringBuffer();
            do {
                String key = m.group(1);
                String val = props.get(key);
                m.appendReplacement(sb, Matcher.quoteReplacement(val == null ? m.group(0) : val));
            } while (m.find());
            m.appendTail(sb);
            if (sb.toString().equals(cur)) {
                break;
            }
            cur = sb.toString();
        }
        return cur;
    }

    // ======================= 文本解析辅助 =======================

    private static void progress(Progress cb, String msg) {
        if (cb != null) {
            try {
                cb.onProgress(msg);
            } catch (Throwable ignored) {
            }
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(120000);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setUseCaches(false);
        return conn;
    }

    private static String joinUrl(String repo, String rel) {
        String r = repo;
        while (r.endsWith("/")) {
            r = r.substring(0, r.length() - 1);
        }
        return r + "/" + rel;
    }

    private static String findDistributionUrl(String text) {
        for (String line : text.split("\r?\n")) {
            String t = line.trim();
            if (t.startsWith("#") || t.startsWith("!")) continue;
            int eq = t.indexOf('=');
            if (eq > 0 && t.substring(0, eq).trim().equals("distributionUrl")) {
                return t.substring(eq + 1).trim().replace("\\:", ":");
            }
        }
        return "";
    }

    private static String readFirst(File dir, String... names) {
        for (String n : names) {
            File f = new File(dir, n);
            if (f.isFile()) {
                return readTextQuiet(f);
            }
        }
        return "";
    }

    private static File findBuildFile(File dir) {
        File g = new File(dir, "build.gradle");
        if (g.isFile()) return g;
        File k = new File(dir, "build.gradle.kts");
        return k.isFile() ? k : null;
    }

    private static String readTextQuiet(File f) {
        if (f == null || !f.isFile()) return "";
        try {
            return FileUtils.readText(f);
        } catch (IOException e) {
            return "";
        }
    }

    private static String matchFirst(String text, String regex) {
        if (text == null) return "";
        Matcher m = Pattern.compile(regex).matcher(text);
        return m.find() ? m.group(1).trim() : "";
    }

    private static List<String> parseIncludes(String settingsClean) {
        List<String> out = new ArrayList<String>();
        if (settingsClean == null || settingsClean.isEmpty()) {
            return out;
        }
        Matcher m = Pattern.compile("\\binclude\\b(?!Build)\\s*(\\([^)]*\\)|[^\\n;]*)").matcher(settingsClean);
        while (m.find()) {
            for (String s : quotedStrings(m.group(1))) {
                String n = s.trim();
                if (n.isEmpty()) continue;
                if (!n.startsWith(":")) n = ":" + n;
                if (!out.contains(n)) out.add(n);
            }
        }
        return out;
    }

    private static void collectRepositories(String clean, Project pr) {
        if (clean == null || clean.isEmpty()) return;
        Matcher m = Pattern.compile("maven\\s*\\{[^{}]*?url\\s*(?:=\\s*)?(?:uri\\s*\\(\\s*)?['\"]([^'\"]+)['\"]").matcher(clean);
        while (m.find()) {
            addRepo(pr, m.group(1).trim());
        }
        if (Pattern.compile("mavenCentral\\s*\\(").matcher(clean).find()) {
            addRepo(pr, MAVEN_CENTRAL);
        }
        if (Pattern.compile("jcenter\\s*\\(").matcher(clean).find()) {
            addRepo(pr, MAVEN_CENTRAL); // jcenter 已停止服务，回退到 Maven Central
        }
        if (Pattern.compile("google\\s*\\(").matcher(clean).find()) {
            addRepo(pr, GOOGLE_MAVEN);
        }
    }

    private static void addRepo(Project pr, String url) {
        String u = url;
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            return;
        }
        if (!pr.repositories.contains(u)) {
            pr.repositories.add(u);
        }
    }

    private static boolean hasJavaPlugin(String clean) {
        return Pattern.compile("id\\s*\\(?\\s*['\"](?:java|java-library|application)['\"]").matcher(clean).find()
                || Pattern.compile("apply\\s+plugin\\s*:\\s*['\"](?:java|java-library|application)['\"]").matcher(clean).find();
    }

    private static boolean hasAndroidPlugin(String clean) {
        return clean.contains("com.android.application") || clean.contains("com.android.library");
    }

    private static String mainClassOf(String clean) {
        String v = matchFirst(clean, "mainClassName\\s*=\\s*['\"]([^'\"]+)['\"]");
        if (!v.isEmpty()) return v;
        v = matchFirst(clean, "mainClass\\s*\\.set\\s*\\(\\s*['\"]([^'\"]+)['\"]");
        if (!v.isEmpty()) return v;
        v = matchFirst(clean, "mainClass\\s*=\\s*['\"]([^'\"]+)['\"]");
        return v;
    }

    private static List<String> quotedStrings(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null) return out;
        Matcher m = Pattern.compile("'([^']*)'|\"([^\"]*)\"").matcher(s);
        while (m.find()) {
            String v = m.group(1) != null ? m.group(1) : m.group(2);
            if (v != null) out.add(v);
        }
        return out;
    }

    private static Map<String, String> parseVariables(String clean) {
        Map<String, String> vars = new HashMap<String, String>();
        if (clean == null || clean.isEmpty()) return vars;
        Matcher m = Pattern.compile("(?m)^\\s*def\\s+([A-Za-z_]\\w*)\\s*=\\s*['\"]([^'\"]+)['\"]").matcher(clean);
        while (m.find()) vars.put(m.group(1), m.group(2));
        m = Pattern.compile("(?m)^\\s*ext\\.([A-Za-z_]\\w*)\\s*=\\s*['\"]([^'\"]+)['\"]").matcher(clean);
        while (m.find()) vars.put(m.group(1), m.group(2));
        // ext { foo = '1.0'  /  foo '1.0' }
        Matcher ext = Pattern.compile("\\bext\\s*\\{([^{}]*)\\}").matcher(clean);
        while (ext.find()) {
            String body = ext.group(1);
            Matcher kv = Pattern.compile("(?m)^\\s*([A-Za-z_]\\w*)\\s*=\\s*['\"]([^'\"]+)['\"]").matcher(body);
            while (kv.find()) vars.put(kv.group(1), kv.group(2));
            Matcher sp = Pattern.compile("(?m)^\\s*([A-Za-z_]\\w*)\\s+['\"]([^'\"]+)['\"]\\s*$").matcher(body);
            while (sp.find()) vars.put(sp.group(1), sp.group(2));
        }
        // 顶层 name = 'value'（含 version = '1.0'）
        m = Pattern.compile("(?m)^\\s*([A-Za-z_]\\w*)\\s*=\\s*['\"]([^'\"]+)['\"]").matcher(clean);
        while (m.find()) {
            if (!vars.containsKey(m.group(1))) vars.put(m.group(1), m.group(2));
        }
        return vars;
    }

    private static String expandVars(String s, Map<String, String> vars) {
        if (s == null || s.indexOf('$') < 0) return s == null ? "" : s;
        String cur = s;
        for (int round = 0; round < 5; round++) {
            Matcher m = Pattern.compile("\\$\\{?([A-Za-z_]\\w*)\\}?").matcher(cur);
            StringBuffer sb = new StringBuffer();
            boolean changed = false;
            while (m.find()) {
                String v = vars.get(m.group(1));
                if (v != null) {
                    changed = true;
                    m.appendReplacement(sb, Matcher.quoteReplacement(v));
                } else {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                }
            }
            m.appendTail(sb);
            if (!changed) break;
            cur = sb.toString();
        }
        return cur;
    }

    /** 去掉 // 与 /* *\/ 注释，保留字符串内容与换行位置 */
    public static String stripComments(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length());
        int n = s.length();
        int state = 0; // 0 普通 1 行注释 2 块注释 3 单引号 4 双引号 5 三引号
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            char next = i + 1 < n ? s.charAt(i + 1) : '\0';
            char next2 = i + 2 < n ? s.charAt(i + 2) : '\0';
            if (state == 0) {
                if (c == '/' && next == '/') {
                    state = 1;
                    out.append(' ').append(' ');
                    i++;
                } else if (c == '/' && next == '*') {
                    state = 2;
                    out.append(' ').append(' ');
                    i++;
                } else if (c == '\'' && next == '\'' && next2 == '\'') {
                    state = 5;
                    out.append("'''");
                    i += 2;
                } else if (c == '\'') {
                    state = 3;
                    out.append(c);
                } else if (c == '"' && next == '"' && next2 == '"') {
                    state = 5;
                    out.append("\"\"\"");
                    i += 2;
                } else if (c == '"') {
                    state = 4;
                    out.append(c);
                } else {
                    out.append(c);
                }
            } else if (state == 1) {
                if (c == '\n') {
                    state = 0;
                    out.append('\n');
                } else {
                    out.append(' ');
                }
            } else if (state == 2) {
                if (c == '*' && next == '/') {
                    state = 0;
                    out.append("  ");
                    i++;
                } else if (c == '\n') {
                    out.append('\n');
                } else {
                    out.append(' ');
                }
            } else if (state == 3) {
                out.append(c);
                if (c == '\\' && i + 1 < n) {
                    out.append(s.charAt(++i));
                } else if (c == '\'') {
                    state = 0;
                }
            } else if (state == 4) {
                out.append(c);
                if (c == '\\' && i + 1 < n) {
                    out.append(s.charAt(++i));
                } else if (c == '"') {
                    state = 0;
                }
            } else {
                if ((c == '\'' && next == '\'' && next2 == '\'') || (c == '"' && next == '"' && next2 == '"')) {
                    out.append(c).append(next).append(next2);
                    i += 2;
                    state = 0;
                } else {
                    out.append(c);
                }
            }
        }
        return out.toString();
    }

    private static boolean containsJava(File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        File[] list = dir.listFiles();
        if (list == null) return false;
        for (File f : list) {
            if (f.isDirectory()) {
                if (containsJava(f)) return true;
            } else if (f.getName().endsWith(".java")) {
                return true;
            }
        }
        return false;
    }
}
