package com.javforge.app.core;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * IDE 级 Java 代码补全的纯 Java 实现（不依赖 Android API，可在电脑 JVM 上测试）：
 *   - MemberIndex：解析 class 文件（core-stubs.jar 的 java.* 与项目 libs/*.jar），得到每个类的字段/方法/继承关系；
 *     同时从项目源码里提取类、字段、方法（轻量文本解析）
 *   - complete()：根据光标位置给出候选：
 *       1) 成员补全：obj. / ClassName.  → 字段、方法（方法带参数签名，支持递归继承与接口方法）
 *       2) 标识符补全：关键字、局部变量/参数/字段、当前文件 import 的类、java.lang、同包类、
 *          项目源码类、classIndex 里的所有库类
 *       3) 类候选携带 importFqn：选中后由编辑器自动补 import（已在同包/java.lang/已 import/通配符覆盖时为 null）
 */
public final class JavaCompletion {

    public static final int KIND_KEYWORD = 0;
    public static final int KIND_CLASS = 1;
    public static final int KIND_METHOD = 2;
    public static final int KIND_FIELD = 3;
    public static final int KIND_VAR = 4;

    private static final Set<String> POPULAR = new HashSet<String>(Arrays.asList(
            "String", "Integer", "Long", "Double", "Float", "Boolean", "Character", "Object",
            "Math", "System", "Exception", "RuntimeException", "List", "Map", "Set", "ArrayList",
            "HashMap", "HashSet", "File", "StringBuilder", "Runnable", "Thread"));

    private static final String[] KEYWORDS = {
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
            "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
            "interface", "long", "native", "new", "package", "private", "protected", "public",
            "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
            "throw", "throws", "transient", "try", "void", "volatile", "while",
            "true", "false", "null"
    };

    private JavaCompletion() {
    }

    // ======================= 数据结构 =======================

    public static class Candidate {
        public final String label;      // 显示文本（方法带参数）
        public final String insert;     // 实际插入文本
        public final String detail;     // 右侧说明：返回类型/全限定名
        public final int kind;
        public final String importFqn;  // 非空表示选中后需要 import 这个类
        public int score = 5;            // 越小越靠前（java.lang=0 同包=1 已导入=2 通配符=3 java.*=4 其他=5 项目类=6）

        public Candidate(String label, String insert, String detail, int kind, String importFqn) {
            this.label = label;
            this.insert = insert;
            this.detail = detail;
            this.kind = kind;
            this.importFqn = importFqn;
        }
    }

    public static final class Result {
        public int replaceStart;
        public int replaceEnd;
        public final List<Candidate> candidates = new ArrayList<Candidate>();
    }

    public static final class Member {
        public String name;
        public String type;      // 字段类型或方法返回类型（简单名/数组）
        public String params;    // 方法参数显示，如 "String, int"；字段为空串
        public boolean isStatic;
        public boolean isField;
        public String owner;     // 声明它的类 FQN

        public String signature() {
            return isField ? name : name + "(" + params + ")";
        }
    }

    public static final class ClassInfo {
        public String fqn = "";
        public String simple = "";
        public String superName = "";
        public final List<String> interfaces = new ArrayList<String>();
        public final List<Member> fields = new ArrayList<Member>();
        public final List<Member> methods = new ArrayList<Member>();
    }

    // ======================= 成员索引 =======================

    public static final class MemberIndex {
        public final Map<String, ClassInfo> classes = new HashMap<String, ClassInfo>();

        public ClassInfo get(String fqn) {
            return fqn == null ? null : classes.get(fqn);
        }

