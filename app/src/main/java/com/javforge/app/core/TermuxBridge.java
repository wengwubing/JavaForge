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

/**
 * Termux 编译桥接：把应用私有工作区里的项目同步到公共共享目录，以“任务文件”形式交给
 * Termux 里的守护脚本执行真实 JDK / Gradle，并把日志与退出码回传给应用。
 *
 * 纯 Java 实现，不依赖 Android API，可在桌面 JDK 上直接做端到端测试。
 */
public final class TermuxBridge {

    public static final String VERSION = "1.5.0";

    /** 共享桥接根目录：应用（MANAGE_EXTERNAL_STORAGE）与 Termux（termux-setup-storage）都能读写 */
    public static final String DEFAULT_ROOT = "/storage/emulated/0/Download/JavaForge/bridge";

    public static final String SCRIPT_NAME = "javaforge-bridge.sh";
    public static final String HEARTBEAT_REL = "out/bridge.heartbeat";

    private static final String[] SKIP_DIRS = {
            "build", ".gradle", ".idea", "out", "captures", ".cxx", "bin"
    };

    private static final AtomicInteger SEQ = new AtomicInteger(0);

    private TermuxBridge() {
    }

    public static File root() {
        return new File(DEFAULT_ROOT);
    }

    public static void ensureDirs(File root) {
        new File(root, "jobs").mkdirs();
        new File(root, "run").mkdirs();
        new File(root, "out").mkdirs();
        new File(root, "projects").mkdirs();
    }

