package com.javforge.app.core;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dalvik.system.DexClassLoader;

/**
 * 设备端 Java 编译内核：
 *   1) Eclipse ECJ（dex 化后通过 DexClassLoader 反射加载）把 .java 编译成 .class
 *   2) dx（同样 dex 化）把 .class 转成 classes.dex
 *   3) 由 EditorActivity 用 DexClassLoader 加载并反射调用 main(String[])
 *
 * 支持的语言级别：Java 7 语法（-source 1.7 -target 1.7），纯 Java 程序（System.out 等）。
 */
public final class JavaCompiler {

    private static final String TAG = "JavaForge";

    public static class Result {
        public boolean ok;
        public String log = "";
        public String className = "";
        public File dexDir;
        public File optDir;
        public int classCount;
    }

    private final Context app;
    private DexClassLoader toolLoader;
    private File runtimeDir;

    public JavaCompiler(Context ctx) {
        this.app = ctx.getApplicationContext();
    }

    private File runtimeDir() {
        if (runtimeDir == null) {
            runtimeDir = new File(app.getFilesDir(), "runtime");
        }
        return runtimeDir;
    }

    /** 首次使用时把 assets/compiler 里的资源释放到 files/runtime */
    public synchronized boolean prepare() {
        File dir = runtimeDir();
        if (!dir.exists() && !dir.mkdirs()) {
            return false;
        }
        String[] names = {"toolchain.zip", "core-stubs.jar"};
        for (String n : names) {
            File out = new File(dir, n);
            if (out.exists() && out.length() > 1024L) {
                continue;
            }
            InputStream in = null;
            OutputStream os = null;
            try {
                in = app.getAssets().open("compiler/" + n);
                os = new FileOutputStream(out);
                FileUtils.copyStream(in, os);
            } catch (IOException e) {
                Log.e(TAG, "释放编译资源失败: " + n, e);
                return false;
            } finally {
                closeQuietly(os);
                closeQuietly(in);
            }
        }
        return true;
    }

    private synchronized DexClassLoader toolLoader() throws IOException {
        if (toolLoader == null) {
            if (!prepare()) {
                throw new IOException("内置编译器资源释放失败");
            }
            File opt = new File(runtimeDir(), "opt");
            opt.mkdirs();
            toolLoader = new DexClassLoader(
                    new File(runtimeDir(), "toolchain.zip").getAbsolutePath(),
                    opt.getAbsolutePath(), null, JavaCompiler.class.getClassLoader());
        }
        return toolLoader;
    }

