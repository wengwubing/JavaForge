package com.javforge.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.javforge.app.core.FileUtils;
import com.javforge.app.core.JavaCompiler;
import com.javforge.app.ui.CodeEditText;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Deque;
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

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final StringBuilder output = new StringBuilder();
    private final Deque<String> undoStack = new ArrayDeque<>();
    private final Deque<String> redoStack = new ArrayDeque<>();

    private File file;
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
            if (loading) {
                return;
            }
            String cur = editor.getText().toString();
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
                ui.removeCallbacks(snapshotTask);
                ui.postDelayed(snapshotTask, 600);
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

        updateTitle();
        updateBusyUi();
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
            String text = editor.getText().toString();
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
        boolean dirty = !editor.getText().toString().equals(lastSavedText);
        tvName.setText(file.getName() + (dirty ? " *" : ""));
        tvStatus.setText((dirty ? "已修改 · 未保存" : "已保存 · UTF-8") + " · " + FileUtils.formatSize(file.length()));
    }

    @Override
    public void onBackPressed() {
        if (busy) {
            toast("正在编译或运行，请等待结束或先点「停止」");
            return;
        }
        if (!editor.getText().toString().equals(lastSavedText)) {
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
        appendOut("\n▶ " + (andRun ? "编译并运行 " : "编译 ") + file.getName() + "\n");
        tvOutTitle.setText("输出 · 编译中…");
        exec.execute(new Runnable() {
            @Override
            public void run() {
                JavaCompiler.Result r;
                try {
                    r = compiler.build(file);
                } catch (Throwable t) {
                    r = new JavaCompiler.Result();
                    r.ok = false;
                    r.log = "编译异常：" + t;
                }
                final JavaCompiler.Result fr = r;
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
                        appendOut("✔ 编译通过（" + fr.classCount + " 个类，已生成 classes.dex）\n");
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

    /** 在编译线程里接着把 dex 加载执行；输出实时回传 UI */
    private void runOnWorkerThread(final JavaCompiler.Result r) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                appendOut("▶ 运行 " + r.className + "\n");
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
            DexClassLoader loader = new DexClassLoader(
                    dexFile.getAbsolutePath(), r.optDir.getAbsolutePath(), null,
                    EditorActivity.class.getClassLoader());
            Class<?> cls = loader.loadClass(r.className);
            Method main;
            try {
                main = cls.getMethod("main", String[].class);
            } catch (NoSuchMethodException e) {
                psf.println("[JavaForge] 未找到 main 方法：请确认 " + r.className
                        + " 中有 public static void main(String[] args)");
                throw e;
            }
            if (!Modifier.isStatic(main.getModifiers()) || main.getReturnType() != void.class) {
                psf.println("[JavaForge] main 方法签名应为 public static void main(String[] args)");
                throw new NoSuchMethodException("main signature");
            }
            main.setAccessible(true);
            main.invoke(null, (Object) new String[0]);
            status = "✔ 运行结束（正常退出）";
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