    public static boolean isSkippedDir(String name) {
        for (String s : SKIP_DIRS) {
            if (s.equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Termux 侧守护脚本。循环读取 jobs/*.job，执行命令，把输出实时写入 out/<id>.log，
     * 结束后写 out/<id>.done（含 exit=退出码）；每轮刷新 out/bridge.heartbeat 供应用判断在线状态。
     */
    public static String daemonScript() {
        return "#!/data/data/com.termux/files/usr/bin/bash\n"
                + "# JavaForge Termux 编译桥接守护脚本 " + VERSION + "\n"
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
                + "    log=\"$ROOT/out/$id.log\"\n"
                + "    donef=\"$ROOT/out/$id.done\"\n"
                + "    stopf=\"$ROOT/out/$id.stop\"\n"
                + "    runjob=\"$ROOT/run/$id.job\"\n"
                + "    mv \"$job\" \"$runjob\" 2>/dev/null || continue\n"
                + "    workdir=\"$(sed -n 's/^workdir=//p' \"$runjob\" | head -n1)\"\n"
                + "    b64cmd=\"$(sed -n 's/^b64cmd=//p' \"$runjob\" | head -n1)\"\n"
                + "    rm -f \"$stopf\"\n"
                + "    cmd=\"$(printf '%s' \"$b64cmd\" | base64 -d 2>/dev/null)\"\n"
                + "    { echo \"[bridge] job $id\"; echo \"[bridge] workdir: $workdir\"; echo \"[bridge] command: $cmd\"; echo \"----------------------------------------\"; } > \"$log\"\n"
                + "    ( if cd \"$workdir\" 2>/dev/null; then export PATH=\"$PREFIX/bin:$PATH\"; exec bash -c \"$cmd\"; else echo \"[bridge] 工作目录不存在: $workdir\"; exit 97; fi ) >> \"$log\" 2>&1 &\n"
                + "    pid=$!\n"
                + "    while kill -0 \"$pid\" 2>/dev/null; do\n"
                + "      if [ -f \"$stopf\" ]; then\n"
                + "        echo \"\" >> \"$log\"\n"
                + "        echo \"[bridge] 收到停止请求，正在终止编译进程...\" >> \"$log\"\n"
                + "        pkill -TERM -P \"$pid\" 2>/dev/null; kill -TERM \"$pid\" 2>/dev/null; sleep 1\n"
                + "        pkill -KILL -P \"$pid\" 2>/dev/null; kill -KILL \"$pid\" 2>/dev/null; break\n"
                + "      fi\n"
                + "      sleep 0.2\n"
                + "    done\n"
                + "    wait \"$pid\" 2>/dev/null\n"
                + "    ec=$?\n"
                + "    if [ -f \"$stopf\" ]; then ec=130; fi\n"
                + "    echo \"\" >> \"$log\"\n"
                + "    echo \"----------------------------------------\" >> \"$log\"\n"
                + "    echo \"[bridge] 结束，退出码: $ec\" >> \"$log\"\n"
                + "    printf 'id=%s\\nexit=%s\\n' \"$id\" \"$ec\" > \"$ROOT/out/$id.done.tmp\"\n"
                + "    mv \"$ROOT/out/$id.done.tmp\" \"$donef\"\n"
                + "    rm -f \"$runjob\" \"$stopf\"\n"
                + "  done\n"
                + "  sleep 0.4\n"
                + "done\n";
    }

    public static File writeScript(File root) throws IOException {
        ensureDirs(root);
        File out = new File(root, SCRIPT_NAME);
        writeText(out, daemonScript());
        return out;
    }

    public static String startCommand() {
        return "termux-setup-storage && bash " + DEFAULT_ROOT + "/" + SCRIPT_NAME;
    }

    public static boolean isOnline(File root) {
        return heartbeatAgeMs(root) <= 5000L;
    }

    public static long heartbeatAgeMs(File root) {
        File hb = new File(root, HEARTBEAT_REL);
        if (!hb.isFile()) {
            return Long.MAX_VALUE;
        }
        long age = System.currentTimeMillis() - hb.lastModified();
        return age < 0 ? 0 : age;
    }

    public static String safeProjectName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "project";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String s = sb.toString();
        if (s.equals(".") || s.equals("..")) {
            return "project";
        }
        return s;
    }

    public static File sharedProjectDir(File root, File projectDir) {
        String n = projectDir == null ? "project" : projectDir.getName();
        return new File(new File(root, "projects"), safeProjectName(n));
    }

    /** 把私有工作区里的项目镜像同步到共享目录；返回本次复制/更新的文件数。跳过 build/.gradle/.idea/out 等构建产物目录 */
    public static int syncTree(File src, File dst) throws IOException {
        if (src == null || !src.isDirectory()) {
            throw new IOException("源项目目录不存在：" + src);
        }
        if (!dst.exists() && !dst.mkdirs()) {
            throw new IOException("无法创建共享目录：" + dst);
        }
        int[] copied = {0};
        syncDir(src, dst, true, copied);
        return copied[0];
    }

    private static void syncDir(File src, File dst, boolean top, int[] copied) throws IOException {
        File[] children = src.listFiles();
        if (children == null) {
            return;
        }
        List<String> srcNames = new ArrayList<String>();
        for (File f : children) {
            String n = f.getName();
            if (n.equals(".initialized") || n.endsWith("-build.log")) {
                continue;
            }
            if (f.isDirectory() && isSkippedDir(n)) {
                continue;
            }
            srcNames.add(n);
            File target = new File(dst, n);
            if (f.isDirectory()) {
                if (!target.exists() && !target.mkdirs()) {
                    throw new IOException("无法创建目录：" + target);
                }
                syncDir(f, target, false, copied);
            } else if (f.isFile()) {
                if (target.isDirectory()) {
                    deleteRec(target);
                }
                if (!target.isFile() || target.length() != f.length()
                        || Math.abs(target.lastModified() - f.lastModified()) > 1000L) {
                    copyFile(f, target);
                    copied[0]++;
                }
            }
        }
        if (top) {
            return;
        }
        File[] olds = dst.listFiles();
        if (olds != null) {
            for (File o : olds) {
                if (o.isDirectory() && isSkippedDir(o.getName())) {
                    continue;
                }
                if (!srcNames.contains(o.getName())) {
                    deleteRec(o);
                }
            }
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        InputStream in = new FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            try { in.close(); } catch (IOException ignored) {}
            try { out.close(); } catch (IOException ignored) {}
        }
        dst.setLastModified(src.lastModified());
    }

    public static void deleteRec(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) {
                for (File c : cs) {
                    deleteRec(c);
                }
            }
        }
        f.delete();
    }