    /** 编译单个 .java 文件并转为 classes.dex；不抛异常，结果都在 Result 里 */
    public synchronized Result build(File sourceFile) {
        Result r = new Result();
        if (!prepare()) {
            r.log = "内置编译器资源释放失败（assets/compiler 缺失？）";
            return r;
        }
        if (sourceFile == null || !sourceFile.isFile()) {
            r.log = "源文件不存在";
            return r;
        }

        File buildRoot = new File(app.getFilesDir(), "build");
        FileUtils.deleteRecursive(buildRoot);
        File classesDir = new File(buildRoot, "classes");
        File dexDir = new File(buildRoot, "dex");
        File optDir = new File(buildRoot, "opt");
        classesDir.mkdirs();
        dexDir.mkdirs();
        optDir.mkdirs();

        String code;
        try {
            code = FileUtils.readText(sourceFile);
        } catch (IOException e) {
            r.log = "读取源码失败：" + e.getMessage();
            return r;
        }

        // ---------- 第 1 步：ECJ 编译 .java -> .class ----------
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        boolean compileOk;
        try {
            DexClassLoader loader = toolLoader();
            File stubs = new File(runtimeDir(), "core-stubs.jar");
            String[] ecjArgs = new String[]{
                    "-source", "1.7", "-target", "1.7",
                    "-encoding", "UTF-8",
                    "-nowarn", "-proc:none",
                    "-bootclasspath", stubs.getAbsolutePath(),
                    "-classpath", stubs.getAbsolutePath(),
                    "-d", classesDir.getAbsolutePath(),
                    sourceFile.getAbsolutePath()
            };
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

        // ---------- 第 2 步：dx 把 .class 转成 classes.dex ----------
        File outDex = new File(dexDir, "classes.dex");
        ByteArrayOutputStream dxBuf = new ByteArrayOutputStream();
        int dxResult = -1;
        Throwable dxError = null;
        PrintStream oldOut = System.out;
        PrintStream oldErr = System.err;
        try {
            PrintStream cap = new PrintStream(dxBuf, true, "UTF-8");
            System.setOut(cap);
            System.setErr(cap);
            DexClassLoader loader = toolLoader();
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
            dxResult = res instanceof Integer ? ((Integer) res).intValue() : -1;
        } catch (Throwable t) {
            dxError = t;
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
        }
        String dxLog = "";
        try {
            dxLog = dxBuf.toString("UTF-8").trim();
        } catch (IOException ignored) {
        }

        if (dxResult != 0 || dxError != null || !outDex.isFile() || outDex.length() == 0) {
            r.ok = false;
            StringBuilder sb = new StringBuilder(r.log);
            if (!dxLog.isEmpty()) {
                sb.append('\n').append(dxLog);
            }
            if (dxError != null) {
                sb.append("\nDEX 转换内部错误：").append(describe(dxError));
            }
            sb.append("\nDEX 转换失败（dx 返回 ").append(dxResult).append("）");
            r.log = sb.toString().trim();
            return r;
        }

        r.ok = true;
        if (!dxLog.isEmpty()) {
            r.log = r.log.isEmpty() ? dxLog : r.log + "\n" + dxLog;
        }
        r.dexDir = dexDir;
        r.optDir = optDir;
        r.className = resolveClassName(code, classesDir, sourceFile.getName());
        return r;
    }

    private static String describe(Throwable t) {
        Throwable c = t;
        while (c instanceof InvocationTargetException && c.getCause() != null) {
            c = c.getCause();
        }
        String msg = c.getMessage();
        return c.getClass().getName() + (msg == null ? "" : ": " + msg);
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

    /** 推断主类全限定名：优先与文件名同名的类，否则取源码里第一个 class 声明 */
    private static String resolveClassName(String code, File classesDir, String fileName) {
        String pkg = "";
        String stripped = stripComments(code);
        Matcher pm = Pattern.compile("(?m)^\\s*package\\s+([A-Za-z_][\\w.]*)\\s*;").matcher(stripped);
        if (pm.find()) {
            pkg = pm.group(1);
        }
        String pkgPath = pkg.isEmpty() ? "" : pkg.replace('.', '/') + "/";
        String base = fileName.endsWith(".java") ? fileName.substring(0, fileName.length() - 5) : fileName;
        if (new File(classesDir, pkgPath + base + ".class").isFile()) {
            return pkg.isEmpty() ? base : pkg + "." + base;
        }
        Matcher cm = Pattern.compile("\\bclass\\s+([A-Za-z_$][\\w$]*)").matcher(stripped);
        while (cm.find()) {
            String cn = cm.group(1);
            if (new File(classesDir, pkgPath + cn + ".class").isFile()) {
                return pkg.isEmpty() ? cn : pkg + "." + cn;
            }
        }
        return pkg.isEmpty() ? base : pkg + "." + base;
    }

    private static String stripComments(String code) {
        // 去掉块注释与行注释，避免把注释里的内容当成声明
        String noBlock = code.replaceAll("(?s)/\\*.*?\\*/", " ");
        String[] lines = noBlock.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            int idx = line.indexOf("//");
            if (idx >= 0) {
                // 简单处理：只有不在字符串里时才截断（够用的近似）
                int quotes = 0;
                for (int i = 0; i < idx; i++) {
                    if (line.charAt(i) == '"' && (i == 0 || line.charAt(i - 1) != '\\')) {
                        quotes++;
                    }
                }
                if (quotes % 2 == 0) {
                    line = line.substring(0, idx);
                }
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }
}
