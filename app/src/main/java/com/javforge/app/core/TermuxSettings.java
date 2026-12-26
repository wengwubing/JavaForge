package com.javforge.app.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/** 1.7.0 拆分：按项目保存的 Termux 命令设置（任务 / 构建命令 / 运行命令 / 输出目录 / 最大等待时间）。 */
public final class TermuxSettings {
    public static final String PREFS = "termux_cmd";
    public static final int DEFAULT_WAIT_SECONDS = 300;
    private TermuxSettings() {}
    private static SharedPreferences sp(Context ctx) { return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    public static String safeName(File pdir) { return TermuxBridge.safeProjectName(pdir == null ? "project" : pdir.getName()); }
    public static String taskKey(File pdir) { return "task:" + safeName(pdir); }
    public static String cmdKey(File pdir, boolean andRun) { return (andRun ? "run:" : "build:") + safeName(pdir); }
    public static String outKey(File pdir) { return "out:" + safeName(pdir); }
    public static String waitKey(File pdir) { return "wait:" + safeName(pdir); }
    public static String savedTask(Context ctx, File pdir) {
        String t = sp(ctx).getString(taskKey(pdir), "");
        if (t != null && !t.trim().isEmpty()) return t.trim();
        return TermuxBridge.defaultTask(pdir);
    }
    public static int savedWaitSeconds(Context ctx, File pdir) {
        String v = sp(ctx).getString(waitKey(pdir), "");
        if (v != null) { try { int n = Integer.parseInt(v.trim()); if (n > 0) return Math.max(5, Math.min(n, 86400)); } catch (NumberFormatException ignored) {} }
        return DEFAULT_WAIT_SECONDS;
    }
    public static String savedOutBase(Context ctx, File pdir) {
        String v = sp(ctx).getString(outKey(pdir), "");
        return v == null ? "" : v.trim();
    }
    public static String savedCommand(Context ctx, File pdir, boolean andRun) {
        SharedPreferences p = sp(ctx);
        String c = p.getString(cmdKey(pdir, andRun), "");
        if (c != null && !c.trim().isEmpty()) return c;
        String legacy = p.getString(safeName(pdir), "");
        return legacy == null ? "" : legacy;
    }
    public static void saveCommand(Context ctx, File pdir, boolean andRun, String raw, boolean isAuto, String autoCmd) {
        SharedPreferences.Editor ed = sp(ctx).edit();
        if (isAuto || raw.equals(autoCmd)) ed.remove(cmdKey(pdir, andRun)); else ed.putString(cmdKey(pdir, andRun), raw);
        ed.remove(safeName(pdir)); ed.apply();
    }
    public static void clearProject(Context ctx, File pdir) {
        sp(ctx).edit().remove(taskKey(pdir)).remove(cmdKey(pdir, false)).remove(cmdKey(pdir, true))
            .remove(outKey(pdir)).remove(waitKey(pdir)).remove(safeName(pdir)).apply();
    }
}
