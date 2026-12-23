package com.javforge.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.javforge.app.core.CompilerCore;
import com.javforge.app.core.FileUtils;
import com.javforge.app.core.Folding;
import com.javforge.app.core.GradleSupport;
import com.javforge.app.core.ImportHelper;
import com.javforge.app.core.JavaCompletion;
import com.javforge.app.core.JavaCompiler;
import com.javforge.app.core.JavaLint;
import com.javforge.app.ui.CodeEditText;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dalvik.system.DexClassLoader;

/** 代码编辑器：行号 / 语法高亮 / 撤销重做 / 编译 / 运行 / 输出面板 */
public class EditorActivity extends Activity {

    public static final String EXTRA_PATH = "path";

    private static final int MAX_OUTPUT = 200000;

    private CodeEditText editor;
    private TextView tvName;
    private TextView tvStatus;
    private TextView tvOutput;
    private TextView tvOutTitle;
    private ScrollView svOutput;
    private TextView btnUndo;
    private TextView btnRedo;
    private TextView btnCompile;
    private TextView btnRun;
    private TextView btnStop;
    private TextView btnWrap;
    private TextView tvDiag;

    // ---- IDE 辅助功能状态 ----
    private Map<String, List<String>> classIndex;
    private boolean indexBuilding = false;
    private boolean pendingImportDialog = false;
    private boolean pendingCleanDialog = false;
    private List<JavaLint.Issue> lastIssues = new ArrayList<JavaLint.Issue>();
    private List<ImportHelper.Missing> lastMissing = new ArrayList<ImportHelper.Missing>();
    private List<ImportHelper.Unnecessary> lastUnnecessary = new ArrayList<ImportHelper.Unnecessary>();

    // ---- IDE 级别代码补全状态 ----
    private JavaCompletion.MemberIndex memberIndex;
    private final Set<String> projectFqns = new HashSet<String>();
    private PopupWindow compPopup;
    private ListView compList;
    private List<JavaCompletion.Candidate> compCandidates = new ArrayList<JavaCompletion.Candidate>();
    private int compReplaceStart = 0;
    private int compReplaceEnd = 0;
    private boolean compApplying = false;
    private final Runnable completionTask = new Runnable() {
        @Override
        public void run() {
            if (!loading && !compApplying && editor != null && !editor.isFolded()) {
                if (shouldAutoComplete()) {
                    showCompletion(false);
                }
            }
        }
    };

    private final Runnable analyzeTask = new Runnable() {
        @Override
        public void run() {
            runAnalyze();
        }
    };

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final StringBuilder output = new StringBuilder();
    private final Deque<String> undoStack = new ArrayDeque<>();
    private final Deque<String> redoStack = new ArrayDeque<>();

    private File file;
    private File projectDir;
    private String gradleLabel = "";
    private JavaCompiler compiler;
    private String lastSavedText = "";
    private String lastSnapshot = "";
    private boolean loading = false;
    private boolean wrap = true;
    private volatile boolean busy = false;
    private volatile Thread runThread;

