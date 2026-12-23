package com.javforge.app.core;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

import dalvik.system.DexClassLoader;

/**
 * Android 侧的编译入口：负责释放 assets/compiler 里的编译器资源并按需创建 DexClassLoader，
 * 真正的编译逻辑在纯 Java 的 CompilerCore 中（便于在电脑上直接测试）。
 */
public final class JavaCompiler {

    private static final String TAG = "JavaForge";
    public static final String PROJECT_FILE = CompilerCore.PROJECT_FILE;

    private final Context app;
    private DexClassLoader toolLoader;
    private DexClassLoader d8Loader;
    private File runtimeDir;

    public JavaCompiler(Context ctx) {
        this.app = ctx.getApplicationContext();
    }

    public static CompilerCore.Config readConfig(File projectRoot) {
        return CompilerCore.readConfig(projectRoot);
    }

    /** 兼容旧调用：返回带 name/main/source/libs 字段的 org.json.JSONObject */
    public static org.json.JSONObject readProjectConfig(File projectRoot) {
        CompilerCore.Config c = CompilerCore.readConfig(projectRoot);
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            o.put("name", c.name);
            o.put("main", c.main);
            o.put("source", c.source);
            o.put("libs", c.libs);
        } catch (Exception ignored) {
        }
        return o;
    }

    public static File findProjectRoot(File start) {
        return CompilerCore.findProjectRoot(start);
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
        String[] names = {"toolchain.zip", "core-stubs.jar", "d8.zip"};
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
                if (!"d8.zip".equals(n)) {
                    return false;
                }
                // d8.zip 缺失不算致命错误：后面会回退到 dx
                if (out.exists()) {
                    out.delete();
                }
            } finally {
                closeQuietly(os);
                closeQuietly(in);
            }
        }
        return true;
    }

    private synchronized ClassLoader toolLoader() throws IOException {
        if (toolLoader == null) {
            File opt = new File(runtimeDir(), "opt");
            opt.mkdirs();
            toolLoader = new DexClassLoader(
                    new File(runtimeDir(), "toolchain.zip").getAbsolutePath(),
                    opt.getAbsolutePath(), null, JavaCompiler.class.getClassLoader());
        }
        return toolLoader;
    }

    private synchronized ClassLoader d8Loader() throws IOException {
        if (d8Loader == null) {
            File zip = new File(runtimeDir(), "d8.zip");
            if (!zip.isFile() || zip.length() < 1024L) {
                throw new IOException("d8.zip 不存在");
            }
            File opt = new File(runtimeDir(), "opt_d8");
            opt.mkdirs();
            d8Loader = new DexClassLoader(zip.getAbsolutePath(), opt.getAbsolutePath(), null,
                    JavaCompiler.class.getClassLoader());
        }
        return d8Loader;
    }

    /**
     * 编译整个项目。
     *
     * @param projectRoot 项目根目录（没有 project.json 时传源文件所在目录，即兼容旧的“单目录多文件”）
     * @param currentFile 当前打开的文件（用于决定首选主类，可为 null）
     */
    public synchronized CompilerCore.Result buildProject(File projectRoot, File currentFile) {
        CompilerCore.Result r = new CompilerCore.Result();
        if (!prepare()) {
            r.log = "内置编译器资源释放失败（assets/compiler 缺失？）";
            return r;
        }
        return CompilerCore.buildProject(projectRoot, currentFile,
                new File(runtimeDir(), "core-stubs.jar"),
                new File(app.getFilesDir(), "build"),
                new CompilerCore.LoaderProvider() {
                    @Override
                    public ClassLoader toolLoader() throws Exception {
                        return JavaCompiler.this.toolLoader();
                    }

                    @Override
                    public ClassLoader d8Loader() throws Exception {
                        return JavaCompiler.this.d8Loader();
                    }
                });
    }

    /** Gradle 兼容编译：源码目录与主类来自 GradleSupport.parse 的结果 */
    public synchronized CompilerCore.Result buildGradleProject(File projectRoot, File currentFile,
                                                               List<File> sourceRoots, String mainClass) {
        CompilerCore.Result r = new CompilerCore.Result();
        if (!prepare()) {
            r.log = "内置编译器资源释放失败（assets/compiler 缺失？）";
            return r;
        }
        return CompilerCore.buildGradleProject(projectRoot, currentFile,
                new File(runtimeDir(), "core-stubs.jar"),
                new File(app.getFilesDir(), "build"),
                new CompilerCore.LoaderProvider() {
                    @Override
                    public ClassLoader toolLoader() throws Exception {
                        return JavaCompiler.this.toolLoader();
                    }

                    @Override
                    public ClassLoader d8Loader() throws Exception {
                        return JavaCompiler.this.d8Loader();
                    }
                },
                sourceRoots, mainClass, projectRoot == null ? "" : projectRoot.getName());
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
