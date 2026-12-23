package com.javforge.app.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 轻量级 Java 语法体检（纯 Java，可用于实时“语法提示”）：
 *   - 括号匹配：{ } ( ) [ ]
 *   - 字符串 / 字符字面量未闭合
 *   - 块注释未结束
 *   - 语句末尾可能缺少分号（启发式，只报较有把握的情况）
 */
public final class JavaLint {

    public static final int WARN = 1;
    public static final int ERROR = 2;

    private static final Set<String> NO_SEMI_KEYWORDS = new HashSet<String>(Arrays.asList(
            "if", "else", "for", "while", "do", "switch", "case", "default", "try", "catch", "finally",
            "synchronized", "class", "interface", "enum", "package", "import", "return", "throw", "break",
            "continue", "public", "private", "protected", "static", "final", "abstract", "native",
            "transient", "volatile", "strictfp", "void", "int", "long", "short", "byte", "char", "boolean",
            "float", "double", "extends", "implements", "throws", "new", "assert", "instanceof", "this",
            "super", "record", "sealed", "yield"));

    public static final class Issue {
        public final int line;     // 1 起始
        public final int col;      // 1 起始，未知为 0
        public final int severity; // WARN / ERROR
        public final String message;

        public Issue(int line, int col, int severity, String message) {
            this.line = line;
            this.col = col;
            this.severity = severity;
            this.message = message;
        }

        public String shortText() {
            return "第 " + line + " 行" + (col > 0 ? ":" + col : "") + " " + message;
        }

        @Override
        public String toString() {
            return "[" + (severity == ERROR ? "错误" : "警告") + "] " + shortText();
        }
    }

    private JavaLint() {
    }

    /**
     * 把注释、字符串、字符字面量替换成等长空格（保留换行），便于做结构分析。
     * 返回的字符串与原文长度、换行位置完全一致；同时把扫描中发现的问题加入 issues（可为 null）。
     */
    public static String stripNoise(String code, List<Issue> issues) {
        int n = code.length();
        StringBuilder out = new StringBuilder(n);
        int state = 0; // 0 普通 1 行注释 2 块注释 3 字符串 4 字符
        int line = 1;
        int col = 0;
        int litLine = 1;
        int litCol = 1;
        int commentLine = 1;
        for (int i = 0; i < n; i++) {
            char c = code.charAt(i);
            col++;
            char next = i + 1 < n ? code.charAt(i + 1) : '\0';
            if (c == '\n') {
                line++;
                col = 0;
            }
            switch (state) {
                case 0:
                    if (c == '/' && next == '/') {
                        state = 1;
                        out.append("  ");
                        i++;
                        col++;
                    } else if (c == '/' && next == '*') {
                        state = 2;
                        commentLine = line;
                        out.append("  ");
                        i++;
                        col++;
                    } else if (c == '"') {
                        state = 3;
                        litLine = line;
                        litCol = col;
                        out.append(' ');
                    } else if (c == '\'') {
                        state = 4;
                        litLine = line;
                        litCol = col;
                        out.append(' ');
                    } else {
                        out.append(c);
                    }
                    break;
                case 1:
                    if (c == '\n') {
                        state = 0;
                        out.append('\n');
                    } else {
                        out.append(' ');
                    }
                    break;
                case 2:
                    if (c == '*' && next == '/') {
                        state = 0;
                        out.append("  ");
                        i++;
                        col++;
                    } else if (c == '\n') {
                        out.append('\n');
                    } else {
                        out.append(' ');
                    }
                    break;
                case 3:
                    if (c == '\\' && i + 1 < n) {
                        out.append(' ');
                        char n2 = code.charAt(i + 1);
                        if (n2 == '\n') {
                            // 反斜杠 + 换行：字符串跨行续写，合法
                            out.append('\n');
                            line++;
                            col = 0;
                        } else {
                            out.append(' ');
                            col++;
                        }
                        i++;
                    } else if (c == '"') {
                        state = 0;
                        out.append(' ');
                    } else if (c == '\n') {
                        if (issues != null) {
                            issues.add(new Issue(litLine, litCol, ERROR, "字符串没有闭合（缺少 \" ）"));
                        }
                        state = 0;
                        out.append('\n');
                    } else {
                        out.append(' ');
                    }
                    break;
                case 4:
                    if (c == '\\' && i + 1 < n) {
                        out.append(' ');
                        out.append(' ');
                        i++;
                        col++;
                    } else if (c == '\'') {
                        state = 0;
                        out.append(' ');
                    } else if (c == '\n') {
                        if (issues != null) {
                            issues.add(new Issue(litLine, litCol, ERROR, "字符没有闭合（缺少 ' ）"));
                        }
                        state = 0;
                        out.append('\n');
                    } else {
                        out.append(' ');
                    }
                    break;
                default:
                    out.append(c);
            }
        }
        if (issues != null) {
            if (state == 2) {
                issues.add(new Issue(commentLine, 1, ERROR, "块注释没有结束（缺少 */ ）"));
            } else if (state == 3) {
                issues.add(new Issue(litLine, litCol, ERROR, "字符串没有闭合（缺少 \" ）"));
            } else if (state == 4) {
                issues.add(new Issue(litLine, litCol, ERROR, "字符没有闭合（缺少 ' ）"));
            }
        }
        return out.toString();
    }