        /** 解析 jar 里的全部 class 文件（自动跳过 module-info 与解析失败项） */
        public int addJar(File jar) {
            int added = 0;
            if (jar == null || !jar.isFile()) {
                return 0;
            }
            ZipFile zf = null;
            try {
                zf = new ZipFile(jar);
                Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    if (e.isDirectory()) continue;
                    String n = e.getName();
                    if (!n.endsWith(".class") || n.endsWith("module-info.class") || n.startsWith("META-INF/")) {
                        continue;
                    }
                    if (e.getSize() > 2 * 1024 * 1024) continue;
                    InputStream in = null;
                    try {
                        in = zf.getInputStream(e);
                        byte[] buf = readAll(in, (int) Math.max(64, e.getSize()));
                        ClassInfo ci = parseClass(buf);
                        if (ci != null && !ci.fqn.isEmpty()) {
                            classes.put(ci.fqn, ci);
                            added++;
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (in != null) {
                            try {
                                in.close();
                            } catch (IOException ignored) {
                            }
                        }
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

        /** 轻量文本解析项目源码：把类名加入 projectFqns/classIndex，把字段与方法加入成员索引 */
        public void addProjectSources(List<File> sourceRoots, Map<String, List<String>> classIndex, Set<String> projectFqns) {
            if (sourceRoots == null) return;
            int count = 0;
            for (File root : sourceRoots) {
                count = addProjectDir(root, classIndex, projectFqns, count);
                if (count >= 400) break;
            }
        }

        private int addProjectDir(File dir, Map<String, List<String>> classIndex, Set<String> projectFqns, int count) {
            if (dir == null || !dir.isDirectory() || count >= 400) return count;
            File[] list = dir.listFiles();
            if (list == null) return count;
            Arrays.sort(list);
            for (File f : list) {
                if (count >= 400) break;
                if (f.isDirectory()) {
                    String n = f.getName();
                    if (n.equals("build") || n.equals(".gradle") || n.equals(".git") || n.equals("test")) continue;
                    count = addProjectDir(f, classIndex, projectFqns, count);
                } else if (f.getName().endsWith(".java")) {
                    try {
                        addProjectFile(f, classIndex, projectFqns);
                    } catch (Throwable ignored) {
                    }
                    count++;
                }
            }
            return count;
        }

        private void addProjectFile(File f, Map<String, List<String>> classIndex, Set<String> projectFqns) throws IOException {
            String raw = FileUtils.readText(f);
            String s = JavaLint.stripNoise(raw, null);
            String pkg = ImportHelper.packageOf(raw);
            List<String> classNames = new ArrayList<String>();
            Matcher cm = Pattern.compile("\\b(?:class|interface|enum|record)\\s+([A-Za-z_$][\\w$]*)").matcher(s);
            while (cm.find()) {
                String cn = cm.group(1);
                if (!classNames.contains(cn)) classNames.add(cn);
            }
            if (classNames.isEmpty()) return;
            String primary = classNames.get(0);
            String base = f.getName().endsWith(".java") ? f.getName().substring(0, f.getName().length() - 5) : f.getName();
            if (classNames.contains(base)) primary = base;
            String fqn = pkg.isEmpty() ? primary : pkg + "." + primary;
            projectFqns.add(fqn);
            if (classIndex != null) {
                List<String> list = classIndex.get(primary);
                if (list == null) {
                    list = new ArrayList<String>(2);
                    classIndex.put(primary, list);
                }
                if (!list.contains(fqn)) list.add(fqn);
            }
            ClassInfo ci = new ClassInfo();
            ci.fqn = fqn;
            ci.simple = primary;
            Matcher ext = Pattern.compile("\\bclass\\s+" + Pattern.quote(primary) + "\\b[^{]*?\\bextends\\s+([A-Za-z_$][\\w$.]*)").matcher(s);
            if (ext.find()) ci.superName = ext.group(1);
            Matcher impl = Pattern.compile("\\bclass\\s+" + Pattern.quote(primary) + "\\b[^{]*?\\bimplements\\s+([^{]+)").matcher(s);
            if (impl.find()) {
                for (String p : impl.group(1).split(",")) {
                    String t = p.trim();
                    if (!t.isEmpty()) ci.interfaces.add(t);
                }
            }
            // 字段（带修饰符或顶格声明，尽量避免把方法里的局部变量当字段）
            Matcher fm = Pattern.compile("(?m)^[ \\t]{0,8}(?:(?:public|private|protected|static|final|volatile|transient)\\s+)*([A-Za-z_$][\\w$]*(?:\\s*<[^;=(){}]*>)?(?:\\s*\\[\\s*\\])*)\\s+([a-z_$][\\w$]*)\\s*(?:=[^;]*)?;").matcher(s);
            while (fm.find()) {
                String mods = fm.group(0);
                Member mem = new Member();
                mem.name = fm.group(2);
                mem.type = cleanType(fm.group(1));
                mem.params = "";
                mem.isField = true;
                mem.isStatic = mods.contains("static");
                mem.owner = fqn;
                ci.fields.add(mem);
            }
            // 方法（必须有返回类型与方法名+括号，带至少一个修饰符避免普通调用）
            Matcher mm = Pattern.compile("(?m)^[ \\t]{0,8}((?:public|protected|private|static|final|synchronized|abstract|native|default)\\s+(?:final\\s+)?)+([A-Za-z_$][\\w$]*(?:\\s*<[^;=(){}]*>)?(?:\\s*\\[\\s*\\])*)\\s+([a-zA-Z_$][\\w$]*)\\s*\\(([^)]*)\\)").matcher(s);
            while (mm.find()) {
                Member mem = new Member();
                mem.name = mm.group(3);
                mem.type = cleanType(mm.group(2));
                mem.params = simplifyParams(mm.group(4));
                mem.isField = false;
                mem.isStatic = mm.group(1).contains("static");
                mem.owner = fqn;
                ci.methods.add(mem);
            }
            classes.put(fqn, ci);
        }

        /** 返回某类型可见的全部成员（本类 + 父类 + 接口递归合并，子类优先，去重） */
        public List<Member> membersOf(String fqn) {
            LinkedHashMap<String, Member> out = new LinkedHashMap<String, Member>();
            collectMembers(fqn, out, new HashSet<String>(), 0);
            return new ArrayList<Member>(out.values());
        }

        private void collectMembers(String fqn, Map<String, Member> out, Set<String> visited, int depth) {
            if (fqn == null || fqn.isEmpty() || depth > 10 || !visited.add(fqn)) return;
            ClassInfo ci = classes.get(fqn);
            if (ci == null) return;
            for (Member f : ci.fields) {
                if (f.name.startsWith("$") || f.name.startsWith("access$")) continue;
                String key = "F:" + f.name;
                if (!out.containsKey(key)) out.put(key, f);
            }
            for (Member m : ci.methods) {
                if (m.name.startsWith("$") || m.name.startsWith("access$") || m.name.equals("main")) continue;
                String key = "M:" + m.name + "(" + m.params + ")";
                if (!out.containsKey(key)) out.put(key, m);
            }
            if (!ci.superName.isEmpty() && !ci.superName.equals("java.lang.Object")) {
                collectMembers(ci.superName, out, visited, depth + 1);
            }
            for (String itf : ci.interfaces) {
                collectMembers(itf, out, visited, depth + 1);
            }
        }
    }

    // ======================= Class 文件解析 =======================

    private static byte[] readAll(InputStream in, int hint) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(Math.max(256, Math.min(hint, 1 << 20)));
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static ClassInfo parseClass(byte[] bytes) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readInt() != 0xCAFEBABE) return null;
        in.readUnsignedShort(); // minor
        in.readUnsignedShort(); // major
        int cpCount = in.readUnsignedShort();
        String[] utf = new String[cpCount];
        int[] classNameIdx = new int[cpCount];
        for (int i = 1; i < cpCount; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1: // Utf8
                    utf[i] = in.readUTF();
                    break;
                case 3: // Integer
                case 4: // Float
                case 9: // Fieldref
                case 10: // Methodref
                case 11: // InterfaceMethodref
                case 12: // NameAndType
                case 17: // Dynamic
                case 18: // InvokeDynamic
                    skipFully(in, 4);
                    break;
                case 5: // Long
                case 6: // Double
                    skipFully(in, 8);
                    i++;
                    break;
                case 7: // Class
                    classNameIdx[i] = in.readUnsignedShort();
                    break;
                case 8: // String
                case 16: // MethodType
                case 19: // Module
                case 20: // Package
                    skipFully(in, 2);
                    break;
                case 15: // MethodHandle
                    skipFully(in, 3);
                    break;
                default:
                    return null;
            }
        }
        in.readUnsignedShort(); // access flags
        int thisClass = in.readUnsignedShort();
        int superClass = in.readUnsignedShort();
        String fqn = resolveClassName(utf, classNameIdx, thisClass);
        if (fqn.isEmpty()) return null;
        ClassInfo ci = new ClassInfo();
        ci.fqn = fqn.replace('/', '.');
        int dot = ci.fqn.lastIndexOf('.');
        ci.simple = dot >= 0 ? ci.fqn.substring(dot + 1) : ci.fqn;
        if (ci.simple.indexOf('$') >= 0) {
            return null; // 跳过匿名/内部类，避免成员混淆
        }
        String sup = resolveClassName(utf, classNameIdx, superClass);
        ci.superName = sup.isEmpty() ? "" : sup.replace('/', '.');
        int ic = in.readUnsignedShort();
        for (int i = 0; i < ic; i++) {
            int idx = in.readUnsignedShort();
            String itf = resolveClassName(utf, classNameIdx, idx);
            if (!itf.isEmpty()) ci.interfaces.add(itf.replace('/', '.'));
        }

        int fc = in.readUnsignedShort();
        for (int i = 0; i < fc; i++) {
            int access = in.readUnsignedShort();
            int nameIdx = in.readUnsignedShort();
            int descIdx = in.readUnsignedShort();
            int ac = in.readUnsignedShort();
            for (int a = 0; a < ac; a++) {
                in.readUnsignedShort();
                skipFully(in, in.readInt() & 0xFFFFFFFFL);
            }
            String name = nameIdx < utf.length ? utf[nameIdx] : null;
            String desc = descIdx < utf.length ? utf[descIdx] : null;
            if (name == null || desc == null || name.startsWith("$")) continue;
            if ((access & 0x1000) != 0) continue; // synthetic
            Member m = new Member();
            m.name = name;
            m.type = descriptorToType(desc);
            if (m.type.isEmpty()) continue;
            m.params = "";
            m.isField = true;
            m.isStatic = (access & 0x0008) != 0;
            m.owner = ci.fqn;
            ci.fields.add(m);
        }

        int mc = in.readUnsignedShort();
        for (int i = 0; i < mc; i++) {
            int access = in.readUnsignedShort();
            int nameIdx = in.readUnsignedShort();
            int descIdx = in.readUnsignedShort();
            int ac = in.readUnsignedShort();
            for (int a = 0; a < ac; a++) {
                in.readUnsignedShort();
                skipFully(in, in.readInt() & 0xFFFFFFFFL);
            }
            String name = nameIdx < utf.length ? utf[nameIdx] : null;
            String desc = descIdx < utf.length ? utf[descIdx] : null;
            if (name == null || desc == null) continue;
            if (name.startsWith("<") || name.startsWith("$") || name.startsWith("access$")) continue;
            if ((access & 0x1000) != 0 || (access & 0x0040) != 0) continue; // synthetic / bridge
            Member m = new Member();
            m.name = name;
            int close = desc.lastIndexOf(')');
            if (close < 0) continue;
            m.type = descriptorToType(desc.substring(close + 1));
            m.params = descriptorParams(desc.substring(1, close));
            if (m.type.isEmpty()) continue;
            m.isField = false;
            m.isStatic = (access & 0x0008) != 0;
            m.owner = ci.fqn;
            ci.methods.add(m);
        }
        return ci;
    }

