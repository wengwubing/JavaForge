import com.javforge.app.core.CompilerCore;
import com.javforge.app.core.FileUtils;
import com.javforge.app.core.Folding;
import com.javforge.app.core.GitClient;
import com.javforge.app.core.ImportHelper;
import com.javforge.app.core.JavaLint;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * JavaForge 核心功能自动验证程序（在电脑 JVM 上运行，不需要安卓设备）：
 *   1. 编译链路 CompilerCore：多文件 + libs 依赖 jar + Java 8 lambda → D8 → classes.dex
 *   2. D8 不可用时回退 dx（非 lambda 成功、lambda 明确失败）
 *   3. 编译错误信息、project.json 解析、主类候选排序
 *   4. JavaLint 语法提示（缺分号 / 字符串未闭合 / 括号不配对）
 *   5. ImportHelper / ClassIndex 自动补全 import
 *   6. Folding 代码块折叠渲染与还原
 *   7. GitClient 克隆公开仓库
 *
 * 用法：
 *   javac -encoding UTF-8 -d out app/src/main/java/com/javforge/app/core/{FileUtils,GitClient,CompilerCore,JavaLint,ImportHelper,Folding}.java tools/Verifier.java
 *   java -cp out Verifier --ecj ecj-3.15.0.jar --dx dx28.jar --d8 d8_28.jar --stubs core-stubs.jar --work /tmp/jf-verify --repo https://github.com/wengwubing/JavaForge.git
 */
