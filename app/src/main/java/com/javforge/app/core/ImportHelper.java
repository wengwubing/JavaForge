package com.javforge.app.core;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 自动补全 import 的纯 Java 实现：
 *   - ClassIndex：从编译桩 jar / 项目 libs jar 建立“简单类名 → 全限定名列表”索引
 *   - ImportHelper：扫描源码里用到但没导入的类名，给出候选；并把 import 行插入合适位置
 */
public final class ImportHelper {

    private final static Set<String> JAVA_LANG = new HashSet<String>();
    private static final Pattern PACKAGE = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");
    private static final Pattern IMPORT = Pattern.compile("(?m)^\\s*import\\s+(static\\s+)?([\\w.*]+)\\s*;");

    static {
        String[] names = {
                "String", "Object", "Integer", "Long", "Short", "Byte", "Double", "Float", "Boolean",
                "Character", "Number", "Math", "System", "Thread", "Runnable", "Exception",
                "RuntimeException", "Error", "Throwable", "StringBuilder", "StringBuffer", "Class",
                "Enum", "Iterable", "Comparable", "CharSequence", "Void", "Override", "Deprecated",
                "SuppressWarnings", "SafeVarargs", "FunctionalInterface", "AutoCloseable", "Cloneable",
                "ClassLoader", "Process", "Runtime", "Package", "SecurityManager", "StackTraceElement",
                "ThreadLocal", "InheritableThreadLocal", "IllegalArgumentException", "IllegalStateException",
                "NullPointerException", "ArithmeticException", "ArrayIndexOutOfBoundsException",
                "IndexOutOfBoundsException", "ClassCastException", "ClassNotFoundException",
                "NumberFormatException", "UnsupportedOperationException", "InterruptedException",
                "StringIndexOutOfBoundsException", "NegativeArraySizeException", "AssertionError",
                "OutOfMemoryError", "StackOverflowError", "Readable", "Appendable", "ThreadGroup",
                "StrictMath", "Compiler", "SecurityException", "SecurityManager", "ClassValue",
                "NoClassDefFoundError", "NoSuchFieldException", "NoSuchMethodException",
                "IllegalAccessException", "InstantiationException", "CloneNotSupportedException",
                "NoSuchFieldError", "NoSuchMethodError", "AbstractMethodError", "ArrayStoreException",
                "IllegalMonitorStateException", "IllegalThreadStateException", "UnknownError",
                "UnsatisfiedLinkError", "ExceptionInInitializerError", "ClassFormatError",
                "ClassCircularityError", "IncompatibleClassChangeError", "NoSuchFieldError",
                "TypeNotPresentException", "EnumConstantNotPresentException", "RuntimePermission",
                "BootstrapMethodError", "ThreadDeath", "Void", "Record", "Character.Subset"
        };
        for (String n : names) {
            int dot = n.indexOf('.');
            JAVA_LANG.add(dot > 0 ? n.substring(0, dot) : n);
        }
    }

    private ImportHelper() {
    }

    /** 源码里用到但没有 import 的类 */
    public static final class Missing {
        public final String simpleName;
        public final List<String> candidates; // 按推荐顺序排列的全限定名

        public Missing(String simpleName, List<String> candidates) {
            this.simpleName = simpleName;
            this.candidates = candidates;
        }
    }

    // ------------------------- 类名索引 -------------------------