    private final Runnable snapshotTask = new Runnable() {
        @Override
        public void run() {
            if (loading || editor.isFolded()) {
                return;
            }
            String cur = editor.getCodeText();
            if (!cur.equals(lastSnapshot)) {
                undoStack.push(lastSnapshot);
                if (undoStack.size() > 100) {
                    undoStack.removeLast();
                }
                redoStack.clear();
                lastSnapshot = cur;
                updateTitle();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String path = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_PATH);
        if (path == null) {
            finish();
            return;
        }
        file = new File(path);
        if (!file.isFile()) {
            Toast.makeText(this, "文件不存在：" + path, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        setContentView(R.layout.activity_editor);
        compiler = new JavaCompiler(this);
        projectDir = JavaCompiler.findProjectRoot(file);
        if (projectDir == null) {
            // 没有 project.json 时，向上找 Gradle 工程根（settings.gradle / gradlew / build.gradle）
            File gradleRoot = findGradleRoot(file);
            projectDir = gradleRoot != null ? gradleRoot : file.getParentFile();
        }
        gradleLabel = GradleSupport.quickLabel(projectDir);
        if (gradleLabel == null) {
            gradleLabel = "";
        }

        editor = findViewById(R.id.editor);
        tvName = findViewById(R.id.tv_name);
        tvStatus = findViewById(R.id.tv_status);
        tvOutput = findViewById(R.id.tv_output);
        tvOutTitle = findViewById(R.id.tv_out_title);
        svOutput = findViewById(R.id.sv_output);
        btnUndo = findViewById(R.id.btn_undo);
        btnRedo = findViewById(R.id.btn_redo);
        btnCompile = findViewById(R.id.btn_compile);
        btnRun = findViewById(R.id.btn_run);
        btnStop = findViewById(R.id.btn_stop);
        btnWrap = findViewById(R.id.btn_wrap);
        tvDiag = findViewById(R.id.tv_diag);

        String content;
        try {
            content = FileUtils.readText(file);
        } catch (IOException e) {
            content = "";
            Toast.makeText(this, "读取失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
        loading = true;
        editor.setText(content);
        editor.setSelection(0);
        loading = false;
        lastSavedText = content;
        lastSnapshot = content;
        wrap = true;
        editor.setWrapEnabled(true);
        btnWrap.setText("换行:开");

        editor.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (loading) {
                    return;
                }
                // 折叠状态下编辑框里是渲染文本（只读），不做快照/分析/标题更新
                if (!editor.isFolded()) {
                    ui.removeCallbacks(snapshotTask);
                    ui.postDelayed(snapshotTask, 600);
                    scheduleAnalyze();
                    if (!compApplying) {
                        ui.removeCallbacks(completionTask);
                        ui.postDelayed(completionTask, 320);
                    }
                } else {
                    hideCompletion();
                }
                updateTitle();
            }
        });

        findViewById(R.id.btn_back).setOnClickListener(v -> onBackPressed());
        findViewById(R.id.btn_save).setOnClickListener(v -> {
            if (save()) {
                toast("已保存");
            }
        });
        btnUndo.setOnClickListener(v -> doUndo());
        btnRedo.setOnClickListener(v -> doRedo());
        btnCompile.setOnClickListener(v -> startBuild(false));
        btnRun.setOnClickListener(v -> startBuild(true));
        btnStop.setOnClickListener(v -> {
            Thread t = runThread;
            if (t != null) {
                t.interrupt();
                appendOut("\n[已发送停止请求：若代码不响应中断，需要等它自己结束]\n");
            } else {
                toast("当前没有正在运行的程序");
            }
        });
        findViewById(R.id.btn_clear_out).setOnClickListener(v -> {
            output.setLength(0);
            tvOutput.setText("");
            tvOutTitle.setText("输出");
        });
        btnWrap.setOnClickListener(v -> {
            wrap = !wrap;
            editor.setWrapEnabled(wrap);
            btnWrap.setText(wrap ? "换行:开" : "换行:关");
        });

        // ---- IDE 辅助功能：语法检查 / 补全 import / 代码块折叠 / 代码补全 / 查找替换 ----
        findViewById(R.id.btn_lint).setOnClickListener(v -> runLintAndShow());
        findViewById(R.id.btn_import).setOnClickListener(v -> completeImports());
        findViewById(R.id.btn_fold).setOnClickListener(v -> toggleFoldAtCursor());
        findViewById(R.id.btn_complete).setOnClickListener(v -> showCompletion(true));
        findViewById(R.id.btn_cleanimp).setOnClickListener(v -> cleanImports());
        findViewById(R.id.btn_find).setOnClickListener(v -> showFindReplace());
        editor.setOnSelectionChangedListener(() -> {
            if (!loading && !compApplying) {
                hideCompletion();
            }
        });
        tvDiag.setOnClickListener(v -> showDiagDetails());
        editor.setOnFoldTapListener(origLine -> {
            if (!editor.toggleFoldAt(origLine)) {
                toast("这一行没有可折叠的代码块（class / 方法 / for / if 等）");
            }
        });
        editor.setOnFoldStateListener(folded -> {
            updateTitle();
            if (folded) {
                toast("已折叠 " + editor.getFoldedCount() + " 处，点行号旁的 ▸ 展开；折叠时暂不可编辑");
            }
            scheduleAnalyze();
        });

        updateTitle();
        updateBusyUi();
        startIndexBuild();
        scheduleAnalyze();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        Thread t = runThread;
        if (t != null) {
            t.interrupt();
        }
        exec.shutdownNow();
        ui.removeCallbacksAndMessages(null);
    }

    // ------------------------- 撤销 / 重做 -------------------------

    private void doUndo() {
        if (editor.isFolded()) {
            toast("请先展开折叠后再撤销");
            return;
        }
        ui.removeCallbacks(snapshotTask);
        snapshotTask.run();
        if (undoStack.isEmpty()) {
            toast("没有可撤销的操作");
            return;
        }
        String prev = undoStack.pop();
        redoStack.push(editor.getText().toString());
        applyText(prev);
    }

    private void doRedo() {
        if (editor.isFolded()) {
            toast("请先展开折叠后再重做");
            return;
        }
        if (redoStack.isEmpty()) {
            toast("没有可重做的操作");
            return;
        }
        String next = redoStack.pop();
        undoStack.push(editor.getText().toString());
        applyText(next);
    }

    private void applyText(String s) {
        loading = true;
        editor.setText(s);
        editor.setSelection(editor.getText().length());
        loading = false;
        lastSnapshot = s;
        ui.removeCallbacks(snapshotTask);
        updateTitle();
    }

    // ------------------------- 保存与标题 -------------------------

    private boolean save() {
        try {
            String text = editor.getCodeText();
            FileUtils.writeText(file, text);
            lastSavedText = text;
            updateTitle();
            return true;
        } catch (IOException e) {
            toast("保存失败：" + e.getMessage());
            return false;
        }
    }

    private void updateTitle() {
        if (file == null || tvName == null) {
            return;
        }
        boolean dirty = !editor.getCodeText().equals(lastSavedText);
        tvName.setText(file.getName() + (dirty ? " *" : "") + (editor.isFolded() ? "（已折叠 " + editor.getFoldedCount() + " 处）" : ""));
        tvStatus.setText((dirty ? "已修改 · 未保存" : "已保存 · UTF-8") + " · " + FileUtils.formatSize(file.length())
                + (new File(projectDir, JavaCompiler.PROJECT_FILE).isFile() ? " · 项目" : "")
                + (gradleLabel.isEmpty() ? "" : " · " + gradleLabel));
    }

    /** 从当前文件向上最多 8 层找 Gradle 工程根：优先含 settings.gradle(.kts) / gradlew 的目录，否则最近的 build.gradle 目录 */
    private static File findGradleRoot(File f) {
        File cur = f == null ? null : f.getParentFile();
        File nearestBuild = null;
        for (int i = 0; i < 8 && cur != null; i++) {
            if (new File(cur, "settings.gradle").isFile() || new File(cur, "settings.gradle.kts").isFile()
                    || new File(cur, "gradlew").isFile()) {
                return cur;
            }
            if (nearestBuild == null && (new File(cur, "build.gradle").isFile() || new File(cur, "build.gradle.kts").isFile())) {
                nearestBuild = cur;
            }
            cur = cur.getParentFile();
        }
        return nearestBuild;
    }

    private void workerLog(String s) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                appendOut(s);
            }
        });
    }

    /** 在构建线程执行：Gradle 工程走 GradleSupport 解析 + 依赖下载 + 兼容编译，其余走原 buildProject */
    private CompilerCore.Result buildInWorker(File pdir, File curFile) {
        if (!GradleSupport.isGradleProject(pdir)) {
            return compiler.buildProject(pdir, curFile);
        }
        final GradleSupport.Progress pg = new GradleSupport.Progress() {
            @Override
            public void onProgress(String message) {
                workerLog("[Gradle] " + message + "\n");
            }
        };
        GradleSupport.Project gp = GradleSupport.parse(pdir, pg);
        for (String note : gp.notes) {
            workerLog("[Gradle] " + note + "\n");
        }
        if (!gp.hasJavaSource()) {
            CompilerCore.Result r = new CompilerCore.Result();
            r.ok = false;
            r.log = "Gradle 兼容构建失败：没有可编译的 Java 源码目录。\n"
                    + (gp.androidOnly ? "该项目只包含 Android 插件模块（com.android.application / library），App 内没有 AGP 与 Android SDK，无法构建 APK。" : "")
                    + "请检查 settings.gradle 的 include、build.gradle 的 java 插件与 sourceSets。";
            return r;
        }
        int declared = 0;
        for (GradleSupport.Module m : gp.buildable) {
            declared += m.deps.size();
        }
        workerLog("[Gradle] 可编译模块 " + gp.buildable.size() + " 个 · 源码目录 " + gp.sourceDirs.size()
                + " 个 · 声明的 Maven 依赖 " + declared + " 个\n");
        File libsDir = new File(pdir, "libs");
        List<File> resolved = GradleSupport.resolveDependencies(gp, libsDir, pg);
        workerLog("[Gradle] 依赖就绪：" + resolved.size() + " 个 jar（位于项目 libs/）\n");
        if (!gp.resolveErrors.isEmpty()) {
            CompilerCore.Result r = new CompilerCore.Result();
            r.ok = false;
            StringBuilder sb = new StringBuilder("Gradle 兼容构建失败：以下依赖下载失败\n");
            for (String e : gp.resolveErrors) {
                sb.append("  ").append(e).append("\n");
            }
            sb.append("请检查网络连接、依赖坐标/版本是否正确，或 build.gradle 里是否声明了可访问的 maven { url ... } 仓库。");
            r.log = sb.toString();
            return r;
        }
        return compiler.buildGradleProject(pdir, curFile, gp.sourceDirs, gp.mainClass);
    }

    @Override
    public void onBackPressed() {
        if (busy) {
            toast("正在编译或运行，请等待结束或先点「停止」");
            return;
        }
        if (!editor.getCodeText().equals(lastSavedText)) {
            new AlertDialog.Builder(this)
                    .setTitle("有未保存的修改")
                    .setMessage("是否保存后退出？")
                    .setPositiveButton("保存并退出", (d, w) -> {
                        if (save()) {
                            finish();
                        }
                    })
                    .setNegativeButton("不保存", (d, w) -> finish())
                    .setNeutralButton("取消", null)
                    .show();
            return;
        }
        super.onBackPressed();
    }

    // ------------------------- 输出面板 -------------------------

    private void appendOut(String s) {
        if (s == null || s.isEmpty()) {
            return;
        }
        output.append(s);
        if (output.length() > MAX_OUTPUT) {
            output.delete(0, output.length() - MAX_OUTPUT);
            output.insert(0, "…（输出过长，仅保留最近部分）…\n");
        }
        tvOutput.setText(output.toString());
        svOutput.post(new Runnable() {
            @Override
            public void run() {
                svOutput.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    private void updateBusyUi() {
        boolean idle = !busy;
        btnCompile.setEnabled(idle);
        btnRun.setEnabled(idle);
        btnStop.setEnabled(busy);
        btnCompile.setAlpha(idle ? 1f : 0.4f);
        btnRun.setAlpha(idle ? 1f : 0.4f);
        btnStop.setAlpha(busy ? 1f : 0.4f);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ------------------------- IDE 辅助：语法提示 / 补全 import / 折叠 -------------------------

    private void scheduleAnalyze() {
        if (tvDiag == null) {
            return;
        }
        ui.removeCallbacks(analyzeTask);
        ui.postDelayed(analyzeTask, 650);
    }

    /** 实时分析：语法问题 + 缺失 import，更新提示条和错误行底色 */
    private void runAnalyze() {
        if (editor == null || tvDiag == null || loading) {
            return;
        }
        if (editor.isFolded()) {
            return;
        }
        String code = editor.getCodeText();
        if (code.length() > 200000) {
            tvDiag.setVisibility(View.GONE);
            editor.setLintLines(null);
            return;
        }
        List<JavaLint.Issue> issues = JavaLint.check(code);
        lastIssues = issues;
        int[] lines = new int[issues.size()];
        for (int i = 0; i < issues.size(); i++) {
            lines[i] = Math.max(0, issues.get(i).line - 1);
        }
        editor.setLintLines(lines);

        if (classIndex != null) {
            ImportHelper.Context ctx = codeContext(code);
            lastMissing = ImportHelper.findMissing(code, classIndex, ctx);
            lastUnnecessary = ImportHelper.findUnnecessaryImports(code, ctx);
        } else {
            lastMissing = new ArrayList<ImportHelper.Missing>();
            lastUnnecessary = new ArrayList<ImportHelper.Unnecessary>();
            startIndexBuild();
        }

        StringBuilder sb = new StringBuilder();
        if (!issues.isEmpty()) {
            JavaLint.Issue first = issues.get(0);
            sb.append(first.severity == JavaLint.ERROR ? "✘ " : "⚠ ")
                    .append(issues.size()).append(" 个语法问题：第 ").append(first.line).append(" 行 ")
                    .append(first.message);
        }
        if (lastMissing != null && !lastMissing.isEmpty()) {
            if (sb.length() > 0) {
                sb.append("   |   ");
            }
            sb.append("未导入：");
            for (int i = 0; i < lastMissing.size() && i < 5; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(lastMissing.get(i).simpleName);
            }
            if (lastMissing.size() > 5) {
                sb.append(" …");
            }
            sb.append("（点此补全）");
        }
        if (lastUnnecessary != null && !lastUnnecessary.isEmpty()) {
            if (sb.length() > 0) {
                sb.append("   |   ");
            }
            sb.append("可清理 ").append(lastUnnecessary.size()).append(" 个多余 import");
        }
        if (sb.length() == 0) {
            tvDiag.setVisibility(View.GONE);
        } else {
            tvDiag.setText(sb.toString());
            tvDiag.setVisibility(View.VISIBLE);
        }
    }

    /** “语法检查”按钮：立即检查，把结果输出到下方输出面板 */
    private void runLintAndShow() {
        String code = editor.getCodeText();
        List<JavaLint.Issue> issues = JavaLint.check(code);
        lastIssues = issues;
        int[] lines = new int[issues.size()];
        for (int i = 0; i < issues.size(); i++) {
            lines[i] = Math.max(0, issues.get(i).line - 1);
        }
        editor.setLintLines(lines);
        appendOut("\n▶ 语法检查（" + file.getName() + "）\n");
        if (issues.isEmpty()) {
            appendOut("✔ 未发现明显语法问题\n");
        } else {
            for (JavaLint.Issue i : issues) {
                appendOut("  " + i.toString() + "\n");
            }
        }
        tvOutTitle.setText("输出 · 语法检查");
        if (classIndex == null) {
            startIndexBuild();
        }
        ui.removeCallbacks(analyzeTask);
        runAnalyze();
    }

    /** 后台索引 java.* 编译桩和项目 libs/*.jar 里的类，用于补全 import（只在打开编辑器后建一次） */
    private void startIndexBuild() {
        if (classIndex != null || indexBuilding) {
            return;
        }
        indexBuilding = true;
        final File stubs = new File(getFilesDir(), "runtime/core-stubs.jar");
        final List<File> jars = new ArrayList<File>();
        final List<File> sourceRoots = new ArrayList<File>();
        String srcRel = "src";
        try {
            CompilerCore.Config cfg = CompilerCore.readConfig(projectDir);
            srcRel = cfg.source;
            File libsDir = new File(projectDir, cfg.libs);
            File[] fs = libsDir.isDirectory() ? libsDir.listFiles() : null;
            if (fs != null) {
                for (File f : fs) {
                    if (f.isFile() && f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                        jars.add(f);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            File s1 = new File(projectDir, srcRel);
            if (s1.isDirectory()) sourceRoots.add(s1);
            File s2 = new File(projectDir, "app/src/main/java");
            if (s2.isDirectory() && !sourceRoots.contains(s2)) sourceRoots.add(s2);
            File s3 = new File(projectDir, "src/main/java");
            if (s3.isDirectory() && !sourceRoots.contains(s3)) sourceRoots.add(s3);
            if (sourceRoots.isEmpty() && projectDir != null && projectDir.isDirectory()) {
                sourceRoots.add(projectDir); // 单文件/平铺目录工程：扫描当前目录下的 .java
            }
            if (file != null && file.getParentFile() != null) {
                File fp = file.getParentFile();
                boolean covered = false;
                for (File r : sourceRoots) {
                    if (fp.getAbsolutePath().startsWith(r.getAbsolutePath())) {
                        covered = true;
                        break;
                    }
                }
                if (!covered) sourceRoots.add(fp);
            }
        } catch (Throwable ignored) {
        }
        new Thread(() -> {
            final Map<String, List<String>> idx = new HashMap<String, List<String>>();
            final JavaCompletion.MemberIndex mi = new JavaCompletion.MemberIndex();
            final Set<String> projFqns = new HashSet<String>();
            try {
                if (!stubs.isFile()) {
                    compiler.prepare();
                }
                if (stubs.isFile()) {
                    ImportHelper.addJar(stubs, idx);
                    mi.addJar(stubs);
                }
                for (File j : jars) {
                    ImportHelper.addJar(j, idx);
                    mi.addJar(j);
                }
                mi.addProjectSources(sourceRoots, idx, projFqns);
            } catch (Throwable ignored) {
            }
            ui.post(() -> {
                classIndex = idx;
                memberIndex = mi;
                projectFqns.clear();
                projectFqns.addAll(projFqns);
                indexBuilding = false;
                if (pendingImportDialog) {
                    pendingImportDialog = false;
                    completeImports();
                } else if (pendingCleanDialog) {
                    pendingCleanDialog = false;
                    cleanImports();
                } else {
                    scheduleAnalyze();
                }
            });
        }, "import-index").start();
    }

    /** “补全 import”：列出缺失的类与候选全限定名，勾选后插入 import */
    private void completeImports() {
        if (editor.isFolded()) {
            toast("请先展开折叠后再补全 import");
            return;
        }
        if (classIndex == null) {
            pendingImportDialog = true;
            startIndexBuild();
            toast("正在索引类库（java.* 与 libs/*.jar），马上就好…");
            return;
        }
        String code = editor.getCodeText();
        final List<ImportHelper.Missing> missing = ImportHelper.findMissing(code, classIndex, codeContext(code));
        if (missing.isEmpty()) {
            toast("没有发现需要补全的 import");
            return;
        }
        final String[] labels = new String[missing.size()];
        final boolean[] checked = new boolean[missing.size()];
        for (int i = 0; i < missing.size(); i++) {
            ImportHelper.Missing m = missing.get(i);
            checked[i] = true;
            labels[i] = m.simpleName + " → import " + m.candidates.get(0) + ";"
                    + (m.candidates.size() > 1 ? "（另有 " + (m.candidates.size() - 1) + " 个同名类）" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle("补全 import（取消勾选不需要的）")
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("补全", (d, w) -> {
                    List<String> fqns = new ArrayList<String>();
                    for (int i = 0; i < missing.size(); i++) {
                        if (checked[i]) {
                            fqns.add(missing.get(i).candidates.get(0));
                        }
                    }
                    if (fqns.isEmpty()) {
                        return;
                    }
                    String before = code;
                    String after = ImportHelper.addImports(before, fqns);
                    if (after.equals(before)) {
                        toast("无需修改");
                        return;
                    }
                    applyCodeText(after, 0);
                    toast("已补全 " + fqns.size() + " 个 import");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    /** 当前源码的 import 判定上下文：包名 + 项目源码类 FQN（同包/项目内类可省略 import） */
    private ImportHelper.Context codeContext(String code) {
        ImportHelper.Context ctx = new ImportHelper.Context(ImportHelper.packageOf(code));
        ctx.projectFqns.addAll(projectFqns);
        return ctx;
    }

    // ------------------------- IDE：清理多余 import -------------------------

    private void cleanImports() {
        if (editor.isFolded()) {
            toast("请先展开折叠后再清理 import");
            return;
        }
        if (classIndex == null) {
            pendingCleanDialog = true;
            startIndexBuild();
            toast("正在索引类库，马上就好…");
            return;
        }
        final String code = editor.getCodeText();
        final ImportHelper.Context ctx = codeContext(code);
        final List<ImportHelper.Unnecessary> list = ImportHelper.findUnnecessaryImports(code, ctx);
        if (list.isEmpty()) {
            toast("没有发现可以安全删除的 import（java.lang / 同包 / 重复 / 被通配符覆盖 / 与类同名）");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (ImportHelper.Unnecessary u : list) {
            sb.append("  • import ").append(u.fqn).append(";\n      ").append(u.reason).append("\n");
        }
        new AlertDialog.Builder(this)
                .setTitle("可清理 " + list.size() + " 个多余 import")
                .setMessage("以下 import 可以安全删除（不影响编译）：\n\n" + sb.toString().trim())
                .setPositiveButton("全部清理", (d, w) -> {
                    String cleaned = ImportHelper.removeUnnecessaryImports(code, ctx);
                    if (cleaned.equals(code)) {
                        toast("无需修改");
                        return;
                    }
                    int removed = code.length() - cleaned.length();
                    int sel = Math.max(0, editor.getSelectionStart() - removed);
                    applyCodeText(cleaned, sel);
                    toast("已清理 " + list.size() + " 个多余 import");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------- IDE：Java 代码补全 -------------------------

    private boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private boolean shouldAutoComplete() {
        if (editor == null || editor.isFolded()) return false;
        int sel = editor.getSelectionStart();
        if (sel < 0 || sel != editor.getSelectionEnd() || sel == 0) return false;
        String code = editor.getCodeText();
        if (sel > code.length()) return false;
        char c = code.charAt(sel - 1);
        if (c == '.') return true;
        if (isIdentChar(c)) {
            int p = sel;
            while (p > 0 && isIdentChar(code.charAt(p - 1))) p--;
            return sel - p >= 2;
        }
        return false;
    }

    private void hideCompletion() {
        if (compPopup != null && compPopup.isShowing()) {
            try {
                compPopup.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    private void showCompletion(boolean manual) {
        if (editor == null) return;
        if (editor.isFolded()) {
            if (manual) toast("请先展开折叠后再使用代码补全");
            return;
        }
        if (classIndex == null || memberIndex == null) {
            if (manual) {
                startIndexBuild();
                toast("正在索引类库与项目源码，请稍后再点一次补全…");
            }
            return;
        }
        int cur = editor.getSelectionStart();
        if (cur < 0 || cur != editor.getSelectionEnd()) {
            if (manual) toast("请先取消选区，把光标放在要补全的位置");
            return;
        }
        String code = editor.getCodeText();
        if (cur > code.length()) cur = code.length();
        JavaCompletion.Result res = JavaCompletion.complete(code, cur, classIndex, memberIndex, projectFqns);
        if (res.candidates.isEmpty()) {
            hideCompletion();
            if (manual) toast("这里没有补全候选（输入 . 查看成员，或输入类名/变量名开头）");
            return;
        }
        compReplaceStart = res.replaceStart;
        compReplaceEnd = res.replaceEnd;
        compCandidates = res.candidates;
        int total = Math.min(compCandidates.size(), 80);
        final String[] labels = new String[total];
        for (int i = 0; i < total; i++) {
            JavaCompletion.Candidate c = compCandidates.get(i);
            String kind = c.kind == JavaCompletion.KIND_METHOD ? "▸ "
                    : c.kind == JavaCompletion.KIND_FIELD ? "● "
                    : c.kind == JavaCompletion.KIND_CLASS ? "C "
                    : c.kind == JavaCompletion.KIND_VAR ? "V " : "K ";
            String extra = c.importFqn == null ? "" : "  ⟵ 自动 import";
            labels[i] = kind + c.label + (c.detail != null && !c.detail.isEmpty() && c.kind == JavaCompletion.KIND_CLASS
                    ? "" : "") + extra;
        }
        if (compList == null) {
            compList = new ListView(this);
            compList.setBackgroundColor(0xFF252526);
            compList.setDivider(new ColorDrawable(0xFF3A3A3A));
            compList.setDividerHeight(1);
            compList.setCacheColorHint(Color.TRANSPARENT);
        }
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(0xFFD4D4D4);
                tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
                tv.setSingleLine(true);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                tv.setPadding(dp(10), dp(8), dp(10), dp(8));
                return tv;
            }
        };
        compList.setAdapter(ad);
        compList.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < compCandidates.size()) {
                applyCompletion(compCandidates.get(position));
            }
        });
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = Math.min(dm.widthPixels - dp(16), dp(360));
        if (w < dp(200)) w = Math.max(dp(160), dm.widthPixels - dp(8));
        int h = Math.min(dp(300), dp(34) * total + dp(8));
        if (h < dp(64)) h = dp(64);
        int line = 0;
        int xInEditor = editor.getPaddingLeft();
        int yInEditor = editor.getPaddingTop();
        if (editor.getLayout() != null) {
            line = editor.getLayout().getLineForOffset(cur);
            yInEditor = editor.getPaddingTop() + editor.getLayout().getLineBottom(line) - editor.getScrollY();
            xInEditor = editor.getPaddingLeft() + (int) editor.getLayout().getPrimaryHorizontal(cur) - editor.getScrollX();
        }
        int[] loc = new int[2];
        editor.getLocationOnScreen(loc);
        int x = loc[0] + xInEditor;
        int y = loc[1] + yInEditor + dp(4);
        if (x + w > dm.widthPixels - dp(4)) x = dm.widthPixels - w - dp(4);
        if (x < dp(4)) x = dp(4);
        if (y + h > dm.heightPixels - dp(40)) {
            y = loc[1] + yInEditor - h - dp(4); // 空间不够就显示在光标上方
        }
        if (y < dp(8)) y = dp(8);
        if (compPopup == null) {
            compPopup = new PopupWindow(compList, w, h, false);
            compPopup.setBackgroundDrawable(new ColorDrawable(0xFF444444));
            compPopup.setOutsideTouchable(true);
            compPopup.setInputMethodMode(PopupWindow.INPUT_METHOD_NEEDED);
            compPopup.setElevation(dp(8));
        }
        compPopup.setWidth(w);
        compPopup.setHeight(h);
        try {
            if (compPopup.isShowing()) {
                compPopup.update(x, y, w, h);
            } else {
                compPopup.showAtLocation(editor, Gravity.TOP | Gravity.LEFT, x, y);
            }
        } catch (Throwable t) {
            toast("显示补全列表失败：" + t.getMessage());
        }
    }

    /** 选中补全候选：替换当前前缀，类候选自动补 import，并尽量保持光标位置 */
    private void applyCompletion(JavaCompletion.Candidate c) {
        if (c == null || editor == null || editor.isFolded()) return;
        hideCompletion();
        ui.removeCallbacks(completionTask);
        int len = editor.length();
        int s = Math.max(0, Math.min(compReplaceStart, len));
        int e = Math.max(s, Math.min(compReplaceEnd, len));
        compApplying = true;
        try {
            String before = editor.getCodeText();
            Editable ed = editor.getText();
            ed.replace(s, e, c.insert);
            int newCursor = Math.min(s + c.insert.length(), ed.length());
            if (c.importFqn != null) {
                String after = editor.getCodeText();
                String withImp = ImportHelper.addImports(after, Collections.singletonList(c.importFqn));
                if (!withImp.equals(after)) {
                    loading = true;
                    editor.setText(withImp);
                    int delta = withImp.length() - after.length();
                    editor.setSelection(Math.max(0, Math.min(newCursor + delta, withImp.length())));
                    loading = false;
                    lastSnapshot = withImp;
                    updateTitle();
                    scheduleAnalyze();
                } else {
                    editor.setSelection(newCursor);
                    scheduleAnalyze();
                }
            } else {
                editor.setSelection(newCursor);
                scheduleAnalyze();
            }
        } catch (Throwable t) {
            toast("应用补全失败：" + t.getMessage());
            compApplying = false;
        }
        ui.postDelayed(() -> compApplying = false, 180);
    }

    // ------------------------- IDE：查找 / 替换 -------------------------

    private void showFindReplace() {
        if (editor.isFolded()) {
            toast("请先展开折叠后再查找/替换");
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        box.setPadding(pad, dp(6), pad, 0);
        final EditText etFind = new EditText(this);
        etFind.setSingleLine(true);
        etFind.setHint("要查找的文本");
        etFind.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        final EditText etRepl = new EditText(this);
        etRepl.setSingleLine(true);
        etRepl.setHint("替换为（留空表示删除）");
        etRepl.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        // 如果当前有单行选区，自动填入查找框
        int ss = editor.getSelectionStart(), se = editor.getSelectionEnd();
        String code0 = editor.getCodeText();
        if (ss >= 0 && se > ss && se <= code0.length()) {
            String sel = code0.substring(ss, se);
            if (sel.indexOf('\n') < 0 && sel.length() <= 80) {
                etFind.setText(sel);
            }
        }
        box.addView(etFind);
        box.addView(etRepl);
        new AlertDialog.Builder(this)
                .setTitle("查找 / 替换")
                .setView(box)
                .setPositiveButton("查找下一个", (d, w) -> {
                    String find = etFind.getText().toString();
                    if (find.isEmpty()) {
                        toast("请输入要查找的内容");
                        return;
                    }
                    String code = editor.getCodeText();
                    int from = Math.max(0, editor.getSelectionEnd());
                    int idx = code.indexOf(find, from);
                    boolean wrapped = false;
                    if (idx < 0) {
                        idx = code.indexOf(find, 0);
                        wrapped = idx >= 0;
                    }
                    if (idx < 0) {
                        toast("没有找到「" + find + "」");
                        return;
                    }
                    editor.setSelection(idx, Math.min(code.length(), idx + find.length()));
                    editor.requestFocus();
                    if (wrapped) toast("已从头开始查找（第 " + countLines(code, idx) + " 行）");
                })
                .setNeutralButton("替换全部", (d, w) -> {
                    String find = etFind.getText().toString();
                    String repl = etRepl.getText().toString();
                    if (find.isEmpty()) {
                        toast("请输入要查找的内容");
                        return;
                    }
                    String code = editor.getCodeText();
                    if (!code.contains(find)) {
                        toast("没有找到「" + find + "」");
                        return;
                    }
                    StringBuilder sb = new StringBuilder();
                    int idx = 0, count = 0;
                    while (true) {
                        int p = code.indexOf(find, idx);
                        if (p < 0) {
                            sb.append(code, idx, code.length());
                            break;
                        }
                        sb.append(code, idx, p).append(repl);
                        idx = p + find.length();
                        count++;
                    }
                    applyCodeText(sb.toString(), Math.min(editor.getSelectionStart(), sb.length()));
                    toast("已替换 " + count + " 处");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static int countLines(String s, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < s.length(); i++) {
            if (s.charAt(i) == '\n') line++;
        }
        return line;
    }

    /** 点击提示条：查看语法问题与缺失 import 详情 */
    private void showDiagDetails() {
        StringBuilder sb = new StringBuilder();
        if (lastIssues != null && !lastIssues.isEmpty()) {
            sb.append("语法问题：\n");
            int max = Math.min(lastIssues.size(), 15);
            for (int i = 0; i < max; i++) {
                sb.append("  • ").append(lastIssues.get(i).toString()).append("\n");
            }
            if (lastIssues.size() > max) {
                sb.append("  … 还有 ").append(lastIssues.size() - max).append(" 个\n");
            }
        }
        if (lastMissing != null && !lastMissing.isEmpty()) {
            sb.append("\n缺失的 import：\n");
            for (ImportHelper.Missing m : lastMissing) {
                sb.append("  • ").append(m.simpleName).append(" → import ").append(m.candidates.get(0)).append(";");
                if (m.candidates.size() > 1) {
                    sb.append("（另有 ").append(m.candidates.size() - 1).append(" 个同名类）");
                }
                sb.append("\n");
            }
        }
        if (lastUnnecessary != null && !lastUnnecessary.isEmpty()) {
            sb.append("\n可清理的多余 import：\n");
            for (ImportHelper.Unnecessary u : lastUnnecessary) {
                sb.append("  • ").append(u.fqn).append("（").append(u.reason).append("）\n");
            }
        }
        if (sb.length() == 0) {
            toast("当前没有语法问题");
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("语法提示")
                .setMessage(sb.toString().trim())
                .setNegativeButton("关闭", null);
        if (lastIssues != null && !lastIssues.isEmpty()) {
            b.setPositiveButton("跳到第一个问题", (d, w) -> jumpToLine(lastIssues.get(0).line - 1));
        } else if (lastMissing != null && !lastMissing.isEmpty()) {
            b.setPositiveButton("补全 import", (d, w) -> completeImports());
        }
        if (lastUnnecessary != null && !lastUnnecessary.isEmpty()) {
            b.setNeutralButton("清理 import", (d, w) -> cleanImports());
        } else if (lastMissing != null && !lastMissing.isEmpty() && lastIssues != null && !lastIssues.isEmpty()) {
            b.setNeutralButton("补全 import", (d, w) -> completeImports());
        }
        b.show();
    }

    private void jumpToLine(int line) {
        if (line < 0) {
            return;
        }
        if (editor.isFolded()) {
            editor.unfoldAll();
        }
        String text = editor.getCodeText();
        int off = Folding.lineOffset(text, line);
        editor.setSelection(Math.max(0, Math.min(off, text.length())));
        editor.requestFocus();
    }

    /** “折叠/展开”按钮：当前行在可折叠块里 → 折叠它；已有折叠时再按 → 全部展开 */
    private void toggleFoldAtCursor() {
        if (editor.isFolded()) {
            editor.unfoldAll();
            toast("已展开全部");
            return;
        }
        String text = editor.getCodeText();
        int sel = editor.getSelectionStart();
        if (sel < 0) {
            sel = 0;
        }
        int line = 0;
        for (int i = 0; i < sel && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        List<Folding.Block> bs = Folding.blocks(text);
        Folding.Block b = Folding.blockAt(bs, line);
        if (b == null) {
            b = Folding.enclosing(bs, line);
        }
        if (b == null) {
            toast("当前行不在可折叠的代码块里（class / 方法 / for / if 等）");
            return;
        }
        if (!editor.toggleFoldAt(b.startLine)) {
            toast("这一行没有可折叠的代码块");
        }
    }

    /** 替换编辑框内容（补全 import 用），同时压入撤销栈 */
    private void applyCodeText(String text, int selection) {
        ui.removeCallbacks(snapshotTask);
        snapshotTask.run();
        loading = true;
        editor.setText(text);
        editor.setSelection(Math.max(0, Math.min(selection, text.length())));
        loading = false;
        lastSnapshot = text;
        ui.removeCallbacks(snapshotTask);
        updateTitle();
        scheduleAnalyze();
    }

    // ------------------------- 编译 / 运行 -------------------------

    private void startBuild(final boolean andRun) {
        if (busy) {
            toast("正在编译或运行，请稍候");
            return;
        }
        if (!save()) {
            return;
        }
        busy = true;
        updateBusyUi();
        final File pdir = projectDir;
        final File curFile = file;
        appendOut("\n▶ " + (andRun ? "编译并运行 " : "编译 ") + curFile.getName()
                + "（项目目录：" + pdir.getName() + "）\n");
        tvOutTitle.setText("输出 · 编译中…");
        exec.execute(new Runnable() {
            @Override
            public void run() {
                CompilerCore.Result r;
                try {
                    r = buildInWorker(pdir, curFile);
                } catch (Throwable t) {
                    r = new CompilerCore.Result();
                    r.ok = false;
                    r.log = "编译异常：" + t;
                }
                final CompilerCore.Result fr = r;
                if (!fr.ok) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            appendOut(fr.log + "\n✘ 编译失败\n");
                            tvOutTitle.setText("输出 · 编译失败");
                            busy = false;
                            updateBusyUi();
                        }
                    });
                    return;
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        appendOut("✔ 编译通过：" + fr.sourceCount + " 个源文件 → " + fr.classCount + " 个类 · "
                                + fr.dexTool + " · Java " + fr.javaLevel
                                + (fr.libCount > 0 ? " · " + fr.libCount + " 个依赖 jar" : "")
                                + " · 已生成 classes.dex\n");
                        tvOutTitle.setText("输出 · 编译通过");
                    }
                });
                if (!andRun) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            updateBusyUi();
                        }
                    });
                    return;
                }
                runOnWorkerThread(fr);
            }
        });
    }

    /** 在编译线程里接着把 dex 加载执行：按候选顺序找第一个带 public static void main(String[]) 的类 */
    private void runOnWorkerThread(final CompilerCore.Result r) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                tvOutTitle.setText("输出 · 运行中");
            }
        });
        final PrintStream origOut = System.out;
        final PrintStream origErr = System.err;
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream ps = null;
        try {
            ps = new PrintStream(buf, true, "UTF-8");
        } catch (IOException e) {
            // UnsupportedEncodingException，不会发生
        }
        if (ps == null) {
            final String msg = "创建输出流失败";
            ui.post(() -> {
                appendOut("\n✘ " + msg + "\n");
                busy = false;
                updateBusyUi();
            });
            return;
        }
        final PrintStream psf = ps;
        final boolean[] pumping = {true};
        final int[] emitted = {0};
        final Runnable pump = new Runnable() {
            @Override
            public void run() {
                synchronized (buf) {
                    byte[] all = buf.toByteArray();
                    String full = decodeUtf8(all, all.length);
                    if (full.length() > emitted[0]) {
                        String chunk = full.substring(emitted[0]);
                        emitted[0] = full.length();
                        appendOut(chunk);
                    }
                }
                if (pumping[0]) {
                    ui.postDelayed(this, 120);
                }
            }
        };

        runThread = Thread.currentThread();
        System.setOut(psf);
        System.setErr(psf);
        ui.post(pump);

        String status;
        try {
            File dexFile = new File(r.dexDir, "classes.dex");
            String dexPath = dexFile.isFile()
                    ? dexFile.getAbsolutePath()
                    : r.dexDir.getAbsolutePath(); // 类过多时会拆成 classes.dex + classes2.dex…，传目录
            DexClassLoader loader = new DexClassLoader(
                    dexPath, r.optDir.getAbsolutePath(), null,
                    EditorActivity.class.getClassLoader());

            // 依次尝试候选类：project.json 指定的 main → 当前文件同名类 → 其余类
            Method main = null;
            String mainName = null;
            StringBuilder loadErrors = new StringBuilder();
            for (String cn : r.mainCandidates) {
                try {
                    Class<?> cls = loader.loadClass(cn);
                    Method m;
                    try {
                        m = cls.getMethod("main", String[].class);
                    } catch (NoSuchMethodException e) {
                        continue;
                    }
                    if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != void.class) {
                        psf.println("[JavaForge] " + cn + " 的 main 方法签名应为 public static void main(String[] args)，已跳过");
                        continue;
                    }
                    main = m;
                    mainName = cn;
                    break;
                } catch (Throwable t) {
                    // 例如缺少依赖 jar 导致 NoClassDefFoundError：记录但继续找其他类
                    if (loadErrors.length() == 0) {
                        loadErrors.append(cn).append(" → ").append(t);
                    }
                }
            }
            if (main == null) {
                psf.println("[JavaForge] 没有找到 public static void main(String[] args)");
                psf.println("  已扫描 " + r.mainCandidates.size() + " 个类：" + previewList(r.mainCandidates, 6));
                if (loadErrors.length() > 0) {
                    psf.println("  有类加载失败（缺少依赖 jar？）：" + loadErrors);
                }
                psf.println("  可在项目根的 project.json 里用 \"main\" 字段指定主类，例如 \"main\": \"com.x.Main\"");
                status = "✘ 未找到 main 方法";
            } else {
                psf.println("▶ 运行 " + mainName);
                main.setAccessible(true);
                main.invoke(null, (Object) new String[0]);
                status = "✔ 运行结束（正常退出）";
            }
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getCause() == null ? ite : ite.getCause();
            cause.printStackTrace(psf);
            status = "✘ 运行时异常：" + cause.getClass().getName()
                    + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
        } catch (Throwable t) {
            psf.println("[JavaForge] 运行失败：" + t);
            status = "✘ 运行失败：" + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
        } finally {
            psf.flush();
            pumping[0] = false;
            System.setOut(origOut);
            System.setErr(origErr);
            runThread = null;
        }

        final String finalFull;
        synchronized (buf) {
            byte[] all = buf.toByteArray();
            finalFull = decodeUtf8(all, all.length);
        }
        final String tail = finalFull.length() > emitted[0] ? finalFull.substring(emitted[0]) : "";
        final String fStatus = status;
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (!tail.isEmpty()) {
                    appendOut(tail);
                }
                appendOut("\n" + fStatus + "\n");
                tvOutTitle.setText("输出 · 运行结束");
                busy = false;
                updateBusyUi();
            }
        });
    }

    private static String previewList(java.util.List<String> list, int max) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size() && i < max; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(list.get(i));
        }
        if (list.size() > max) {
            sb.append(" …");
        }
        return sb.toString();
    }

    /** 只解码到最后一个完整 UTF-8 字符，避免把多字节字符截成乱码 */
    private static String decodeUtf8(byte[] b, int len) {
        if (len <= 0) {
            return "";
        }
        int end = len;
        int p = len - 1;
        int cont = 0;
        while (p >= 0 && (b[p] & 0xC0) == 0x80 && cont < 3) {
            p--;
            cont++;
        }
        if (p >= 0) {
            int lead = b[p] & 0xFF;
            int need;
            if ((lead & 0x80) == 0) {
                need = 1;
            } else if ((lead & 0xE0) == 0xC0) {
                need = 2;
            } else if ((lead & 0xF0) == 0xE0) {
                need = 3;
            } else if ((lead & 0xF8) == 0xF0) {
                need = 4;
            } else {
                need = 1;
            }
            if (p + need > len) {
                end = p;
            }
        }
        try {
            return new String(b, 0, end, "UTF-8");
        } catch (IOException e) {
            return "";
        }
    }
}