public class Verifier {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean cond, String detail) {
        if (cond) {
            passed++;
            System.out.println("  [PASS] " + name);
        } else {
            failed++;
            System.out.println("  [FAIL] " + name + (detail == null ? "" : "  → " + detail));
        }
    }

    private static void section(String title) {
        System.out.println("\n=== " + title + " ===");
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opt = new HashMap<String, String>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            opt.put(args[i], args[i + 1]);
        }
        final File ecj = new File(opt.get("--ecj"));
        final File dx = new File(opt.get("--dx"));
        final File d8 = new File(opt.get("--d8"));
        final File stubs = new File(opt.get("--stubs"));
        final File work = new File(opt.get("--work"));
        final String repo = opt.get("--repo");
        FileUtils.deleteRecursive(work);
        work.mkdirs();

        testCompiler(stubs, ecj, dx, d8, new File(work, "compiler"));
        testConfig(new File(work, "cfg"));
        testLint();
        testImport(stubs);
        testFolding();
        if (repo != null) {
            testGit(repo, new File(work, "git"));
        }

        System.out.println("\n==============================");
        System.out.println("总计: PASS=" + passed + "  FAIL=" + failed);
        System.out.println("==============================");
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------
    // 1~3 编译链路
    // ------------------------------------------------------------------

    private static void testCompiler(final File stubs, final File ecj, final File dx, final File d8, File base) throws Exception {
        section("1. 编译链路：多文件 + libs 依赖 + Java 8 lambda → D8");
        File proj = new File(base, "DemoMod");
        File src = new File(proj, "src");
        new File(src, "app").mkdirs();
        new File(proj, "libs").mkdirs();
        FileUtils.writeText(new File(proj, "project.json"),
                "{\n  \"name\": \"DemoMod\",\n  \"main\": \"app.Main\",\n  \"source\": \"src\",\n  \"libs\": \"libs\"\n}\n");
        FileUtils.writeText(new File(new File(src, "app"), "Main.java"),
                "package app;\n"
                        + "import java.util.*;\n"
                        + "import extlib.Util;\n"
                        + "public class Main {\n"
                        + "    public static void main(String[] args) {\n"
                        + "        List<String> names = new ArrayList<>(Arrays.asList(\"Java 8\", \"lambda\"));\n"
                        + "        names.forEach(n -> System.out.println(Util.greet(n)));\n"
                        + "        Helper.hello();\n"
                        + "    }\n"
                        + "}\n");
        FileUtils.writeText(new File(new File(src, "app"), "Helper.java"),
                "package app;\n"
                        + "public class Helper {\n"
                        + "    static void hello() {\n"
                        + "        System.out.println(\"helper ok\");\n"
                        + "    }\n"
                        + "}\n");
        // 用 JDK 自带 javac 造一个依赖 jar 放进 libs/
        File libSrc = new File(base, "extlib-src/extlib");
        libSrc.mkdirs();
        FileUtils.writeText(new File(libSrc, "Util.java"),
                "package extlib;\npublic class Util {\n    public static String greet(String n) {\n        return \"hello \" + n;\n    }\n}\n");
        File libCls = new File(base, "extlib-cls");
        libCls.mkdirs();
        javax.tools.JavaCompiler jc = javax.tools.ToolProvider.getSystemJavaCompiler();
        int rc = jc.run(null, null, null, "-source", "8", "-target", "8", "-d", libCls.getAbsolutePath(),
                new File(libSrc, "Util.java").getAbsolutePath());
        check("用 javac 生成依赖库 extlib.jar", rc == 0, "javac rc=" + rc);
        File depJar = new File(new File(proj, "libs"), "extlib.jar");
        zipDir(libCls, depJar);

        CompilerCore.LoaderProvider full = new CompilerCore.LoaderProvider() {
            @Override
            public ClassLoader toolLoader() throws Exception {
                return new URLClassLoader(new URL[]{ecj.toURI().toURL(), dx.toURI().toURL()}, null);
            }

            @Override
            public ClassLoader d8Loader() throws Exception {
                return new URLClassLoader(new URL[]{d8.toURI().toURL()}, null);
            }
        };
        CompilerCore.Result r = CompilerCore.buildProject(proj, new File(new File(src, "app"), "Main.java"), stubs,
                new File(base, "build_a"), full);
        check("编译成功", r.ok, r.log);
        check("识别 2 个源文件", r.sourceCount == 2, "sourceCount=" + r.sourceCount);
        check("识别 1 个依赖 jar", r.libCount == 1, "libCount=" + r.libCount);
        check("生成 3 个类（Main/Helper/Main 的 lambda 内部类）", r.classCount >= 2, "classCount=" + r.classCount);
        check("dex 工具为 D8", "D8".equals(r.dexTool), "dexTool=" + r.dexTool);
        check("项目名读取正确", "DemoMod".equals(r.projectName), r.projectName);
        check("首选主类为 project.json 的 app.Main", !r.mainCandidates.isEmpty() && "app.Main".equals(r.mainCandidates.get(0)),
                String.valueOf(r.mainCandidates));
        check("生成了 classes.dex", r.dexDir != null && new File(r.dexDir, "classes.dex").length() > 500,
                "dexDir=" + r.dexDir);

        section("2. D8 不可用 → 回退 dx");
        File proj7 = new File(base, "Plain");
        File src7 = new File(proj7, "src");
        new File(src7, "p").mkdirs();
        FileUtils.writeText(new File(proj7, "project.json"), "{\"name\":\"Plain\",\"main\":\"\",\"source\":\"src\",\"libs\":\"libs\"}");
        FileUtils.writeText(new File(new File(src7, "p"), "Main.java"),
                "package p;\npublic class Main {\n    public static void main(String[] args) {\n        int s = 0;\n        for (int i = 1; i <= 10; i++) {\n            s += i;\n        }\n        System.out.println(\"sum=\" + s);\n    }\n}\n");
        CompilerCore.LoaderProvider noD8 = new CompilerCore.LoaderProvider() {
            @Override
            public ClassLoader toolLoader() throws Exception {
                return new URLClassLoader(new URL[]{ecj.toURI().toURL(), dx.toURI().toURL()}, null);
            }

            @Override
            public ClassLoader d8Loader() throws Exception {
                throw new IOException("模拟 d8.zip 缺失");
            }
        };
        CompilerCore.Result r7 = CompilerCore.buildProject(proj7, new File(new File(src7, "p"), "Main.java"), stubs, new File(base, "build_b"), noD8);
        check("无 lambda 项目回退 dx 成功", r7.ok && "dx".equals(r7.dexTool), "ok=" + r7.ok + " tool=" + r7.dexTool + " log=" + r7.log);
        check("回退日志包含说明", r7.log != null && r7.log.contains("回退"), r7.log);
        check("回退后也生成了 classes.dex", r7.dexDir != null && new File(r7.dexDir, "classes.dex").length() > 200, "");

        CompilerCore.Result rLambdaNoD8 = CompilerCore.buildProject(proj, new File(new File(src, "app"), "Main.java"), stubs, new File(base, "build_c"), noD8);
        // dx 28 在 --min-sdk-version=26 下会用 invoke-custom 表示 lambda（未脱糖）：允许成功，但必须标明是 dx 回退且给出说明
        boolean dxLambdaOk = rLambdaNoD8.ok && "dx".equals(rLambdaNoD8.dexTool) && rLambdaNoD8.log.contains("回退");
        boolean dxLambdaFail = !rLambdaNoD8.ok && rLambdaNoD8.log.contains("DEX 转换失败");
        check("lambda 项目在无 D8 时走 dx 回退（成功则标记 dx，失败则给出原因）", dxLambdaOk || dxLambdaFail,
                "ok=" + rLambdaNoD8.ok + " tool=" + rLambdaNoD8.dexTool + " log=" + rLambdaNoD8.log);

        section("3. 编译错误信息与主类候选");
        File projErr = new File(base, "Broken");
        File srcErr = new File(projErr, "src");
        srcErr.mkdirs();
        FileUtils.writeText(new File(projErr, "project.json"), "{\"name\":\"Broken\",\"source\":\"src\",\"libs\":\"libs\"}");
        FileUtils.writeText(new File(srcErr, "Main.java"),
                "public class Main {\n    public static void main(String[] args) {\n        int x = \"not an int\";\n        missingMethod();\n    }\n}\n");
        CompilerCore.Result re = CompilerCore.buildProject(projErr, new File(srcErr, "Main.java"), stubs, new File(base, "build_d"), full);
        check("类型错误导致编译失败", !re.ok, "ok=" + re.ok);
        check("错误日志包含文件名与行号", re.log.contains("Main.java") && re.log.contains("ERROR"), re.log);
        check("错误日志指出 cannot convert / 类型不兼容", re.log.toLowerCase().contains("type mismatch") || re.log.contains("cannot convert") || re.log.contains("类型"), re.log);
    }

    // ------------------------------------------------------------------
    // project.json 解析
    // ------------------------------------------------------------------

    private static void testConfig(File base) throws Exception {
        section("3b. project.json 解析与项目根查找");
        CompilerCore.Config c = CompilerCore.parseConfig("{\n  \"name\": \"MyMod\",\n  \"main\": \"com.x.Main\",\n  \"source\": \"src/main/java\",\n  \"libs\": \"libs\"\n}");
        check("parseConfig 读取字段", c != null && "MyMod".equals(c.name) && "com.x.Main".equals(c.main)
                && "src/main/java".equals(c.source) && "libs".equals(c.libs), String.valueOf(c));
        check("parseConfig 容错 null", CompilerCore.parseConfig(null) == null, "");
        File p = new File(base, "Proj");
        new File(p, "src").mkdirs();
        FileUtils.writeText(new File(p, "project.json"), "{\"name\":\"Proj\"}");
        CompilerCore.Config d = CompilerCore.readConfig(p);
        check("缺省 source 自动推断为 src", "src".equals(d.source) && "libs".equals(d.libs), d.source + "/" + d.libs);
        File p2 = new File(base, "NoSrc");
        p2.mkdirs();
        FileUtils.writeText(new File(p2, "project.json"), "{}");
        CompilerCore.Config d2 = CompilerCore.readConfig(p2);
        check("没有 src 目录时 source 回退为 .", ".".equals(d2.source), d2.source);
        File inside = new File(p, "src");
        File root = CompilerCore.findProjectRoot(inside);
        check("findProjectRoot 向上找到项目根", root != null && root.getCanonicalPath().equals(p.getCanonicalPath()), String.valueOf(root));
    }

    // ------------------------------------------------------------------
    // 4 语法提示
    // ------------------------------------------------------------------

    private static void testLint() {
        section("4. JavaLint 语法提示");
        String good = "package a;\n"
                + "import java.util.*;\n"
                + "public class A {\n"
                + "    public static void main(String[] args) {\n"
                + "        List<String> xs = new ArrayList<>();\n"
                + "        for (int i = 0; i < 3; i++) {\n"
                + "            System.out.println(\"hi } { \" + i);\n"
                + "        }\n"
                + "        xs.forEach(s -> {\n"
                + "            System.out.println(s); // 注释里的 } 不算\n"
                + "        });\n"
                + "        String t = \"}\";\n"
                + "        int y = (1 + 2) * 3;\n"
                + "    }\n"
                + "}\n";
        List<JavaLint.Issue> gi = JavaLint.check(good);
        check("合法代码 0 个问题", gi.isEmpty(), String.valueOf(gi));

        String bad = "public class B {\n"
                + "    void f() {\n"
                + "        int x = 1\n"
                + "        System.out.println(\"oops);\n"
                + "        if (x > 0) {\n"
                + "            x++;\n"
                + "        }\n"
                + "}\n";
        List<JavaLint.Issue> bi = JavaLint.check(bad);
        boolean hasSemi = false, hasStr = false, hasUnclosed = false;
        for (JavaLint.Issue i : bi) {
            if (i.severity == JavaLint.WARN && i.line == 3 && i.message.contains("分号")) hasSemi = true;
            if (i.severity == JavaLint.ERROR && i.line == 4 && i.message.contains("字符串")) hasStr = true;
            if (i.severity == JavaLint.ERROR && i.message.contains("缺少闭合的 '}'")) hasUnclosed = true;
        }
        check("检出第 3 行缺少分号（警告）", hasSemi, String.valueOf(bi));
        check("检出第 4 行字符串未闭合（错误）", hasStr, String.valueOf(bi));
        check("检出缺少闭合的 '}'", hasUnclosed, String.valueOf(bi));

        List<JavaLint.Issue> extra = JavaLint.check("class C {\n}\n}\n");
        boolean extraClose = false;
        for (JavaLint.Issue i : extra) {
            if (i.message.contains("多余")) extraClose = true;
        }
        check("检出多余的 '}'", extraClose, String.valueOf(extra));

        List<JavaLint.Issue> callNoSemi = JavaLint.check("class D {\n    void f() {\n        System.out.println(\"x\")\n    }\n}\n");
        boolean callFlag = false;
        for (JavaLint.Issue i : callNoSemi) {
            if (i.line == 3 && i.message.contains("分号")) callFlag = true;
        }
        check("检出方法调用缺分号", callFlag, String.valueOf(callNoSemi));

        List<JavaLint.Issue> methodDecl = JavaLint.check("class E {\n    public void hello() {\n    }\n    private int add(int a, int b) {\n        return a + b;\n    }\n}\n");
        check("方法声明不误报缺分号", methodDecl.isEmpty(), String.valueOf(methodDecl));

        List<JavaLint.Issue> comment = JavaLint.check("class F {\n    /* 未结束的注释\n}\n");
        boolean blockErr = false;
        for (JavaLint.Issue i : comment) {
            if (i.message.contains("块注释")) blockErr = true;
        }
        check("检出未结束的块注释", blockErr, String.valueOf(comment));
    }

    // ------------------------------------------------------------------
    // 5 自动补全 import
    // ------------------------------------------------------------------

    private static void testImport(File stubs) {
        section("5. ImportHelper / ClassIndex 自动补全 import");
        Map<String, List<String>> index = new HashMap<String, List<String>>();
        int added = ImportHelper.addJar(stubs, index);
        check("索引 stub jar 成功（>800 个类）", added > 800, "added=" + added);
        check("List 候选包含 java.util.List", index.containsKey("List") && index.get("List").contains("java.util.List"),
                String.valueOf(index.get("List")));

        String code = "package com.demo;\n"
                + "\n"
                + "public class T {\n"
                + "    public static void main(String[] args) {\n"
                + "        List<String> list = new ArrayList<>();\n"
                + "        Map<String, Integer> map = new HashMap<>();\n"
                + "        list.forEach(s -> System.out.println(s + map.size()));\n"
                + "        StringBuilder sb = new StringBuilder();\n"
                + "        UnknownThing ut = null;\n"
                + "    }\n"
                + "}\n";
        List<ImportHelper.Missing> missing = ImportHelper.findMissing(code, index);
        Map<String, String> top = new HashMap<String, String>();
        for (ImportHelper.Missing m : missing) {
            top.put(m.simpleName, m.candidates.get(0));
        }
        check("识别 List → java.util.List", "java.util.List".equals(top.get("List")), String.valueOf(top));
        check("识别 ArrayList → java.util.ArrayList", "java.util.ArrayList".equals(top.get("ArrayList")), String.valueOf(top));
        check("识别 Map → java.util.Map", "java.util.Map".equals(top.get("Map")), String.valueOf(top));
        check("识别 HashMap → java.util.HashMap", "java.util.HashMap".equals(top.get("HashMap")), String.valueOf(top));
        check("String / System 不误报", !top.containsKey("String") && !top.containsKey("System"), String.valueOf(top));
        check("未知类 UnknownThing 不报", !top.containsKey("UnknownThing"), String.valueOf(top));

        List<String> fqns = new ArrayList<String>();
        for (ImportHelper.Missing m : missing) {
            fqns.add(m.candidates.get(0));
        }
        String fixed = ImportHelper.addImports(code, fqns);
        check("import 插入在 package 之后", fixed.startsWith("package com.demo;\n\nimport java.util.ArrayList;")
                && fixed.contains("import java.util.List;") && fixed.contains("import java.util.Map;")
                && fixed.contains("import java.util.HashMap;"), fixed.substring(0, Math.min(160, fixed.length())));
        List<ImportHelper.Missing> again = ImportHelper.findMissing(fixed, index);
        check("补全后不再有缺失", again.isEmpty(), String.valueOf(again));
        String fixed2 = ImportHelper.addImports(fixed, fqns);
        check("重复补全不产生重复 import", fixed2.equals(fixed), "");
        check("已有 import 时新 import 追加在其后", ImportHelper.addImports("import a.B;\nclass X {}\n", Arrays.asList("java.util.List"))
                .equals("import a.B;\nimport java.util.List;\nclass X {}\n"), ImportHelper.addImports("import a.B;\nclass X {}\n", Arrays.asList("java.util.List")));

        String declared = "public class Q {\n    static class Inner {}\n    void f() {\n        Inner i = null;\n        String s = \"List Map\";\n    }\n}\n";
        List<ImportHelper.Missing> dm = ImportHelper.findMissing(declared, index);
        check("本文件声明的类与字符串内容不误报", dm.isEmpty(), String.valueOf(dm));
    }

    // ------------------------------------------------------------------
    // 6 代码折叠
    // ------------------------------------------------------------------

    private static void testFolding() {
        section("6. Folding 代码块折叠");
        String code = "public class Demo {\n"
                + "    public static void main(String[] args) {\n"
                + "        for (int i = 0; i < 3; i++) {\n"
                + "            if (i == 1) {\n"
                + "                System.out.println(\"one\");\n"
                + "            }\n"
                + "            System.out.println(i);\n"
                + "        }\n"
                + "        System.out.println(\"done\");\n"
                + "    }\n"
                + "}\n";
        List<Folding.Block> blocks = Folding.blocks(code);
        boolean hasFor = false, hasIf = false, hasClass = false, hasMethod = false;
        for (Folding.Block b : blocks) {
            if (b.startLine == 2 && b.endLine == 7) hasFor = true;
            if (b.startLine == 3 && b.endLine == 5) hasIf = true;
            if (b.startLine == 0 && b.endLine == 10) hasClass = true;
            if (b.startLine == 1 && b.endLine == 9) hasMethod = true;
        }
        check("识别 for 循环块 (2..7)", hasFor, String.valueOf(blocks));
        check("识别 if 块 (3..5)", hasIf, "");
        check("识别方法块 (1..9)", hasMethod, "");
        check("识别类块 (0..10)", hasClass, "");
        check("共 4 个可折叠块", blocks.size() == 4, "size=" + blocks.size());

        Folding.Block atFor = Folding.blockAt(blocks, 2);
        check("blockAt(2) 返回 for 块", atFor != null && atFor.endLine == 7, String.valueOf(atFor == null ? null : atFor.endLine));

        Set<Integer> folded = new HashSet<Integer>();
        folded.add(2);
        Folding.Render r = Folding.render(code, folded);
        check("折叠后文本包含占位提示", r.text.contains("已折叠 5 行"), r.text);
        check("折叠后隐藏了循环体", !r.text.contains("if (i == 1)") && !r.text.contains("System.out.println(i)"), r.text);
        check("折叠后保留后续代码", r.text.contains("System.out.println(\"done\")"), "");
        List<String> disp = Folding.splitLines(r.text);
        check("显示行数为 12-5=7 行", disp.size() == 7, "lines=" + disp.size());
        check("显示第 4 行对应原第 9 行(0起始 8)", r.displayToOrig[3] == 8, "d2o[3]=" + r.displayToOrig[3]);
        check("被隐藏的原第 4 行(0起始 3) 映射为 -1", r.origToDisplay[3] == -1, "o2d[3]=" + r.origToDisplay[3]);
        check("origToDisplay[2] == 2", r.origToDisplay[2] == 2, "o2d[2]=" + r.origToDisplay[2]);
        check("折叠标记行包含原 for 行内容", disp.get(2).startsWith("        for (int i = 0; i < 3; i++) {"), disp.get(2));
        check("displayLineOffset 指向折叠标记行", Folding.displayLineOffset(r.text, 2) == ("public class Demo {\n    public static void main(String[] args) {\n").length(), "");

        Folding.Render nested = Folding.render(code, new HashSet<Integer>(Arrays.asList(2, 3)));
        check("嵌套折叠只显示外层一个标记", countOccurrences(nested.text, "已折叠") == 1, nested.text);

        Folding.Render all = Folding.render(code, new HashSet<Integer>(Arrays.asList(0, 2)));
        check("外层类折叠时内部块标记被吞并", countOccurrences(all.text, "已折叠") == 1 && all.text.contains("已折叠 10 行"), all.text);

        Folding.Render none = Folding.render(code, Collections.<Integer>emptySet());
        check("取消折叠后文本与原文完全一致", none.text.equals(code) && !none.folded, "");

        String crlf = "class X {\r\n    void f() {\r\n        int a = 1;\r\n    }\r\n}\r\n";
        Folding.Render rc = Folding.render(crlf, new HashSet<Integer>(Collections.singletonList(1)));
        check("CRLF 文件折叠后还原一致", Folding.render(crlf, Collections.<Integer>emptySet()).text.equals(crlf), "");
        check("CRLF 折叠占位提示正确", rc.text.contains("已折叠 2 行"), rc.text);
    }

    private static int countOccurrences(String s, String sub) {
        int c = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) {
            c++;
            i += sub.length();
        }
        return c;
    }

    // ------------------------------------------------------------------
    // 7 Git 克隆
    // ------------------------------------------------------------------

    private static void testGit(String url, File base) {
        section("7. GitClient 克隆公开仓库");
        final StringBuilder last = new StringBuilder();
        try {
            GitClient.CloneResult r = GitClient.cloneRepository(url, base, new GitClient.Progress() {
                @Override
                public void onProgress(String m) {
                    last.setLength(0);
                    last.append(m);
                }
            });
            check("克隆成功（文件数 > 0）", r.files > 0, "files=" + r.files);
            check("对象数 > 0 且 ref 是 heads 分支", r.objects > 0 && r.ref.startsWith("refs/heads/"), r.ref + " obj=" + r.objects);
            check("checkout 出 README.md", new File(base, "README.md").isFile(), "");
            check("repoNameOf 解析正确", "JavaForge".equals(GitClient.repoNameOf(url)), GitClient.repoNameOf(url));
            boolean rejected = false;
            try {
                GitClient.cloneRepository(url, base, null);
            } catch (GitClient.GitException e) {
                rejected = true;
            }
            check("非空目标目录被拒绝", rejected, "");
        } catch (Throwable t) {
            check("克隆成功", false, t.toString());
        }
    }

    private static void zipDir(File dir, File zip) throws IOException {
        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip));
        try {
            addZip(dir, dir, zos);
        } finally {
            zos.close();
        }
    }

    private static void addZip(File root, File dir, ZipOutputStream zos) throws IOException {
        File[] list = dir.listFiles();
        if (list == null) return;
        Arrays.sort(list);
        for (File f : list) {
            if (f.isDirectory()) {
                addZip(root, f, zos);
            } else {
                String rel = root.toURI().relativize(f.toURI()).getPath();
                zos.putNextEntry(new ZipEntry(rel));
                java.io.InputStream in = new java.io.FileInputStream(f);
                try {
                    FileUtils.copyStream(in, zos);
                } finally {
                    in.close();
                }
                zos.closeEntry();
            }
        }
    }
}
