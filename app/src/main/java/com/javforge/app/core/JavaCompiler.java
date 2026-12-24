package com.javforge.app.core;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 1.6.0 起不再提供应用内 Java 编译（ECJ / D8 / dex 加载已移除），编译全部交给 Termux 里的真实 JDK / Gradle。
 * 这里只保留项目配置读取，以及为 IDE 补全 / import 判定释放 java.* 编译桩 core-stubs.jar。
 */
public final class JavaCompiler {

    private static final String TAG = "JavaForge";
    public static final String PROJECT_FILE = CompilerCore.PROJECT_FILE;

    private final Context app;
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

    /** 只释放 IDE 索引用的 core-stubs.jar（不再释放 toolchain.zip / d8.zip） */
    public synchronized boolean prepareStubs() {
        File dir = runtimeDir();
        if (!dir.exists() && !dir.mkdirs()) {
            return false;
        }
        File out = new File(dir, "core-stubs.jar");
        if (out.exists() && out.length() > 1024L) {
            return true;
        }
        InputStream in = null;
        OutputStream os = null;
        try {
            in = app.getAssets().open("compiler/core-stubs.jar");
            os = new FileOutputStream(out);
            FileUtils.copyStream(in, os);
            return true;
        } catch (IOException e) {
            Log.e(TAG, "释放 core-stubs.jar 失败", e);
            if (out.exists()) {
                out.delete();
            }
            return false;
        } finally {
            try { if (os != null) os.close(); } catch (IOException ignored) {}
            try { if (in != null) in.close(); } catch (IOException ignored) {}
        }
    }
}