    public static List<Issue> check(String code) {
        List<Issue> issues = new ArrayList<Issue>();
        if (code == null || code.isEmpty()) {
            return issues;
        }
        String clean = stripNoise(code, issues);

        // ---- 括号匹配 ----
        char[] openStack = new char[256];
        int[] lineStack = new int[256];
        int[] colStack = new int[256];
        int sp = 0;
        int line = 1;
        int col = 0;
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            col++;
            if (c == '\n') {
                line++;
                col = 0;
                continue;
            }
            if (c == '{' || c == '(' || c == '[') {
                if (sp == openStack.length) {
                    openStack = Arrays.copyOf(openStack, sp * 2);
                    lineStack = Arrays.copyOf(lineStack, sp * 2);
                    colStack = Arrays.copyOf(colStack, sp * 2);
                }
                openStack[sp] = c;
                lineStack[sp] = line;
                colStack[sp] = col;
                sp++;
            } else if (c == '}' || c == ')' || c == ']') {
                char match = c == '}' ? '{' : (c == ')' ? '(' : '[');
                if (sp == 0) {
                    issues.add(new Issue(line, col, ERROR, "多余的 '" + c + "'（没有对应的开括号）"));
                } else if (openStack[sp - 1] == match) {
                    sp--;
                } else {
                    issues.add(new Issue(line, col, ERROR,
                            "括号不匹配：'" + c + "' 与第 " + lineStack[sp - 1] + " 行的 '" + openStack[sp - 1] + "' 不配对"));
                    // 恢复：如果栈里更深处有匹配的开括号，弹到那里；否则只弹栈顶
                    int k = sp - 1;
                    while (k >= 0 && openStack[k] != match) {
                        k--;
                    }
                    if (k >= 0) {
                        sp = k;
                    } else {
                        sp--;
                    }
                }
            }
        }
        for (int i = 0; i < sp; i++) {
            char o = openStack[i];
            char close = o == '{' ? '}' : (o == '(' ? ')' : ']');
            issues.add(new Issue(lineStack[i], colStack[i], ERROR,
                    "缺少闭合的 '" + close + "'（这一行的 '" + o + "' 没有配对）"));
        }

        // ---- 语句末尾可能缺少分号（启发式）----
        String[] cleanLines = clean.split("\n", -1);
        String[] origLines = code.split("\n", -1);
        String prevClean = "";
        for (int idx = 0; idx < cleanLines.length && idx < origLines.length; idx++) {
            String cl = cleanLines[idx];
            String ol = origLines[idx];
            String ct = cl.trim();
            if (!ct.isEmpty()) {
                String nextClean = "";
                for (int j = idx + 1; j < cleanLines.length; j++) {
                    String t = cleanLines[j].trim();
                    if (!t.isEmpty()) {
                        nextClean = t;
                        break;
                    }
                }
                if (looksMissingSemicolon(ct, ol.trim(), prevClean, nextClean)) {
                    issues.add(new Issue(idx + 1, 0, WARN, "语句末尾可能缺少分号 ;"));
                }
                prevClean = ct;
            }
        }