    private static void skipFully(DataInputStream in, long n) throws IOException {
        long left = n;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped <= 0) {
                if (in.read() < 0) break;
                left--;
            } else {
                left -= skipped;
            }
        }
    }

    private static String resolveClassName(String[] utf, int[] idx, int classIndex) {
        if (classIndex <= 0 || classIndex >= idx.length) return "";
        int ni = idx[classIndex];
        if (ni <= 0 || ni >= utf.length || utf[ni] == null) return "";
        return utf[ni];
    }

    private static String descriptorToType(String desc) {
        if (desc == null || desc.isEmpty()) return "";
        int i = 0;
        StringBuilder sb = new StringBuilder();
        while (i < desc.length()) {
            char c = desc.charAt(i);
            switch (c) {
                case '[':
                    sb.append("[]");
                    i++;
                    break;
                case 'L':
                    int semi = desc.indexOf(';', i);
                    if (semi < 0) return sb.toString();
                    String cls = desc.substring(i + 1, semi).replace('/', '.');
                    int dot = cls.lastIndexOf('.');
                    sb.insert(0, dot >= 0 ? cls.substring(dot + 1) : cls);
                    i = semi + 1;
                    return sb.toString();
                case 'V': return "void";
                case 'Z': sb.insert(0, "boolean"); return sb.toString();
                case 'B': sb.insert(0, "byte"); return sb.toString();
                case 'S': sb.insert(0, "short"); return sb.toString();
                case 'C': sb.insert(0, "char"); return sb.toString();
                case 'I': sb.insert(0, "int"); return sb.toString();
                case 'J': sb.insert(0, "long"); return sb.toString();
                case 'F': sb.insert(0, "float"); return sb.toString();
                case 'D': sb.insert(0, "double"); return sb.toString();
                default: return "";
            }
        }
        return sb.toString();
    }

    private static String descriptorParams(String params) {
        if (params == null || params.isEmpty()) return "";
        List<String> list = new ArrayList<String>();
        int i = 0;
        while (i < params.length()) {
            int start = i;
            int dims = 0;
            while (i < params.length() && params.charAt(i) == '[') {
                dims++;
                i++;
            }
            if (i >= params.length()) break;
            char c = params.charAt(i);
            if (c == 'L') {
                int semi = params.indexOf(';', i);
                if (semi < 0) break;
                i = semi + 1;
            } else {
                i++;
            }
            String t = descriptorToType(params.substring(start, i));
            list.add(t.isEmpty() ? params.substring(start, i) : t);
        }
        StringBuilder out = new StringBuilder();
        for (int j = 0; j < list.size(); j++) {
            if (j > 0) out.append(", ");
            out.append(list.get(j));
        }
        return out.toString();
    }

    private static String cleanType(String t) {
        if (t == null) return "";
        String s = t.trim();
        int lt = s.indexOf('<');
        if (lt >= 0) {
            int gt = s.lastIndexOf('>');
            if (gt >= lt) s = s.substring(0, lt) + s.substring(gt + 1);
        }
        s = s.replaceAll("\\s+", "").replace("[]", "[]");
        int dot = s.lastIndexOf('.');
        if (dot >= 0 && s.indexOf('.', dot + 1) < 0) s = s.substring(dot + 1);
        return s;
    }

    private static String simplifyParams(String params) {
        if (params == null || params.trim().isEmpty()) return "";
        List<String> out = new ArrayList<String>();
        for (String p : params.split(",")) {
            String t = p.trim().replaceAll("\\bfinal\\s+", "").replaceAll("@[\\w.]+", "").trim();
            if (t.isEmpty()) continue;
            int sp = t.lastIndexOf(' ');
            String type = sp > 0 ? t.substring(0, sp).trim() : t;
            int sp2 = t.lastIndexOf('\t');
            if (sp2 > 0) type = t.substring(0, sp2).trim();
            out.add(cleanType(type));
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < out.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(out.get(i));
        }
        return sb.toString();
    }

    // ======================= 补全入口 =======================

    public static Result complete(String code, int cursor, Map<String, List<String>> classIndex,
                                  MemberIndex members, Set<String> projectFqns) {
        Result r = new Result();
        if (code == null) return r;
        if (cursor < 0) cursor = 0;
        if (cursor > code.length()) cursor = code.length();
        r.replaceStart = cursor;
        r.replaceEnd = cursor;
        Set<String> project = projectFqns == null ? new HashSet<String>() : projectFqns;

        // 当前正在输入的标识符前缀
        int p = cursor;
        while (p > 0 && isIdentPart(code.charAt(p - 1))) p--;
        String partial = code.substring(p, cursor);
        r.replaceStart = p;

        // 判断是否是成员访问：前面（可隔空白）是 '.'
        int q = p;
        while (q > 0 && Character.isWhitespace(code.charAt(q - 1))) q--;
        boolean dotted = q > 0 && code.charAt(q - 1) == '.';
        if (dotted) {
            int chainEnd = q - 1; // 指向 '.'
            int c = chainEnd;
            // 收集形如 a.b.c 的链
            List<String> segs = new ArrayList<String>();
            while (true) {
                while (c > 0 && Character.isWhitespace(code.charAt(c - 1))) c--;
                int e = c;
                while (c > 0 && isIdentPart(code.charAt(c - 1))) c--;
                if (c == e) break;
                segs.add(0, code.substring(c, e));
                int d = c;
                while (d > 0 && Character.isWhitespace(code.charAt(d - 1))) d--;
                if (d > 0 && code.charAt(d - 1) == '.') {
                    c = d - 1;
                } else {
                    break;
                }
            }
            if (!segs.isEmpty()) {
                collectMemberCandidates(code, cursor, segs, partial, classIndex, members, project, r);
                return r;
            }
        }

        // 普通标识符补全
        collectIdentifierCandidates(code, cursor, partial, classIndex, members, project, r);
        return r;
    }

    private static boolean isIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static void collectMemberCandidates(String code, int cursor, List<String> segs, String partial,
                                                Map<String, List<String>> classIndex, MemberIndex members,
                                                Set<String> project, Result r) {
        if (members == null) return;
        Map<String, String> vars = collectVarTypes(code, cursor);
        String first = segs.get(0);
        String typeFqn;
        boolean staticAccess;
        if (vars.containsKey(first)) {
            typeFqn = resolveTypeName(vars.get(first), code, classIndex, members, project);
            staticAccess = false;
        } else if ("this".equals(first)) {
            typeFqn = currentClassFqn(code, cursor, project);
            staticAccess = false;
        } else if ("super".equals(first)) {
            ClassInfo ci = members.get(currentClassFqn(code, cursor, project));
            typeFqn = ci == null ? null : ci.superName;
            staticAccess = false;
        } else {
            typeFqn = resolveTypeName(first, code, classIndex, members, project);
            staticAccess = typeFqn != null;
        }
        if (typeFqn == null) return;

        // 链式字段访问：System.out.  /  obj.field.
        for (int i = 1; i < segs.size(); i++) {
            String seg = segs.get(i);
            Member found = null;
            for (Member m : members.membersOf(typeFqn)) {
                if (m.name.equals(seg)) {
                    found = m;
                    break;
                }
            }
            if (found == null) {
                // 可能是嵌套类访问 Outer.Inner
                String nested = typeFqn + "$" + seg;
                if (members.get(nested) != null) {
                    typeFqn = nested;
                    continue;
                }
                String nested2 = typeFqn + "." + seg;
                if (members.get(nested2) != null) {
                    typeFqn = nested2;
                    continue;
                }
                return;
            }
            if (found.isField) {
                typeFqn = resolveTypeName(found.type, code, classIndex, members, project);
            } else {
                // 方法调用链（虽然没有括号，但兼容 api(). 的简易写法）这里无法拿到返回类型
                typeFqn = resolveTypeName(found.type, code, classIndex, members, project);
            }
            if (typeFqn == null) return;
            staticAccess = false; // 经过一次成员访问后拿到的是实例（字段/方法返回值），后续可以访问实例成员
        }

        List<Candidate> list = new ArrayList<Candidate>();
        String low = partial.toLowerCase(Locale.ROOT);
        for (Member m : members.membersOf(typeFqn)) {
            if (m.isStatic != staticAccess && staticAccess) {
                continue; // ClassName. 只提示静态成员
            }
            String name = m.name;
            if (!partial.isEmpty() && !name.toLowerCase(Locale.ROOT).startsWith(low)) continue;
            if (m.isField) {
                String label = name + "  :  " + m.type;
                list.add(new Candidate(label, name, (m.isStatic ? "static " : "") + m.type, KIND_FIELD, null));
            } else {
                String sig = name + "(" + m.params + ")";
                String label = sig + "  :  " + m.type;
                String insert = m.params.isEmpty() ? name + "()" : name + "(";
                list.add(new Candidate(label, insert, (m.isStatic ? "static " : "") + m.type, KIND_METHOD, null));
            }
        }
        Collections.sort(list, new Comparator<Candidate>() {
            @Override
            public int compare(Candidate a, Candidate b) {
                return a.label.toLowerCase(Locale.ROOT).compareTo(b.label.toLowerCase(Locale.ROOT));
            }
        });
        r.candidates.addAll(list);
    }

    private static void collectIdentifierCandidates(String code, int cursor, String partial,
                                                    Map<String, List<String>> classIndex, MemberIndex members,
                                                    Set<String> project, Result r) {
        String low = partial.toLowerCase(Locale.ROOT);
        Map<String, Candidate> uniq = new LinkedHashMap<String, Candidate>();
        // 1) 变量/参数/字段
        Map<String, String> vars = collectVarTypes(code, cursor);
        if (members != null) {
            String cur = currentClassFqn(code, cursor, project);
            if (cur != null) {
                for (Member m : members.membersOf(cur)) {
                    if (m.isField) vars.put(m.name, m.type);
                }
            }
        }
        for (Map.Entry<String, String> e : vars.entrySet()) {
            if (!match(e.getKey(), partial, low)) continue;
            uniq.put("V:" + e.getKey(), new Candidate(e.getKey() + "  :  " + e.getValue(), e.getKey(), e.getValue(), KIND_VAR, null));
        }
        // 2) 关键字
        for (String k : KEYWORDS) {
            if (!match(k, partial, low)) continue;
            uniq.put("K:" + k, new Candidate(k, k, "关键字", KIND_KEYWORD, null));
        }
        if (classIndex != null) {
            String pkg = ImportHelper.packageOf(code);
            Set<String> imported = new HashSet<String>();
            List<String> wildcard = new ArrayList<String>();
            Matcher im = Pattern.compile("(?m)^\\s*import\\s+(static\\s+)?([\\w.*]+)\\s*;").matcher(JavaLint.stripNoise(code, null));
            while (im.find()) {
                if (im.group(1) != null) continue;
                String fqn = im.group(2);
                if (fqn.endsWith(".*")) wildcard.add(fqn.substring(0, fqn.length() - 2));
                else {
                    int d = fqn.lastIndexOf('.');
                    imported.add(d >= 0 ? fqn.substring(d + 1) : fqn);
                }
            }
            // 3) 索引里的类（含 java.lang / java.util 等）
            for (Map.Entry<String, List<String>> e : classIndex.entrySet()) {
                String simple = e.getKey();
                if (!match(simple, partial, low)) continue;
                if (uniq.containsKey("V:" + simple)) continue;
                List<String> fqns = e.getValue();
                if (fqns == null || fqns.isEmpty()) continue;
                String best = null;
                int bestScore = Integer.MAX_VALUE;
                for (String fqn : fqns) {
                    int score = 5;
                    int dot = fqn.lastIndexOf('.');
                    String fpkg = dot > 0 ? fqn.substring(0, dot) : "";
                    if (fqn.startsWith("java.lang.")) score = 0;
                    else if (!pkg.isEmpty() && fpkg.equals(pkg)) score = 1;
                    else if (imported.contains(simple)) score = 2;
                    else if (wildcard.contains(fpkg)) score = 3;
                    else if (fqn.startsWith("java.")) score = 4;
                    if (score < bestScore) {
                        bestScore = score;
                        best = fqn;
                    }
                }
                if (best == null) continue;
                String dot = best.lastIndexOf('.') > 0 ? best.substring(0, best.lastIndexOf('.')) : "";
                boolean noImport = best.startsWith("java.lang.") || (!pkg.isEmpty() && dot.equals(pkg)) || imported.contains(simple);
                boolean wild = false;
                int bd = best.lastIndexOf('.');
                if (bd > 0 && wildcard.contains(best.substring(0, bd))) wild = true;
                String importFqn = (noImport || wild) ? null : best;
                Candidate cand = new Candidate(simple + "  :  " + best, simple, "类", KIND_CLASS, importFqn);
                cand.score = bestScore - (POPULAR.contains(simple) ? 1 : 0);
                uniq.put("C:" + simple + ":" + best, cand);
            }
            // 4) 项目源码类（即使 classIndex 里没被扫描到也给出）
            for (String fqn : project) {
                int d = fqn.lastIndexOf('.');
                String simple = d >= 0 ? fqn.substring(d + 1) : fqn;
                if (!match(simple, partial, low)) continue;
                if (uniq.containsKey("C:" + simple + ":" + fqn)) continue;
                int d2 = fqn.lastIndexOf('.');
                String fpkg = d2 > 0 ? fqn.substring(0, d2) : "";
                boolean samePkg = !pkg.isEmpty() && fpkg.equals(pkg);
                boolean importedClass = imported.contains(simple);
                String importFqn = (samePkg || importedClass) ? null : fqn;
                Candidate cand = new Candidate(simple + "  :  " + fqn, simple, "项目类", KIND_CLASS, importFqn);
                cand.score = samePkg ? 0 : (importedClass ? 2 : 6);
                uniq.put("C:" + simple + ":" + fqn, cand);
            }
        }
        List<Candidate> list = new ArrayList<Candidate>(uniq.values());
        Collections.sort(list, new Comparator<Candidate>() {
            @Override
            public int compare(Candidate a, Candidate b) {
                int pa = rank(a.kind);
                int pb = rank(b.kind);
                if (pa != pb) return pa - pb;
                if (a.score != b.score) return a.score - b.score;
                String la = a.label, lb = b.label;
                boolean ca = la.toLowerCase(Locale.ROOT).startsWith(low);
                boolean cb = lb.toLowerCase(Locale.ROOT).startsWith(low);
                if (ca != cb) return ca ? -1 : 1;
                return la.compareTo(lb);
            }
        });
        r.candidates.addAll(list);
    }



    private static int rank(int kind) {
        switch (kind) {
            case KIND_VAR: return 0;
            case KIND_CLASS: return 1;
            case KIND_KEYWORD: return 2;
            default: return 3;
        }
    }

    private static boolean match(String name, String partial, String lowPartial) {
        if (partial.isEmpty()) return true;
        return name.toLowerCase(Locale.ROOT).startsWith(lowPartial);
    }

    // ======================= 类型推断辅助 =======================

    public static Map<String, String> collectVarTypes(String code, int cursor) {
        Map<String, String> vars = new LinkedHashMap<String, String>();
        String prefix = code.substring(0, Math.max(0, Math.min(cursor, code.length())));
        String s = JavaLint.stripNoise(prefix, null);
        if (s.length() > 120000) s = s.substring(s.length() - 120000);
        // 声明 / 参数：Type name 后跟 = ; , ) 或 :
        String typePat = "(?:[A-Z][A-Za-z0-9_$]*|int|long|double|float|boolean|char|byte|short)";
        Pattern p = Pattern.compile("(?<![\\w$.])(" + typePat + "(?:\\s*<[^;{}()=<>]*>)?(?:\\s*\\[\\s*\\])*)\\s+([a-z_$][A-Za-z0-9_$]*)\\s*(?=[=;,):])");
        Matcher m = p.matcher(s);
        while (m.find()) {
            String type = cleanType(m.group(1));
            if (!type.isEmpty()) vars.put(m.group(2), type);
        }
        // for (Type x : ...) / catch (Type x) / lambda (x)
        Matcher fe = Pattern.compile("\\bfor\\s*\\(\\s*(?:final\\s+)?(" + typePat + "(?:\\s*<[^>]*>)?)\\s+([a-z_$][\\w$]*)\\s*:").matcher(s);
        while (fe.find()) vars.put(fe.group(2), cleanType(fe.group(1)));
        Matcher ce = Pattern.compile("\\bcatch\\s*\\(\\s*(?:final\\s+)?([A-Z][\\w$.]*)(?:\\s*\\|\\s*[A-Z][\\w$.]*)*\\s+([a-z_$][\\w$]*)\\s*\\)").matcher(s);
        while (ce.find()) vars.put(ce.group(2), cleanType(ce.group(1)));
        // 方法参数：名字在 ( 或 , 之前，且前面是 Type
        Matcher pa = Pattern.compile("(?<![\\w$.])(" + typePat + "(?:<[^>]*>)?)\\s+([a-z_$][\\w$]*)\\s*(?=[,)])").matcher(s);
        while (pa.find()) {
            String type = cleanType(pa.group(1));
            if (!type.isEmpty() && !vars.containsKey(pa.group(2))) vars.put(pa.group(2), type);
        }
        return vars;
    }

    private static String currentClassFqn(String code, int cursor, Set<String> project) {
        String prefix = code.substring(0, Math.max(0, Math.min(cursor, code.length())));
        Matcher cm = Pattern.compile("\\b(?:class|interface|enum|record)\\s+([A-Za-z_$][\\w$]*)").matcher(prefix);
        String cls = null;
        while (cm.find()) cls = cm.group(1);
        if (cls == null) return null;
        String pkg = ImportHelper.packageOf(code);
        String fqn = pkg.isEmpty() ? cls : pkg + "." + cls;
        return fqn;
    }

    public static String resolveTypeName(String raw, String code, Map<String, List<String>> classIndex,
                                          MemberIndex members, Set<String> project) {
        if (raw == null) return null;
        String t = cleanType(raw);
        if (t.isEmpty()) return null;
        if (t.endsWith("[]")) return null;
        if (t.indexOf('.') >= 0) {
            if (members != null && members.get(t) != null) return t;
            return t;
        }
        String s = JavaLint.stripNoise(code, null);
        Matcher im = Pattern.compile("(?m)^\\s*import\\s+([\\w.]+)\\." + Pattern.quote(t) + "\\s*;").matcher(s);
        if (im.find()) {
            return im.group(1) + "." + t;
        }
        String pkg = ImportHelper.packageOf(code);
        if (!pkg.isEmpty()) {
            String same = pkg + "." + t;
            if (project != null && project.contains(same)) return same;
            if (members != null && members.get(same) != null) return same;
            if (classIndex != null && members != null) {
                // 同包类可能不在项目源码索引里（例如手写但未扫描到），无法确定类是否存在时不贸然给同包
            }
        }
        if (members != null) {
            String jl = "java.lang." + t;
            if (members.get(jl) != null) return jl;
        }
        if (ImportHelper.isJavaLang(t)) {
            return "java.lang." + t;
        }
        if (project != null) {
            for (String pf : project) {
                int d = pf.lastIndexOf('.');
                String simple = d >= 0 ? pf.substring(d + 1) : pf;
                if (simple.equals(t)) return pf;
            }
        }
        if (classIndex != null) {
            List<String> fqns = classIndex.get(t);
            if (fqns != null && !fqns.isEmpty()) {
                List<String> sorted = ImportHelper.sortedCandidates(fqns);
                return sorted.get(0);
            }
        }
        // 类名本身就是 FQN 的末尾（比如项目外的内部类）
        if (members != null) {
            for (String fqn : members.classes.keySet()) {
                int d = fqn.lastIndexOf('.');
                String simple = d >= 0 ? fqn.substring(d + 1) : fqn;
                if (simple.equals(t)) return fqn;
            }
        }
        return null;
    }
}