    /** 扫描 jar 中所有顶层类，把“简单名 → 全限定名”加入 index；返回加入的类数量 */
    public static int addJar(File jar, Map<String, List<String>> index) {
        int added = 0;
        ZipFile zf = null;
        try {
            zf = new ZipFile(jar);
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) {
                    continue;
                }
                String name = e.getName();
                if (!name.endsWith(".class") || name.endsWith("module-info.class")) {
                    continue;
                }
                if (name.indexOf("META-INF/") == 0) {
                    continue;
                }
                String fqn = name.substring(0, name.length() - 6).replace('/', '.');
                if (fqn.indexOf('$') >= 0) {
                    continue; // 内部类不参与补全
                }
                int dot = fqn.lastIndexOf('.');
                if (dot <= 0) {
                    continue;
                }
                String simple = fqn.substring(dot + 1);
                List<String> list = index.get(simple);
                if (list == null) {
                    list = new ArrayList<String>(2);
                    index.put(simple, list);
                }
                if (!list.contains(fqn)) {
                    list.add(fqn);
                    added++;
                }
            }
        } catch (IOException ignored) {
        } finally {
            if (zf != null) {
                try {
                    zf.close();
                } catch (IOException ignored) {
                }
            }
        }
        return added;
    }

    /** 候选排序：java.* 优先 → javax.* → 其他，然后按名字长度、字典序 */
    public static List<String> sortedCandidates(List<String> in) {
        List<String> out = new ArrayList<String>();
        if (in == null) {
            return out;
        }
        out.addAll(in);
        java.util.Collections.sort(out, new java.util.Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                int pa = priority(a);
                int pb = priority(b);
                if (pa != pb) {
                    return pa - pb;
                }
                if (a.length() != b.length()) {
                    return a.length() - b.length();
                }
                return a.compareTo(b);
            }
        });
        return out;
    }

    private static int priority(String fqn) {
        if (fqn.startsWith("java.")) {
            return 0;
        }
        if (fqn.startsWith("javax.")) {
            return 1;
        }
        return 2;
    }

    // ------------------------- 找缺失的 import -------------------------

    /** 源码上下文：当前包名 + 项目自身源码里的全部类（FQN），用于判断同包/项目内类不需要 import */
    public static final class Context {
        public String packageName = "";
        /** 项目源码里的全部类全限定名，例如 com.demo.util.Helper */
        public final Set<String> projectFqns = new HashSet<String>();

        public Context() {
        }

        public Context(String packageName) {
            this.packageName = packageName == null ? "" : packageName;
        }
    }

    /** 一条多余（可以安全删除）的 import */
    public static final class Unnecessary {
        public final String fqn;
        public final String reason;

        public Unnecessary(String fqn, String reason) {
            this.fqn = fqn;
            this.reason = reason;
        }
    }

    public static boolean isJavaLang(String simpleName) {
        return JAVA_LANG.contains(simpleName);
    }

    /**
     * 找出缺失的 import（兼容旧调用，不带项目上下文）。
     */
    public static List<Missing> findMissing(String code, Map<String, List<String>> index) {
        return findMissing(code, index, null);
    }

    /**
     * 找出缺失的 import，并正确区分哪些可以省略：
     *   - java.lang.*（String/System/Exception…）自动可见，不需要 import
     *   - 与当前文件同一个 package 的类不需要 import（包括项目源码里的同包类）
     *   - 本文件声明的类/接口/枚举/注解、类或方法的泛型类型参数不需要 import
     *   - 已显式 import 的类，或已被 import pkg.*; 覆盖的类不需要 import
     * 其余用到的外部类（索引或项目源码里能找到）才给出 import 候选。
     */
    public static List<Missing> findMissing(String code, Map<String, List<String>> index, Context ctx) {
        List<Missing> out = new ArrayList<Missing>();
        if (code == null || code.isEmpty()) {
            return out;
        }
        String s = JavaLint.stripNoise(code, null);

        String pkg = "";
        Matcher pm0 = PACKAGE.matcher(s);
        if (pm0.find()) {
            pkg = pm0.group(1);
        }
        if (pkg.isEmpty() && ctx != null && ctx.packageName != null) {
            pkg = ctx.packageName;
        }
        Set<String> projectFqns = ctx == null ? new HashSet<String>() : ctx.projectFqns;

        Set<String> imported = new HashSet<String>();
        List<String> wildcardPkgs = new ArrayList<String>();
        Matcher im = IMPORT.matcher(s);
        while (im.find()) {
            String fqn = im.group(2);
            if (im.group(1) != null) {
                continue; // static import 不影响类型名
            }
            if (fqn.endsWith(".*")) {
                wildcardPkgs.add(fqn.substring(0, fqn.length() - 2));
            } else {
                int dot = fqn.lastIndexOf('.');
                imported.add(dot >= 0 ? fqn.substring(dot + 1) : fqn);
            }
        }
        Set<String> declared = new HashSet<String>();
        Matcher dm = Pattern.compile("\\b(?:class|interface|enum|record)\\s+([A-Za-z_$][\\w$]*)").matcher(s);
        while (dm.find()) {
            declared.add(dm.group(1));
        }
        // 泛型类型参数（class Foo<T, R> / public static <T> T id(...)）：T/R 不是类名
        Set<String> typeParams = new HashSet<String>();
        Matcher tp = Pattern.compile("\\b(?:class|interface)\\s+[A-Za-z_$][\\w$]*\\s*<([^>{]+)>").matcher(s);
        while (tp.find()) {
            collectTypeParams(typeParams, tp.group(1));
        }
        tp = Pattern.compile("(?:^|[;{(])\\s*(?:(?:public|protected|private|static|final|synchronized|abstract|native|default)\\s+)*<([A-Za-z_$][\\w$,\\s?]*?)>\\s+[A-Za-z_$]").matcher(s);
        while (tp.find()) {
            collectTypeParams(typeParams, tp.group(1));
        }

        // 同包类（项目源码中 package == 当前包）的简单类名：不需要 import
        Set<String> samePkgSimple = new HashSet<String>();
        for (String fqn : projectFqns) {
            int dot = fqn.lastIndexOf('.');
            String p = dot > 0 ? fqn.substring(0, dot) : "";
            if (p.equals(pkg)) {
                samePkgSimple.add(dot > 0 ? fqn.substring(dot + 1) : fqn);
            }
        }

        Set<String> tokens = new TreeSet<String>();
        // new X
        collect(tokens, s, "\\bnew\\s+([A-Z][A-Za-z0-9_$]*)");
        // extends / implements / throws / instanceof / catch
        collect(tokens, s, "\\b(?:extends|implements|throws|instanceof)\\s+([A-Z][A-Za-z0-9_$]*)");
        collect(tokens, s, "\\bcatch\\s*\\(\\s*(?:final\\s+)?([A-Z][A-Za-z0-9_$]*)");
        // 类型声明：Type var / Type<...> var / Type[] var / 返回类型 Type foo(
        collect(tokens, s, "(?<![\\w$.@])([A-Z][A-Za-z0-9_$]*)\\s*(?:<[^;{}()=<>]*>)?(?:\\s*\\[\\s*\\])*\\s+[a-z_$][A-Za-z0-9_$]*\\s*(?=[=;,):(])");
        // 静态成员调用 / 类名.成员（排除后面紧跟 '(' 的同一个词）
        collect(tokens, s, "(?<![\\w$.@])([A-Z][A-Za-z0-9_$]*)\\s*\\.");
        // 方法引用 Type::method
        collect(tokens, s, "(?<![\\w$.@])([A-Z][A-Za-z0-9_$]*)\\s*::");
        // 泛型实参 / 类型实参
        collect(tokens, s, "<\\s*([A-Z][A-Za-z0-9_$]*)\\s*[>,]");
        // 强转 (Type) var
        collect(tokens, s, "\\(\\s*([A-Z][A-Za-z0-9_$]*)\\s*\\)\\s*[a-z_$]");
        // 数组 Type[]
        collect(tokens, s, "(?<![\\w$.@])([A-Z][A-Za-z0-9_$]*)\\s*\\[\\s*\\]");
        // 注解 @Foo
        collect(tokens, s, "@\\s*([A-Z][A-Za-z0-9_$]*)");

        for (String t : tokens) {
            if (t.length() <= 1 && Character.isUpperCase(t.charAt(0))) {
                continue; // 泛型类型参数 T/E/K/V
            }
            if (JAVA_LANG.contains(t) || imported.contains(t) || declared.contains(t) || typeParams.contains(t)) {
                continue;
            }
            if (t.indexOf('_') >= 0) {
                continue; // 全大写带下划线的一般是常量名
            }
            // 同包类：不需要 import（先于索引判断，即使索引里没有项目源码类也能识别）
            if (samePkgSimple.contains(t)) {
                continue;
            }
            boolean samePkgInIndex = false;
            List<String> all = new ArrayList<String>();
            List<String> fromIndex = index == null ? null : index.get(t);
            if (fromIndex != null) {
                all.addAll(fromIndex);
            }
            for (String pf : projectFqns) {
                int dot = pf.lastIndexOf('.');
                String simple = dot > 0 ? pf.substring(dot + 1) : pf;
                if (simple.equals(t) && !all.contains(pf)) {
                    all.add(pf);
                }
            }
            if (all.isEmpty()) {
                continue;
            }
            for (String fqn : all) {
                int dot = fqn.lastIndexOf('.');
                String fpkg = dot > 0 ? fqn.substring(0, dot) : "";
                if (!pkg.isEmpty() && fpkg.equals(pkg)) {
                    samePkgInIndex = true;
                    break;
                }
            }
            if (samePkgInIndex) {
                continue; // 同包里已经有这个简单名的类，直接用同包类即可
            }
            // 已被通配符 import pkg.*; 覆盖（必须是该包的直接类）
            boolean coveredByWildcard = false;
            for (String fqn : all) {
                int dot = fqn.lastIndexOf('.');
                String fpkg = dot > 0 ? fqn.substring(0, dot) : "";
                if (wildcardPkgs.contains(fpkg)) {
                    coveredByWildcard = true;
                    break;
                }
            }
            if (coveredByWildcard) {
                continue;
            }
            List<String> sorted = sortedCandidates(all);
            if (sorted.size() > 8) {
                sorted = new ArrayList<String>(sorted.subList(0, 8));
            }
            out.add(new Missing(t, sorted));
        }
        return out;
    }

    private static void collectTypeParams(Set<String> out, String list) {
        for (String p : list.split(",")) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            int sp = t.indexOf(' ');
            if (sp > 0) t = t.substring(0, sp);
            if (!t.isEmpty() && Character.isUpperCase(t.charAt(0))) {
                out.add(t);
            }
        }
    }

    /** 从源码里提取 package 名（没有 package 返回空串） */
    public static String packageOf(String code) {
        if (code == null) return "";
        Matcher m = PACKAGE.matcher(JavaLint.stripNoise(code, null));
        return m.find() ? m.group(1) : "";
    }

    /**
     * 找出可以安全删除的 import：
     *   - 重复的 import
     *   - java.lang 直接类（java.lang.String 等，语言规范自动导入）
     *   - 与当前文件同 package 的类
     *   - 已被通配符 import 同包覆盖的显式 import（import p.*; 后还有 import p.Foo;）
     *   - 与本文件声明的类同名的 import
     * 静态 import 与通配符 import 不判断（可能正在使用）。
     */
    public static List<Unnecessary> findUnnecessaryImports(String code, Context ctx) {
        List<Unnecessary> out = new ArrayList<Unnecessary>();
        if (code == null || code.isEmpty()) {
            return out;
        }
        String s = JavaLint.stripNoise(code, null);
        String pkg = packageOf(code);
        if (pkg.isEmpty() && ctx != null && ctx.packageName != null) pkg = ctx.packageName;
        Set<String> declared = new HashSet<String>();
        Matcher dm = Pattern.compile("\\b(?:class|interface|enum|record)\\s+([A-Za-z_$][\\w$]*)").matcher(s);
        while (dm.find()) declared.add(dm.group(1));
        Set<String> wildcardPkgs = new HashSet<String>();
        Matcher wm = IMPORT.matcher(s);
        while (wm.find()) {
            if (wm.group(1) == null && wm.group(2).endsWith(".*")) {
                wildcardPkgs.add(wm.group(2).substring(0, wm.group(2).length() - 2));
            }
        }
        Set<String> seen = new HashSet<String>();
        Matcher imt = IMPORT.matcher(s);
        while (imt.find()) {
            if (imt.group(1) != null) continue; // static import
            String fqn = imt.group(2);
            if (fqn.endsWith(".*")) continue;
            int dot = fqn.lastIndexOf('.');
            String ipkg = dot > 0 ? fqn.substring(0, dot) : "";
            String simple = dot >= 0 ? fqn.substring(dot + 1) : fqn;
            if (!seen.add(fqn)) {
                out.add(new Unnecessary(fqn, "重复 import"));
                continue;
            }
            if ("java.lang".equals(ipkg)) {
                out.add(new Unnecessary(fqn, "java.lang 包自动导入，无需 import"));
            } else if (!pkg.isEmpty() && ipkg.equals(pkg)) {
                out.add(new Unnecessary(fqn, "与当前文件同包，无需 import"));
            } else if (declared.contains(simple)) {
                out.add(new Unnecessary(fqn, "与本文件声明的类同名"));
            } else if (wildcardPkgs.contains(ipkg)) {
                out.add(new Unnecessary(fqn, "已被 import " + ipkg + ".*; 覆盖"));
            }
        }
        return out;
    }

    /** 删除所有多余的 import 行（静态 import、通配符 import 保留），保留原有换行风格与其余内容 */
    public static String removeUnnecessaryImports(String code, Context ctx) {
        if (code == null || code.isEmpty()) return code;
        List<Unnecessary> list = findUnnecessaryImports(code, ctx);
        if (list.isEmpty()) return code;
        Set<String> dropAll = new HashSet<String>();
        Set<String> dropDupOnly = new HashSet<String>();
        for (Unnecessary u : list) {
            if ("重复 import".equals(u.reason)) dropDupOnly.add(u.fqn);
            else dropAll.add(u.fqn);
        }
        // 逐行处理，保持换行符
        String[] lines = code.split("\n", -1);
        StringBuilder sb = new StringBuilder(code.length());
        Set<String> keptExplicit = new HashSet<String>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String noCr = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
            String t = noCr.trim();
            boolean drop = false;
            if (t.startsWith("import ") && t.endsWith(";") && !t.contains(" static ")) {
                String fqn = t.substring(7, t.length() - 1).trim();
                if (!fqn.endsWith(".*")) {
                    if (dropAll.contains(fqn)) {
                        drop = true;
                    } else if (dropDupOnly.contains(fqn)) {
                        if (!keptExplicit.add(fqn)) {
                            drop = true;
                        }
                    } else {
                        keptExplicit.add(fqn);
                    }
                }
            }
            if (!drop) {
                sb.append(line);
                if (i < lines.length - 1) sb.append('\n');
            }
        }
        return sb.toString();
    }

    private static void collect(Set<String> out, String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        while (m.find()) {
            out.add(m.group(1));
        }
    }

    // ------------------------- 插入 import -------------------------

    /** 返回缺失的候选（去重、按出现顺序无关的字母序）；用于显示 */
    public static List<String> missingSummary(List<Missing> list) {
        List<String> out = new ArrayList<String>();
        for (Missing m : list) {
            out.add(m.simpleName + " → " + m.candidates.get(0));
        }
        return out;
    }

    /** 如果 code 里没有 import fqn，返回 true */
    public static boolean needsImport(String code, String fqn) {
        if (code == null) {
            return true;
        }
        Matcher m = IMPORT.matcher(code);
        while (m.find()) {
            if (m.group(1) == null && fqn.equals(m.group(2))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 把 import 行插入源码：已有 import 时插到最后一条 import 之后；否则 package 之后；否则文件最前。
     * 已经存在的 import 不会重复添加。
     */
    public static String addImports(String code, List<String> fqns) {
        if (code == null || fqns == null || fqns.isEmpty()) {
            return code;
        }
        String nl = code.contains("\r\n") ? "\r\n" : "\n";
        List<String> toAdd = new ArrayList<String>();
        for (String fqn : fqns) {
            if (fqn != null && !fqn.isEmpty() && needsImport(code, fqn) && !toAdd.contains(fqn)) {
                toAdd.add(fqn);
            }
        }
        if (toAdd.isEmpty()) {
            return code;
        }
        StringBuilder sb = new StringBuilder();
        for (String fqn : toAdd) {
            sb.append("import ").append(fqn).append(';').append(nl);
        }
        String imports = sb.toString();

        // 1) 最后一条 import 之后
        Matcher im = IMPORT.matcher(code);
        int insertAt = -1;
        while (im.find()) {
            int end = im.end();
            // 连同行尾换行一起算进插入点
            if (end < code.length() && code.charAt(end) == '\r') {
                end++;
            }
            if (end < code.length() && code.charAt(end) == '\n') {
                end++;
            }
            insertAt = end;
        }
        if (insertAt >= 0) {
            return code.substring(0, insertAt) + imports + code.substring(insertAt);
        }
        // 2) package 之后
        Matcher pm = PACKAGE.matcher(code);
        if (pm.find()) {
            int end = pm.end();
            if (end < code.length() && code.charAt(end) == '\r') {
                end++;
            }
            if (end < code.length() && code.charAt(end) == '\n') {
                end++;
            }
            return code.substring(0, end) + nl + imports + code.substring(end);
        }
        // 3) 文件最前
        return imports + code;
    }
}