        Collections.sort(issues, new Comparator<Issue>() {
            @Override
            public int compare(Issue a, Issue b) {
                if (a.line != b.line) {
                    return a.line - b.line;
                }
                return b.severity - a.severity;
            }
        });
        return issues;
    }

    private static boolean looksMissingSemicolon(String ct, String ot, String prevClean, String nextClean) {
        if (ct.isEmpty()) {
            return false;
        }
        // 下一行以运算符 / 点号 / 三元符号 / throws 等开头 → 本行是跨行语句的一部分，不判
        if (!nextClean.isEmpty()) {
            char n0 = nextClean.charAt(0);
            if (".?:+-*/%&|^,)>=<".indexOf(n0) >= 0
                    || nextClean.startsWith("throws ") || nextClean.startsWith("extends ") || nextClean.startsWith("implements ")) {
                return false;
            }
        }
        // 上一行明显是续行（以运算符/逗号/开括号结尾）时，这一行是延续，不判
        if (prevClean.endsWith("=") || prevClean.endsWith(",") || prevClean.endsWith("(") || prevClean.endsWith("+")
                || prevClean.endsWith("-") || prevClean.endsWith("&&") || prevClean.endsWith("||")
                || prevClean.endsWith("?") || prevClean.endsWith(":") || prevClean.endsWith("->")
                || prevClean.endsWith(".") || prevClean.endsWith("[")) {
            return false;
        }
        char first = ct.charAt(0);
        if (first == '@' || first == '}' || first == '{' || first == ')' || first == '.' || first == '?'
                || first == ':' || first == ',' || first == ';') {
            return false;
        }
        // 第一词
        int k = 0;
        while (k < ct.length() && (Character.isJavaIdentifierPart(ct.charAt(k)))) {
            k++;
        }
        String firstWord = ct.substring(0, k);
        if (firstWord.isEmpty()) {
            return false;
        }
        // 控制流 / 声明头等关键字开头的一律不按“缺少分号”处理
        if ("if".equals(firstWord) || "else".equals(firstWord) || "for".equals(firstWord) || "while".equals(firstWord)
                || "switch".equals(firstWord) || "catch".equals(firstWord) || "synchronized".equals(firstWord)
                || "try".equals(firstWord) || "do".equals(firstWord) || "finally".equals(firstWord)
                || "case".equals(firstWord) || "default".equals(firstWord) || "class".equals(firstWord)
                || "interface".equals(firstWord) || "enum".equals(firstWord) || "package".equals(firstWord)
                || "import".equals(firstWord) || "extends".equals(firstWord) || "implements".equals(firstWord)
                || "throws".equals(firstWord) || "new".equals(firstWord) || "this".equals(firstWord)
                || "super".equals(firstWord) || "instanceof".equals(firstWord)) {
            return false;
        }
        // 去掉字符串/字面量后被清空的部分：ct 以运算符结尾说明是续行
        char lastC = ct.charAt(ct.length() - 1);
        if (!(Character.isJavaIdentifierPart(lastC) || lastC == ')' || lastC == ']' || lastC == '>')) {
            return false;
        }
        // 明显已有结尾符（原文行尾是 ; , { } :）时不算
        if (!ot.isEmpty()) {
            char lastO = ot.charAt(ot.length() - 1);
            if (lastO == ';' || lastO == ',' || lastO == '{' || lastO == '}' || lastO == ':' || lastO == '(') {
                return false;
            }
        }
        // 续行：以运算符结尾（=、+、&&、->、?、: 等）——clean 末尾字符为这些
        if ("=+-*/%&|^!<>?:.,".indexOf(lastC) >= 0) {
            return false;
        }
        boolean assignment = hasAssignment(ct);
        boolean returnLike = "return".equals(firstWord) || "throw".equals(firstWord) || "assert".equals(firstWord)
                || "break".equals(firstWord) || "continue".equals(firstWord) || "yield".equals(firstWord);
        if (lastC == ')') {
            // 形如 foo(...) / a.b(...) 的调用语句：首词是普通标识符且不是类型声明样式
            if (!assignment && !returnLike) {
                // 跳过方法声明：[(public|private|static|final|abstract|synchronized|native|default|protected) ...] 返回类型 方法名(...)
                if (ct.matches("^(?:(?:public|private|protected|static|final|abstract|synchronized|native|default|strictfp)\\s+)*"
                        + "[A-Za-z_$][A-Za-z0-9_$<>\\[\\].]*\\s+[A-Za-z_$][A-Za-z0-9_$]*\\s*\\(.*")
                        && !ct.contains("=")) {
                    return false;
                }
                // 构造器调用 new Foo(...)：首词 new 已在关键字表里被排除了
                return true;
            }
            return assignment || returnLike;
        }
        // 以标识符 / 数字 / > / ] 结尾：只有带赋值或 return/throw 等才判（避免把多行声明误判）
        if (assignment || returnLike) {
            return true;
        }
        // 已有 ';' 吗（clean 中段有分号的不可能，因为行尾分号情况 lastC 不会是指识符——分号被包含在行尾字符里）
        return false;
    }

    /** 判断这一行是否含赋值号（排除 == != <= >= 等比较运算符） */
    private static boolean hasAssignment(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') {
                char prev = i > 0 ? s.charAt(i - 1) : '\0';
                char next = i + 1 < s.length() ? s.charAt(i + 1) : '\0';
                if (prev == '=' || next == '=' || prev == '!' || prev == '<' || prev == '>' || prev == '+' || prev == '-' || prev == '*' || prev == '/' || prev == '%') {
                    continue;
                }
                if (i > 0 && s.charAt(i - 1) == '-') {
                    continue; // ->
                }
                return true;
            }
        }
        return false;
    }
}
