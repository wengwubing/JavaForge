package com.javforge.app.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/** Termux 编译桥接：私有项目镜像同步到共享目录，任务文件交给 Termux 守护脚本执行真实 JDK/Gradle。 */
public final class TermuxBridge {
    public static final String VERSION = "1.5.2";
    public static final String DEFAULT_ROOT = "/storage/emulated/0/Download/JavaForge/bridge";
    public static final String DEFAULT_OUTPUT_ROOT = "/storage/emulated/0/Download/JavaForge/output";
    public static final String SCRIPT_NAME = "javaforge-bridge.sh";
    public static final String HEARTBEAT_REL = "out/bridge.heartbeat";
    private static final String[] SKIP_DIRS = {"build", ".gradle", ".idea", "out", "captures", ".cxx", "bin"};
    private static final AtomicInteger SEQ = new AtomicInteger(0);

    private TermuxBridge() {}
    public static File root() { return new File(DEFAULT_ROOT); }
    public static void ensureDirs(File root) {
        new File(root, "jobs").mkdirs(); new File(root, "run").mkdirs();
        new File(root, "out").mkdirs(); new File(root, "projects").mkdirs();
    }
    public static boolean isSkippedDir(String name) {
        for (String s : SKIP_DIRS) if (s.equals(name)) return true;
        return false;
    }
    public static String daemonScript() {
        return "#!/data/data/com.termux/files/usr/bin/bash\n"
            + "ROOT=\"${JAVAFORGE_BRIDGE_ROOT:-" + DEFAULT_ROOT + "}\"\n"
            + "PREFIX=\"${PREFIX:-/data/data/com.termux/files/usr}\"\n"
            + "export PATH=\"$PREFIX/bin:$PATH\"\n"
            + "export HOME=\"${HOME:-/data/data/com.termux/files/home}\"\n"
            + "mkdir -p \"$ROOT/jobs\" \"$ROOT/run\" \"$ROOT/out\" \"$ROOT/projects\" 2>/dev/null\n"
            + "while true; do\n"
            + "  date +%s > \"$ROOT/out/bridge.heartbeat.tmp\" 2>/dev/null && mv \"$ROOT/out/bridge.heartbeat.tmp\" \"$ROOT/out/bridge.heartbeat\" 2>/dev/null\n"
            + "  for job in \"$ROOT\"/jobs/*.job; do\n"
            + "    [ -e \"$job\" ] || continue\n"
            + "    id=\"$(basename \"$job\" .job)\"\n"
            + "    log=\"$ROOT/out/$id.log\"; donef=\"$ROOT/out/$id.done\"; stopf=\"$ROOT/out/$id.stop\"; runjob=\"$ROOT/run/$id.job\"\n"
            + "    mv \"$job\" \"$runjob\" 2>/dev/null || continue\n"
            + "    workdir=\"$(sed -n 's/^workdir=//p' \"$runjob\" | head -n1)\"\n"
            + "    b64cmd=\"$(sed -n 's/^b64cmd=//p' \"$runjob\" | head -n1)\"\n"
            + "    rm -f \"$stopf\"\n"
            + "    cmd=\"$(printf '%s' \"$b64cmd\" | base64 -d 2>/dev/null)\"\n"
            + "    { echo \"[bridge] job $id\"; echo \"[bridge] workdir: $workdir\"; echo \"[bridge] command: $cmd\"; echo \"----------------------------------------\"; } > \"$log\"\n"
            + "    ( if cd \"$workdir\" 2>/dev/null; then export PATH=\"$PREFIX/bin:$PATH\"; exec bash -c \"$cmd\"; else echo \"[bridge] 工作目录不存在: $workdir\"; exit 97; fi ) >> \"$log\" 2>&1 &\n"
            + "    pid=$!\n"
            + "    while kill -0 \"$pid\" 2>/dev/null; do\n"
            + "      if [ -f \"$stopf\" ]; then echo \"\" >> \"$log\"; echo \"[bridge] 收到停止请求\" >> \"$log\"; pkill -TERM -P \"$pid\" 2>/dev/null; kill -TERM \"$pid\" 2>/dev/null; sleep 1; pkill -KILL -P \"$pid\" 2>/dev/null; kill -KILL \"$pid\" 2>/dev/null; break; fi\n"
            + "      sleep 0.2\n"
            + "    done\n"
            + "    wait \"$pid\" 2>/dev/null; ec=$?\n"
            + "    if [ -f \"$stopf\" ]; then ec=130; fi\n"
            + "    echo \"\" >> \"$log\"; echo \"----------------------------------------\" >> \"$log\"; echo \"[bridge] 结束，退出码: $ec\" >> \"$log\"\n"
            + "    printf 'id=%s\\nexit=%s\\n' \"$id\" \"$ec\" > \"$ROOT/out/$id.done.tmp\"\n"
            + "    mv \"$ROOT/out/$id.done.tmp\" \"$donef\"; rm -f \"$runjob\" \"$stopf\"\n"
            + "  done\n"
            + "  sleep 0.4\n"
            + "done\n";
    }
    public static File writeScript(File root) throws IOException {
        ensureDirs(root); File out = new File(root, SCRIPT_NAME); writeText(out, daemonScript()); return out;
    }
    public static boolean isOnline(File root) { return heartbeatAgeMs(root) <= 5000L; }
    public static long heartbeatAgeMs(File root) {
        File hb = new File(root, HEARTBEAT_REL);
        if (!hb.isFile()) return Long.MAX_VALUE;
        long age = System.currentTimeMillis() - hb.lastModified();
        return age < 0 ? 0 : age;
    }
    public static String safeProjectName(String name) {
        if (name == null || name.trim().isEmpty()) return "project";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.') sb.append(c); else sb.append('_');
        }
        String s = sb.toString();
        return (s.equals(".") || s.equals("..")) ? "project" : s;
    }
    public static File sharedProjectDir(File root, File projectDir) {
        String n = projectDir == null ? "project" : projectDir.getName();
        return new File(new File(root, "projects"), safeProjectName(n));
    }
    public static int syncTree(File src, File dst) throws IOException {
        if (src == null || !src.isDirectory()) throw new IOException("源项目目录不存在：" + src);
        if (!dst.exists() && !dst.mkdirs()) throw new IOException("无法创建共享目录：" + dst);
        int[] copied = {0}; syncDir(src, dst, true, copied); return copied[0];
    }
    private static void syncDir(File src, File dst, boolean top, int[] copied) throws IOException {
        File[] children = src.listFiles(); if (children == null) return;
        List<String> srcNames = new ArrayList<String>();
        for (File f : children) {
            String n = f.getName();
            if (n.equals(".initialized") || n.endsWith("-build.log")) continue;
            if (f.isDirectory() && isSkippedDir(n)) continue;
            srcNames.add(n);
            File target = new File(dst, n);
            if (f.isDirectory()) {
                if (!target.exists() && !target.mkdirs()) throw new IOException("无法创建目录：" + target);
                syncDir(f, target, false, copied);
            } else if (f.isFile()) {
                if (target.isDirectory()) deleteRec(target);
                if (!target.isFile() || target.length() != f.length() || Math.abs(target.lastModified() - f.lastModified()) > 1000L) { copyFile(f, target); copied[0]++; }
            }
        }
        if (top) return;
        File[] olds = dst.listFiles();
        if (olds != null) for (File o : olds) {
            if (o.isDirectory() && isSkippedDir(o.getName())) continue;
            if (!srcNames.contains(o.getName())) deleteRec(o);
        }
    }
    private static void copyFile(File src, File dst) throws IOException {
        File parent = dst.getParentFile(); if (parent != null && !parent.exists()) parent.mkdirs();
        InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst);
        try { byte[] buf = new byte[32768]; int n; while ((n = in.read(buf)) > 0) out.write(buf, 0, n); out.flush(); }
        finally { try { in.close(); } catch (IOException ignored) {} try { out.close(); } catch (IOException ignored) {} }
        dst.setLastModified(src.lastModified());
    }
    public static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) { File[] cs = f.listFiles(); if (cs != null) for (File c : cs) deleteRec(c); }
        f.delete();
    }
    public static boolean isGradleProject(File dir) {
        if (dir == null) return false;
        return new File(dir, "gradlew").isFile() || new File(dir, "gradlew.bat").isFile()
            || new File(dir, "build.gradle").isFile() || new File(dir, "build.gradle.kts").isFile()
            || new File(dir, "settings.gradle").isFile() || new File(dir, "settings.gradle.kts").isFile();
    }
    public static boolean hasWrapper(File dir) {
        return new File(dir, "gradlew").isFile() || new File(dir, "gradle/wrapper/gradle-wrapper.jar").isFile();
    }
    public static boolean hasAndroidPlugin(File dir) {
        if (dir == null) return false;
        String[] names = {"build.gradle", "build.gradle.kts", "app/build.gradle", "app/build.gradle.kts"};
        for (String n : names) {
            String t = readSmall(new File(dir, n));
            if (t.contains("com.android.application") || t.contains("com.android.library")) return true;
        }
        return false;
    }
    public static String defaultTask(File dir) { return isGradleProject(dir) ? (hasAndroidPlugin(dir) ? "assembleDebug" : "build") : ""; }
    public static String detectMainClass(File projectDir, File currentFile) {
        if (currentFile != null && currentFile.isFile()) {
            String code = readSmall(currentFile);
            if (code.contains("static void main")) {
                String pkg = parsePackage(code); String base = currentFile.getName();
                if (base.endsWith(".java")) base = base.substring(0, base.length() - 5);
                return pkg.isEmpty() ? base : pkg + "." + base;
            }
        }
        try {
            CompilerCore.Config cfg = CompilerCore.readConfig(projectDir);
            if (cfg != null && cfg.main != null && !cfg.main.isEmpty()) return cfg.main;
            if (cfg != null && cfg.source != null) { String m = scanForMain(new File(projectDir, cfg.source), 0); if (!m.isEmpty()) return m; }
        } catch (Throwable ignored) {}
        return scanForMain(projectDir, 0);
    }
    private static String scanForMain(File dir, int depth) {
        if (dir == null || !dir.isDirectory() || depth > 10) return "";
        File[] fs = dir.listFiles(); if (fs == null) return "";
        for (File f : fs) {
            if (f.isDirectory()) {
                if (isSkippedDir(f.getName()) || f.getName().equals(".git")) continue;
                String m = scanForMain(f, depth + 1); if (!m.isEmpty()) return m;
            } else if (f.getName().endsWith(".java")) {
                String code = readSmall(f);
                if (code.contains("static void main")) {
                    String pkg = parsePackage(code); String base = f.getName().substring(0, f.getName().length() - 5);
                    return pkg.isEmpty() ? base : pkg + "." + base;
                }
            }
        }
        return "";
    }
    public static String parsePackage(String code) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*package\\s+([A-Za-z_][\\w.]*)\\s*;").matcher(code);
        return m.find() ? m.group(1) : "";
    }
    public static String buildCommand(File projectDir, File currentFile, boolean andRun, String task, String mainClass) {
        if (isGradleProject(projectDir)) {
            String t = (task == null || task.trim().isEmpty()) ? defaultTask(projectDir) : task.trim();
            String runner = hasWrapper(projectDir) ? "sh gradlew" : "gradle";
            return runner + " " + t + " --console=plain";
        }
        String main = mainClass == null ? "" : mainClass.trim();
        String cmd = "mkdir -p build/classes && find . -type f -name '*.java' -not -path './build/*' -not -path './out/*' -not -path './.gradle/*' | sort > build/javaforge-sources.txt"
            + " && javac -encoding UTF-8 -d build/classes -cp 'libs/*' @build/javaforge-sources.txt";
        if (andRun && !main.isEmpty()) cmd += " && java -cp 'build/classes:libs/*' " + main;
        return cmd;
    }
    public static String expandVars(String template, File projectDir, File currentFile, String mainClass, String task) {
        return expandVars(template, projectDir, currentFile, mainClass, task, "");
    }
    public static String expandVars(String template, File projectDir, File currentFile, String mainClass, String task, String outDir) {
        if (template == null) return "";
        String s = template;
        String pname = projectDir == null ? "" : projectDir.getName();
        String dir = projectDir == null ? "" : projectDir.getAbsolutePath();
        String entry = currentFile == null ? "" : currentFile.getName();
        String entryPath = currentFile == null ? "" : currentFile.getAbsolutePath();
        s = s.replace("${project}", pname); s = s.replace("${dir}", dir);
        s = s.replace("${entry}", entry); s = s.replace("${entryPath}", entryPath);
        s = s.replace("${main}", mainClass == null ? "" : mainClass);
        s = s.replace("${task}", task == null ? "" : task);
        s = s.replace("${out}", outDir == null ? "" : outDir);
        return s;
    }
    public static String envCheckCommand() {
        return "echo '== java =='; java -version 2>&1; echo; echo '== javac =='; javac -version 2>&1; echo; echo '== gradle =='; (gradle --version 2>&1 | head -n 10) || echo '未安装 gradle'; echo; echo '== pwd =='; pwd";
    }
    public static File outputDir(String projectName, String customBase) {
        String safe = safeProjectName(projectName);
        String base = customBase == null ? "" : customBase.trim();
        if (base.isEmpty()) base = DEFAULT_OUTPUT_ROOT;
        boolean hadVar = base.contains("${project}");
        base = base.replace("${project}", safe);
        if (!hadVar && !base.endsWith("/" + safe) && !base.equals(safe)) {
            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            base = base + "/" + safe;
        }
        return new File(base);
    }
    public static List<String> collectArtifacts(File sharedProject, File outDir) throws IOException {
        List<String> result = new ArrayList<String>();
        if (sharedProject == null || !sharedProject.isDirectory()) return result;
        if (!outDir.exists() && !outDir.mkdirs()) throw new IOException("无法创建输出目录：" + outDir);
        List<File> found = new ArrayList<File>();
        findArtifacts(sharedProject, 0, found);
        File classes = new File(sharedProject, "build/classes");
        if (classes.isDirectory() && found.isEmpty()) { File dst = new File(outDir, "classes"); deleteRec(dst); copyTree(classes, dst); result.add("classes/"); }
        List<String> usedNames = new ArrayList<String>();
        for (File f : found) {
            String rel = sharedProject.toPath().relativize(f.toPath()).toString().replace(File.separatorChar, '/');
            String name = f.getName();
            if (usedNames.contains(name)) name = rel.replace("/build/", "_").replace('/', '_');
            usedNames.add(name); copyFile(f, new File(outDir, name)); result.add(name);
        }
        return result;
    }
    private static void findArtifacts(File dir, int depth, List<File> out) {
        if (dir == null || !dir.isDirectory() || depth > 12) return;
        File[] fs = dir.listFiles(); if (fs == null) return;
        for (File f : fs) {
            String n = f.getName();
            if (f.isDirectory()) {
                if (n.equals(".git") || n.equals(".gradle") || n.equals(".idea") || n.equals("src") || n.equals("node_modules")) continue;
                String dirPath = dir.getAbsolutePath().replace('\\', '/');
                if (dirPath.endsWith("/build")) {
                    if (n.equals("libs") || n.equals("outputs") || n.equals("distributions")) { collectFilesUnder(f, 0, out); continue; }
                }
                if (n.equals("libs")) continue;
                findArtifacts(f, depth + 1, out);
            }
        }
    }
    private static void collectFilesUnder(File dir, int depth, List<File> out) {
        if (dir == null || !dir.isDirectory() || depth > 10) return;
        File[] fs = dir.listFiles(); if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) collectFilesUnder(f, depth + 1, out);
            else if (f.isFile()) {
                String low = f.getName().toLowerCase(Locale.ROOT);
                if (low.endsWith(".jar") || low.endsWith(".apk") || low.endsWith(".aab") || low.endsWith(".zip") || low.endsWith(".tar")) out.add(f);
            }
        }
    }
    public static void copyTree(File src, File dst) throws IOException {
        if (!dst.exists() && !dst.mkdirs()) throw new IOException("无法创建目录：" + dst);
        File[] fs = src.listFiles(); if (fs == null) return;
        for (File f : fs) { File t = new File(dst, f.getName()); if (f.isDirectory()) copyTree(f, t); else if (f.isFile()) copyFile(f, t); }
    }
    public static void copyFileTo(File src, File dst) throws IOException { if (src != null && src.isFile()) copyFile(src, dst); }
    public static String submit(File root, String projectName, File sharedWorkdir, String command) throws IOException {
        ensureDirs(root);
        String id = "j" + System.currentTimeMillis() + "_" + SEQ.incrementAndGet();
        String b64 = Base64.getEncoder().encodeToString(command.getBytes(StandardCharsets.UTF_8));
        File tmp = new File(new File(root, "jobs"), id + ".job.tmp"); File job = new File(new File(root, "jobs"), id + ".job");
        String content = "id=" + id + "\nproject=" + (projectName == null ? "" : projectName) + "\nworkdir=" + sharedWorkdir.getAbsolutePath() + "\nb64cmd=" + b64 + "\n";
        writeText(tmp, content);
        if (!tmp.renameTo(job)) { writeText(job, content); tmp.delete(); }
        return id;
    }
    public static File logFile(File root, String id) { return new File(new File(root, "out"), id + ".log"); }
    public static File doneFile(File root, String id) { return new File(new File(root, "out"), id + ".done"); }
    public static Integer doneExit(File root, String id) {
        File done = doneFile(root, id); if (!done.isFile()) return null;
        for (String line : readSmall(done).split("\\r?\\n")) {
            if (line.startsWith("exit=")) { try { return Integer.parseInt(line.substring(5).trim()); } catch (NumberFormatException ignored) {} }
        }
        return Integer.valueOf(-1);
    }
    public static void requestStop(File root, String id) { try { new File(new File(root, "out"), id + ".stop").createNewFile(); } catch (IOException ignored) {} }
    public static String readNew(File log, long[] offset) {
        if (log == null || !log.isFile()) return ""; long len = log.length(); if (len <= offset[0]) return "";
        try {
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(log, "r");
            try { raf.seek(offset[0]); int want = (int) Math.min(len - offset[0], 65536); byte[] buf = new byte[want]; int n = raf.read(buf); if (n <= 0) return ""; offset[0] += n; return new String(buf, 0, n, StandardCharsets.UTF_8); }
            finally { raf.close(); }
        } catch (IOException e) { return ""; }
    }
    public static String readSmall(File f) {
        if (f == null || !f.isFile() || f.length() > 4 * 1024 * 1024) return "";
        try { FileInputStream in = new FileInputStream(f); ByteArrayOutputStream bos = new ByteArrayOutputStream(); try { byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) > 0) bos.write(buf, 0, n); } finally { in.close(); } return new String(bos.toByteArray(), StandardCharsets.UTF_8); }
        catch (IOException e) { return ""; }
    }
    public static void writeText(File f, String text) throws IOException {
        File p = f.getParentFile(); if (p != null && !p.exists()) p.mkdirs();
        FileOutputStream out = new FileOutputStream(f);
        try { out.write(text.getBytes(StandardCharsets.UTF_8)); out.flush(); } finally { out.close(); }
    }
}
