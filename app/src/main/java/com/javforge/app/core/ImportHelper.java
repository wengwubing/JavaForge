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
                "OutOfMemoryError", "StackOverflowError", "Readable", "Appendable", "ThreadGroup"
        };
        for (String n : names) {
            JAVA_LANG.add(n);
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

    /**
     * 找出缺失的 import。
     *
     * @param code  源码
     * @param index 简单类名 → 全限定名列表（ClassIndex.addJar 生成；可为 null，此时只做结构扫描但无候选项就返回空）
     */
    public static List<Missing> findMissing(String code, Map<String, List<String>> index) {
        List<Missing> out = new ArrayList<Missing>();
        if (code == null || code.isEmpty() || index == null || index.isEmpty()) {
            return out;
        }
        String s = JavaLint.stripNoise(code, null);

        Set<String> imported = new HashSet<String>();
        boolean wildcard = false;
        Matcher im = IMPORT.matcher(s);
        while (im.find()) {
            String fqn = im.group(2);
            if (im.group(1) != null) {
                continue; // static import 不影响类型名
            }
            if (fqn.endsWith(".*")) {
                wildcard = true;
            } else {
                int dot = fqn.lastIndexOf('.');
                imported.add(dot >= 0 ? fqn.substring(dot + 1) : fqn);
            }
        }
        Set<String> declared = new HashSet<String>();
        Matcher dm = Pattern.compile("\\b(?:class|interface|enum)\\s+([A-Za-z_$][\\w$]*)").matcher(s);
        while (dm.find()) {
            declared.add(dm.group(1));
        }

        Set<String> tokens = new TreeSet<String>();
        // new X
        collect(tokens, s, "\\bnew\\s+([A-Z][A-Za-z0-9_$]*)");
        // extends / implements / throws / instanceof / catch
        collect(tokens, s, "\\b(?:extends|implements|throws|instanceof)\\s+([A-Z][A-Za-z0-9_$]*)");
        collect(tokens, s, "\\bcatch\\s*\\(\\s*(?:final\\s+)?([A-Z][A-Za-z0-9_$]*)");
        // 类型声明：Type var / Type<...> var / Type[] var
        collect(tokens, s, "(?<![\\w$.@])([A-Z][A-Za-z0-9_$]*)\\s*(?:<[^;{}()=<>]*>)?(?:\\s*\\[\\s*\\])*\\s+[a-z_$][A-Za-z0-9_$]*\\s*(?=[=;,):])");
        // 静态成员调用：Type.member（排除后面紧跟 '(' 的普通方法? 类名也可调静态方法，保留）
        collect(tokens, s, "(?<![\\w$.@])([A-Z][A-Za-z0-9_$]*)\\s*\\.");
        // 泛型实参 / 类型实参
        collect(tokens, s, "<\\s*([A-Z][A-Za-z0-9_$]*)\\s*[>,]");
        // 强转 (Type) var
        collect(tokens, s, "\\(\\s*([A-Z][A-Za-z0-9_$]*)\\s*\\)\\s*[a-z_$]");
        // 数组 Type[]
        collect(tokens, s, "(?<![\\w$.@])([A-Z][A-Za-z0-9_$]*)\\s*\\[\\s*\\]");

        for (String t : tokens) {
            if (t.length() <= 1 && Character.isUpperCase(t.charAt(0))) {
                continue; // 泛型类型参数 T/E/K/V
            }
            if (JAVA_LANG.contains(t) || imported.contains(t) || declared.contains(t)) {
                continue;
            }
            List<String> all = index.get(t);
            if (all == null || all.isEmpty()) {
                continue;
            }
            // 全大写且带下划线的一般是常量名，不是类名；除非索引里真的没有其他形式（已含在 index 中，这里只过滤带下划线的）
            if (t.indexOf('_') >= 0) {
                continue;
            }
            List<String> sorted = sortedCandidates(all);
            if (sorted.size() > 8) {
                sorted = new ArrayList<String>(sorted.subList(0, 8));
            }
            out.add(new Missing(t, sorted));
        }
        if (wildcard) {
            // 有通配符 import 时仍然给出建议（用户可自行判断），但去掉已在通配符包下的?无法判断，直接保留
        }
        return out;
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