    public static boolean isGradleProject(File dir) {
        if (dir == null) {
            return false;
        }
        return new File(dir, "gradlew").isFile()
                || new File(dir, "gradlew.bat").isFile()
                || new File(dir, "build.gradle").isFile()
                || new File(dir, "build.gradle.kts").isFile()
                || new File(dir, "settings.gradle").isFile()
                || new File(dir, "settings.gradle.kts").isFile();
    }

    public static boolean hasWrapper(File dir) {
        return new File(dir, "gradlew").isFile() || new File(dir, "gradle/wrapper/gradle-wrapper.jar").isFile();
    }

    public static boolean hasAndroidPlugin(File dir) {
        if (dir == null) {
            return false;
        }
        String[] names = {"build.gradle", "build.gradle.kts", "app/build.gradle", "app/build.gradle.kts"};
        for (String n : names) {
            String t = readSmall(new File(dir, n));
            if (t.contains("com.android.application") || t.contains("com.android.library")) {
                return true;
            }
        }
        return false;
    }

    public static String defaultTask(File dir) {
        if (isGradleProject(dir)) {
            return hasAndroidPlugin(dir) ? "assembleDebug" : "build";
        }
        return "";
    }

    /** 找到入口 main 类（全限定名）：优先当前文件，其次 project.json 的 main，再扫描项目源码 */
    public static String detectMainClass(File projectDir, File currentFile) {
        if (currentFile != null && currentFile.isFile()) {
            String code = readSmall(currentFile);
            if (code.contains("static void main")) {
                String pkg = parsePackage(code);
                String base = currentFile.getName();
                if (base.endsWith(".java")) {
                    base = base.substring(0, base.length() - 5);
                }
                return pkg.isEmpty() ? base : pkg + "." + base;
            }
        }
        try {
            CompilerCore.Config cfg = CompilerCore.readConfig(projectDir);
            if (cfg != null && cfg.main != null && !cfg.main.isEmpty()) {
                return cfg.main;
            }
            if (cfg != null && cfg.source != null) {
                String m = scanForMain(new File(projectDir, cfg.source), 0);
                if (!m.isEmpty()) {
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return scanForMain(projectDir, 0);
    }

    private static String scanForMain(File dir, int depth) {
        if (dir == null || !dir.isDirectory() || depth > 10) {
            return "";
        }
        File[] fs = dir.listFiles();
        if (fs == null) {
            return "";
        }
        for (File f : fs) {
            if (f.isDirectory()) {
                if (isSkippedDir(f.getName()) || f.getName().equals(".git")) {
                    continue;
                }
                String m = scanForMain(f, depth + 1);
                if (!m.isEmpty()) {
                    return m;
                }
            } else if (f.getName().endsWith(".java")) {
                String code = readSmall(f);
                if (code.contains("static void main")) {
                    String pkg = parsePackage(code);
                    String base = f.getName().substring(0, f.getName().length() - 5);
                    return pkg.isEmpty() ? base : pkg + "." + base;
                }
            }
        }
        return "";
    }

    public static String parsePackage(String code) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?m)^\\s*package\\s+([A-Za-z_][\\w.]*)\\s*;").matcher(code);
        return m.find() ? m.group(1) : "";
    }

    /**
     * 生成默认命令：
     *  - Gradle wrapper：sh gradlew <task> --console=plain（共享存储无执行权限，必须用 sh 调起 gradlew）
     *  - 仅有 build.gradle：gradle <task> --console=plain（使用 Termux 里安装的 Gradle）
     *  - 普通 Java：javac 编译全部源码（-cp libs/*），需要运行且找到 main 时追加 java 运行
     */
    public static String buildCommand(File projectDir, File currentFile, boolean andRun, String task, String mainClass) {
        if (isGradleProject(projectDir)) {
            String t = (task == null || task.trim().isEmpty()) ? defaultTask(projectDir) : task.trim();
            String runner = hasWrapper(projectDir) ? "sh gradlew" : "gradle";
            return runner + " " + t + " --console=plain";
        }
        String main = mainClass == null ? "" : mainClass.trim();
        String cmd = "mkdir -p build/classes && find . -type f -name '*.java'"
                + " -not -path './build/*' -not -path './out/*' -not -path './.gradle/*' | sort > build/javaforge-sources.txt"
                + " && javac -encoding UTF-8 -d build/classes -cp 'libs/*' @build/javaforge-sources.txt";
        if (andRun && !main.isEmpty()) {
            cmd += " && java -cp 'build/classes:libs/*' " + main;
        }
        return cmd;
    }

    public static String expandVars(String template, File projectDir, File currentFile, String mainClass, String task) {
        if (template == null) {
            return "";
        }
        String s = template;
        String pname = projectDir == null ? "" : projectDir.getName();
        String dir = projectDir == null ? "" : projectDir.getAbsolutePath();
        String entry = currentFile == null ? "" : currentFile.getName();
        String entryPath = currentFile == null ? "" : currentFile.getAbsolutePath();
        s = s.replace("${project}", pname);
        s = s.replace("${dir}", dir);
        s = s.replace("${entry}", entry);
        s = s.replace("${entryPath}", entryPath);
        s = s.replace("${main}", mainClass == null ? "" : mainClass);
        s = s.replace("${task}", task == null ? "" : task);
        return s;
    }

    public static String envCheckCommand() {
        return "echo '== java =='; java -version 2>&1; echo; echo '== javac =='; javac -version 2>&1;"
                + " echo; echo '== gradle =='; (gradle --version 2>&1 | head -n 10) || echo '未安装 gradle';"
                + " echo; echo '== pwd =='; pwd; echo; echo '== ls =='; ls -la | head -n 30";
    }

    /** 写入 jobs/<id>.job，返回任务 id；命令以 Base64 保存，避免 shell 转义问题 */
    public static String submit(File root, String projectName, File sharedWorkdir, String command) throws IOException {
        ensureDirs(root);
        String id = "j" + System.currentTimeMillis() + "_" + SEQ.incrementAndGet();
        String b64 = Base64.getEncoder().encodeToString(command.getBytes(StandardCharsets.UTF_8));
        File tmp = new File(new File(root, "jobs"), id + ".job.tmp");
        File job = new File(new File(root, "jobs"), id + ".job");
        String content = "id=" + id + "\n"
                + "project=" + (projectName == null ? "" : projectName.replace('\n', ' ')) + "\n"
                + "workdir=" + sharedWorkdir.getAbsolutePath().replace('\n', ' ') + "\n"
                + "b64cmd=" + b64 + "\n";
        writeText(tmp, content);
        if (!tmp.renameTo(job)) {
            writeText(job, content);
            tmp.delete();
        }
        return id;
    }

    public static File logFile(File root, String id) {
        return new File(new File(root, "out"), id + ".log");
    }

    public static File doneFile(File root, String id) {
        return new File(new File(root, "out"), id + ".done");
    }

    public static Integer doneExit(File root, String id) {
        File done = doneFile(root, id);
        if (!done.isFile()) {
            return null;
        }
        String text = readSmall(done);
        String[] lines = text.split("\\r?\\n");
        for (String line : lines) {
            if (line.startsWith("exit=")) {
                try {
                    return Integer.parseInt(line.substring(5).trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return Integer.valueOf(-1);
    }

    public static void requestStop(File root, String id) {
        try {
            new File(new File(root, "out"), id + ".stop").createNewFile();
        } catch (IOException ignored) {
        }
    }

    public static String readNew(File log, long[] offset) {
        if (log == null || !log.isFile()) {
            return "";
        }
        long len = log.length();
        if (len <= offset[0]) {
            return "";
        }
        try {
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(log, "r");
            try {
                raf.seek(offset[0]);
                int want = (int) Math.min(len - offset[0], 65536);
                byte[] buf = new byte[want];
                int n = raf.read(buf);
                if (n <= 0) {
                    return "";
                }
                offset[0] += n;
                return new String(buf, 0, n, StandardCharsets.UTF_8);
            } finally {
                raf.close();
            }
        } catch (IOException e) {
            return "";
        }
    }

    public static String readSmall(File f) {
        if (f == null || !f.isFile() || f.length() > 4 * 1024 * 1024) {
            return "";
        }
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
            } finally {
                in.close();
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    public static void writeText(File f, String text) throws IOException {
        File p = f.getParentFile();
        if (p != null && !p.exists()) {
            p.mkdirs();
        }
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } finally {
            out.close();
        }
    }

    public static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
