package com.javforge.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import com.javforge.app.core.FileUtils;
import com.javforge.app.core.GitClient;
import com.javforge.app.core.JavaCompiler;
import com.javforge.app.model.FileEntry;
import com.javforge.app.ui.FileAdapter;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 文件管理器主界面：浏览私有目录 / 手机存储，新建、重命名、复制、剪切、删除 */
public class MainActivity extends Activity {

    private static final int REQ_PERM = 1001;
    private static final String PREFS = "javaforge";
    private static final String[] TEXT_EXTS = {
            "java", "txt", "md", "xml", "json", "c", "h", "cpp", "cc", "py", "js",
            "html", "css", "gradle", "properties", "sh", "mlog", "log", "csv", "kt"
    };

    private static final String SAMPLE_JAVA =
            "public class Hello {\n"
                    + "    public static void main(String[] args) {\n"
                    + "        System.out.println(\"你好，JavaForge！\");\n"
                    + "        int n = 100;\n"
                    + "        long sum = 0;\n"
                    + "        for (int i = 1; i <= n; i++) {\n"
                    + "            sum += i;\n"
                    + "        }\n"
                    + "        System.out.println(\"1 到 \" + n + \" 的和 = \" + sum);\n"
                    + "        System.out.println(\"2 的平方根 = \" + Math.sqrt(2));\n"
                    + "    }\n"
                    + "}\n";

    private static final String PROJECT_TEMPLATE_JAVA =
            "import java.util.*;\n"
                    + "\n"
                    + "public class Main {\n"
                    + "    public static void main(String[] args) {\n"
                    + "        System.out.println(\"你好，JavaForge 项目！\");\n"
                    + "        List<String> list = new ArrayList<>(Arrays.asList(\"Java 7\", \"Java 8\"));\n"
                    + "        list.forEach(s -> System.out.println(\"  支持 \" + s));\n"
                    + "    }\n"
                    + "}\n";

    private final Handler ui = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private boolean usePrivateRoot = true;
    private boolean showHidden = false;
    private boolean pendingStorageSwitch = false;
    private int sortMode = 0; // 0 名称，1 修改时间，2 大小

    private File rootDir;
    private File currentDir;
    private File clipboard;
    private boolean clipboardCut = false;

    private final List<FileEntry> entries = new ArrayList<>();
    private FileAdapter adapter;
    private TextView tvPath;
    private TextView tvRoot;
    private TextView tvEmpty;
    private ListView listView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        usePrivateRoot = prefs.getBoolean("private_root", true);
        showHidden = prefs.getBoolean("show_hidden", false);
        sortMode = prefs.getInt("sort_mode", 0);

        tvPath = findViewById(R.id.tv_path);
        tvRoot = findViewById(R.id.btn_root);
        tvEmpty = findViewById(R.id.tv_empty);
        listView = findViewById(R.id.list_files);
        adapter = new FileAdapter(this, entries);
        listView.setAdapter(adapter);

        findViewById(R.id.btn_menu).setOnClickListener(this::showMainMenu);
        findViewById(R.id.btn_root).setOnClickListener(v -> showRootChooser());
        findViewById(R.id.btn_up).setOnClickListener(v -> goUp());
        findViewById(R.id.btn_new).setOnClickListener(v -> dialogNewFile());

        listView.setOnItemClickListener((parent, view, position, id) -> openEntry(entries.get(position)));
        listView.setOnItemLongClickListener((parent, view, position, id) -> {
            showFileMenu(entries.get(position), view);
            return true;
        });

        ensureSampleWorkspace();

        if (!usePrivateRoot && !hasStorageAccess()) {
            usePrivateRoot = true;
            Toast.makeText(this, "尚未授权访问手机存储，先打开私有目录", Toast.LENGTH_SHORT).show();
        }
        rootDir = usePrivateRoot ? privateRoot() : storageRoot();
        String last = prefs.getString(lastPathKey(), null);
        currentDir = rootDir;
        if (last != null) {
            File f = new File(last);
            if (isUnder(rootDir, f) && f.isDirectory()) {
                currentDir = f;
            }
        }
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingStorageSwitch) {
            pendingStorageSwitch = false;
            if (hasStorageAccess()) {
                usePrivateRoot = false;
                prefs.edit().putBoolean("private_root", false).apply();
                switchRoot();
                return;
            }
        }
        if (currentDir != null) {
            refresh();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (currentDir != null) {
            prefs.edit().putString(lastPathKey(), currentDir.getAbsolutePath()).apply();
        }
    }

    // ------------------------- 根目录与权限 -------------------------

    private String lastPathKey() {
        return usePrivateRoot ? "last_path_private" : "last_path_storage";
    }

    private File privateRoot() {
        File base = getExternalFilesDir(null);
        if (base == null) {
            base = getFilesDir();
        }
        return new File(base, "workspace");
    }

    private File storageRoot() {
        return Environment.getExternalStorageDirectory();
    }

    private boolean hasStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Exception e2) {
                    toast("无法打开系统授权页面，请到设置中手动为 JavaForge 开启「所有文件访问权限」");
                }
            }
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_PERM);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERM) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                usePrivateRoot = false;
                prefs.edit().putBoolean("private_root", false).apply();
                switchRoot();
            } else {
                toast("未获得存储权限，继续使用私有目录");
            }
        }
    }

    private void showRootChooser() {
        String[] items = {
                "私有目录（应用工作区，免授权）",
                "内部存储（手机存储全盘，需「所有文件访问权限」）"
        };
        new AlertDialog.Builder(this)
                .setTitle("选择存储位置")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        usePrivateRoot = true;
                        prefs.edit().putBoolean("private_root", true).apply();
                        switchRoot();
                    } else {
                        if (hasStorageAccess()) {
                            usePrivateRoot = false;
                            prefs.edit().putBoolean("private_root", false).apply();
                            switchRoot();
                        } else {
                            showStoragePermissionDialog();
                        }
                    }
                })
                .show();
    }

    private void showStoragePermissionDialog() {
        new AlertDialog.Builder(this)
                .setTitle("需要「所有文件访问权限」")
                .setMessage("为了像真正的文件管理器一样浏览、修改手机存储，请在接下来的系统设置页里打开 JavaForge 的「允许访问所有文件」开关，然后返回。")
                .setPositiveButton("去授权", (d, w) -> {
                    pendingStorageSwitch = true;
                    requestStorageAccess();
                })
                .setNegativeButton("先用私有目录", null)
                .show();
    }

    private void switchRoot() {
        rootDir = usePrivateRoot ? privateRoot() : storageRoot();
        currentDir = rootDir;
        refresh();
    }

    private void ensureSampleWorkspace() {
        File ws = privateRoot();
        File marker = new File(ws, ".initialized");
        if (marker.isFile()) {
            return;
        }
        ws.mkdirs();
        File hello = new File(ws, "Hello.java");
        if (!hello.exists()) {
            try {
                FileUtils.writeText(hello, SAMPLE_JAVA);
            } catch (IOException ignored) {
            }
        }
        try {
            FileUtils.writeText(marker, "1");
        } catch (IOException ignored) {
        }
    }

    // ------------------------- 列表刷新 -------------------------

    private void refresh() {
        entries.clear();
        File[] files = null;
        try {
            files = currentDir.listFiles();
        } catch (SecurityException e) {
            files = null;
        }
        if (files != null) {
            for (File f : files) {
                if (!showHidden && f.getName().startsWith(".")) {
                    continue;
                }
                entries.add(new FileEntry(f));
            }
            final int mode = sortMode;
            Collections.sort(entries, new Comparator<FileEntry>() {
                @Override
                public int compare(FileEntry a, FileEntry b) {
                    if (a.isDir != b.isDir) {
                        return a.isDir ? -1 : 1;
                    }
                    if (mode == 1) {
                        int c = Long.compare(b.lastModified, a.lastModified);
                        if (c != 0) {
                            return c;
                        }
                    } else if (mode == 2) {
                        int c = Long.compare(b.size, a.size);
                        if (c != 0) {
                            return c;
                        }
                    }
                    return a.name.compareToIgnoreCase(b.name);
                }
            });
        }
        adapter.notifyDataSetChanged();
        String rel = relativize(rootDir, currentDir);
        tvPath.setText(rel.isEmpty() ? "/" : "/" + rel);
        tvRoot.setText(usePrivateRoot ? "私有目录 ▾" : "内部存储 ▾");
        if (entries.isEmpty()) {
            tvEmpty.setVisibility(View.VISIBLE);
            tvEmpty.setText(files == null ? "无法读取该目录（权限不足）" : "空文件夹");
        } else {
            tvEmpty.setVisibility(View.GONE);
        }
    }

    private static String relativize(File root, File dir) {
        String r = root.getAbsolutePath();
        String d = dir.getAbsolutePath();
        if (d.startsWith(r)) {
            String rest = d.substring(r.length());
            if (rest.startsWith("/")) {
                rest = rest.substring(1);
            }
            return rest;
        }
        return d;
    }

    private static boolean isUnder(File root, File f) {
        try {
            String r = root.getCanonicalPath();
            String c = f.getCanonicalPath();
            return c.equals(r) || c.startsWith(r + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private void goUp() {
        if (currentDir == null || currentDir.equals(rootDir)) {
            toast("已经在根目录了");
            return;
        }
        File parent = currentDir.getParentFile();
        if (parent != null && isUnder(rootDir, parent)) {
            currentDir = parent;
            refresh();
        }
    }

    @Override
    public void onBackPressed() {
        if (currentDir != null && !currentDir.equals(rootDir) && isUnder(rootDir, currentDir.getParentFile())) {
            currentDir = currentDir.getParentFile();
            refresh();
        } else {
            super.onBackPressed();
        }
    }

    // ------------------------- 打开文件 / 编辑器 -------------------------

    private boolean isTextFile(String name) {
        String ext = FileUtils.extension(name);
        for (String t : TEXT_EXTS) {
            if (t.equals(ext)) {
                return true;
            }
        }
        return false;
    }

    private void openEntry(FileEntry e) {
        if (e.isDir) {
            currentDir = e.file;
            refresh();
            return;
        }
        if (isTextFile(e.name)) {
            openEditor(e.file);
        } else {
            new AlertDialog.Builder(this)
                    .setTitle(e.name)
                    .setMessage("该文件可能不是纯文本文件，仍要用编辑器打开吗？")
                    .setPositiveButton("仍要打开", (d, w) -> openEditor(e.file))
                    .setNegativeButton("取消", null)
                    .show();
        }
    }

    private void openEditor(File file) {
        Intent i = new Intent(this, EditorActivity.class);
        i.putExtra(EditorActivity.EXTRA_PATH, file.getAbsolutePath());
        startActivity(i);
    }

    // ------------------------- 菜单 -------------------------

    private void showMainMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenuInflater().inflate(R.menu.menu_main, pm.getMenu());
        Menu m = pm.getMenu();
        MenuItem paste = m.findItem(R.id.action_paste);
        paste.setVisible(clipboard != null);
        if (clipboard != null) {
            paste.setTitle("粘贴：" + clipboard.getName() + (clipboardCut ? "（移动）" : "（复制）"));
        }
        m.findItem(R.id.action_hidden).setChecked(showHidden);
        m.findItem(R.id.sort_name).setChecked(sortMode == 0);
        m.findItem(R.id.sort_time).setChecked(sortMode == 1);
        m.findItem(R.id.sort_size).setChecked(sortMode == 2);
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_new_project) {
                dialogNewProject();
            } else if (id == R.id.action_git_clone) {
                dialogGitClone();
            } else if (id == R.id.action_add_dep) {
                dialogAddDependency();
            } else if (id == R.id.action_new_file) {
                dialogNewFile();
            } else if (id == R.id.action_new_dir) {
                dialogNewDir();
            } else if (id == R.id.action_paste) {
                pasteClipboard();
            } else if (id == R.id.action_refresh) {
                refresh();
            } else if (id == R.id.sort_name) {
                sortMode = 0;
                prefs.edit().putInt("sort_mode", 0).apply();
                refresh();
            } else if (id == R.id.sort_time) {
                sortMode = 1;
                prefs.edit().putInt("sort_mode", 1).apply();
                refresh();
            } else if (id == R.id.sort_size) {
                sortMode = 2;
                prefs.edit().putInt("sort_mode", 2).apply();
                refresh();
            } else if (id == R.id.action_hidden) {
                showHidden = !showHidden;
                prefs.edit().putBoolean("show_hidden", showHidden).apply();
                refresh();
            } else if (id == R.id.action_about) {
                showAbout();
            }
            return true;
        });
        pm.show();
    }

    private void showAbout() {
        new AlertDialog.Builder(this)
                .setTitle("关于 JavaForge 1.1.0")
                .setMessage("一个能写代码的安卓文件管理器。\n\n"
                        + "• 文件管理：浏览 / 新建 / 重命名 / 复制 / 移动 / 删除\n"
                        + "• 代码编辑器：行号、Java 语法高亮、撤销重做、自动换行\n"
                        + "• 项目：新建项目（project.json + src/ + libs/），或从 Git 克隆公开仓库（纯 Java 实现，无需 git 命令）\n"
                        + "• 多文件编译：一次编译 src/ 下全部 .java，并自动寻找含 main 的主类运行\n"
                        + "• 依赖导入：把 Maven 坐标或直链 URL 的 jar 下载到 libs/，编译时自动加入 classpath\n"
                        + "• 编译内核：ECJ（Java 8 语法，lambda/Stream 支持）+ D8（Gradle 同款 dexer，可脱糖 lambda），失败时回退 dx\n\n"
                        + "说明：Gradle 构建系统无法在手机整机内嵌运行，这里用 Gradle 同款 D8 来完成 dex 转换；"
                        + "第三方库（例如 Mindustry 模组依赖的游戏本体 jar）可用于编译校验，但 App 不能运行依赖游戏环境的模组。")
                .setPositiveButton("知道了", null)
                .show();
    }

    // ------------------------- 项目 / Git 克隆 / 依赖下载 -------------------------

    private TextView makeDialogMessage(String text) {
        TextView tv = new TextView(this);
        int pad = dp(20);
        tv.setPadding(pad, dp(12), pad, dp(8));
        tv.setTextSize(15f);
        tv.setText(text);
        return tv;
    }

    private void dialogNewProject() {
        promptName("新建项目", "项目名称，例如 MyMod", "MyProject", false, name -> {
            File dir = new File(currentDir, name);
            if (dir.exists()) {
                toast("已存在同名文件或文件夹");
                return;
            }
            if (!dir.mkdirs()) {
                toast("创建失败（当前目录不可写）");
                return;
            }
            File src = new File(dir, "src");
            File libs = new File(dir, "libs");
            src.mkdirs();
            libs.mkdirs();
            try {
                JSONObject cfg = new JSONObject();
                cfg.put("name", name);
                cfg.put("main", "");
                cfg.put("source", "src");
                cfg.put("libs", "libs");
                FileUtils.writeText(new File(dir, JavaCompiler.PROJECT_FILE), cfg.toString(2) + "\n");
                FileUtils.writeText(new File(src, "Main.java"), PROJECT_TEMPLATE_JAVA);
            } catch (Exception e) {
                toast("写入项目文件失败：" + e.getMessage());
                return;
            }
            currentDir = dir;
            refresh();
            toast("项目已创建：src/ 放源码，libs/ 放依赖 jar，点 src/Main.java 开始写代码");
        });
    }

    private void dialogGitClone() {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        et.setSingleLine(true);
        et.setHint("https://github.com/user/repo.git");
        int pad = dp(16);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(pad, dp(6), pad, 0);
        box.addView(et);
        new AlertDialog.Builder(this)
                .setTitle("从 Git 克隆")
                .setMessage("仅支持公开仓库的 http(s) 地址，克隆默认分支到当前目录（目录名取仓库名）。\n例如：https://github.com/user/repo.git")
                .setView(box)
                .setPositiveButton("克隆", (d, w) -> {
                    String url = et.getText().toString().trim();
                    if (url.isEmpty()) {
                        toast("地址不能为空");
                        return;
                    }
                    runGitClone(url);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void runGitClone(final String url) {
        final String repoName = GitClient.repoNameOf(url);
        final File dest = new File(currentDir, repoName);
        if (dest.exists() && dest.isDirectory()) {
            String[] list = dest.list();
            if (list != null && list.length > 0) {
                toast("当前目录已有同名非空文件夹：" + repoName);
                return;
            }
        }
        final TextView msg = makeDialogMessage("连接仓库…");
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("克隆 " + repoName)
                .setView(msg)
                .setCancelable(false)
                .create();
        dlg.show();
        new Thread(() -> {
            try {
                final GitClient.CloneResult r = GitClient.cloneRepository(url, dest, new GitClient.Progress() {
                    @Override
                    public void onProgress(final String m) {
                        ui.post(() -> msg.setText(m));
                    }
                });
                boolean generated = false;
                final File cfg = new File(dest, JavaCompiler.PROJECT_FILE);
                if (!cfg.isFile()) {
                    try {
                        JSONObject o = new JSONObject();
                        o.put("name", repoName);
                        o.put("main", "");
                        o.put("source", new File(dest, "src").isDirectory() ? "src" : ".");
                        o.put("libs", "libs");
                        FileUtils.writeText(cfg, o.toString(2) + "\n");
                        generated = true;
                    } catch (Exception ignored) {
                    }
                }
                final boolean fgen = generated;
                ui.post(() -> {
                    dlg.dismiss();
                    currentDir = dest;
                    refresh();
                    Toast.makeText(this, "克隆完成：" + r.files + " 个文件 · " + r.objects + " 个对象"
                            + (r.skipped > 0 ? " · 跳过 " + r.skipped + " 个（子模块/符号链接）" : "")
                            + (fgen ? " · 已生成 project.json" : ""), Toast.LENGTH_LONG).show();
                });
            } catch (final Throwable t) {
                FileUtils.deleteRecursive(dest);
                final String m = t instanceof GitClient.GitException
                        ? t.getMessage()
                        : t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
                ui.post(() -> {
                    dlg.dismiss();
                    new AlertDialog.Builder(this)
                            .setTitle("克隆失败")
                            .setMessage(m)
                            .setPositiveButton("知道了", null)
                            .show();
                });
            }
        }, "git-clone").start();
    }

    private void dialogAddDependency() {
        final File projectRoot = JavaCompiler.findProjectRoot(currentDir);
        if (projectRoot == null) {
            new AlertDialog.Builder(this)
                    .setTitle("需要先进入项目")
                    .setMessage("依赖会下载到项目根的 libs/ 目录，编译时自动加入 classpath。\n请先进入一个含 project.json 的项目（或先用菜单「新建项目」/「从 Git 克隆」）。")
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        final String[] items = {
                "Maven 坐标（从 Maven Central 下载）",
                "直链 URL（下载 .jar）"
        };
        new AlertDialog.Builder(this)
                .setTitle("下载依赖 → 项目 " + projectRoot.getName() + "/libs/")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        dialogMaven(projectRoot);
                    } else {
                        dialogUrl(projectRoot);
                    }
                })
                .show();
    }

    private interface TextCallback {
        void onText(String text);
    }

    private void promptText(String title, String message, String hint, TextCallback cb) {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        et.setSingleLine(true);
        et.setHint(hint);
        int pad = dp(16);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(pad, dp(6), pad, 0);
        box.addView(et);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setView(box)
                .setPositiveButton("下载", (d, w) -> {
                    String s = et.getText().toString().trim();
                    if (s.isEmpty()) {
                        toast("输入不能为空");
                        return;
                    }
                    cb.onText(s);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void dialogMaven(final File projectRoot) {
        promptText("Maven 依赖", "格式：group:artifact:version（可选 :classifier）\n例如：com.google.code.gson:gson:2.10.1",
                "group:artifact:version", coords -> {
                    String[] p = coords.split(":");
                    if (p.length < 3 || p[0].isEmpty() || p[1].isEmpty() || p[2].isEmpty()) {
                        toast("坐标格式应为 group:artifact:version");
                        return;
                    }
                    String group = p[0], artifact = p[1], version = p[2];
                    String classifier = p.length >= 4 ? p[3] : "";
                    String file = artifact + "-" + version + (classifier.isEmpty() ? "" : "-" + classifier) + ".jar";
                    String url = "https://repo1.maven.org/maven2/" + group.replace('.', '/') + "/"
                            + artifact + "/" + version + "/" + file;
                    downloadToLibs(projectRoot, url, file);
                });
    }

    private void dialogUrl(final File projectRoot) {
        promptText("直链下载 jar", "输入以 .jar 结尾的 http(s) 直链，例如 JitPack / GitHub Release 里的依赖 jar",
                "https://.../xxx.jar", url -> {
                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                        toast("请输入 http(s) 地址");
                        return;
                    }
                    String path = url;
                    int q = path.indexOf('?');
                    if (q >= 0) {
                        path = path.substring(0, q);
                    }
                    int hash = path.indexOf('#');
                    if (hash >= 0) {
                        path = path.substring(0, hash);
                    }
                    if (!path.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                        toast("链接需要指向 .jar 文件");
                        return;
                    }
                    int slash = path.lastIndexOf('/');
                    String file = path.substring(slash + 1);
                    if (file.isEmpty()) {
                        toast("无法从链接解析文件名");
                        return;
                    }
                    downloadToLibs(projectRoot, url, file);
                });
    }

    private void downloadToLibs(final File projectRoot, final String url, final String fileName) {
        String libsRel = JavaCompiler.readProjectConfig(projectRoot).optString("libs", "libs");
        final File libsDir = new File(projectRoot, libsRel.isEmpty() ? "libs" : libsRel);
        if (!libsDir.exists() && !libsDir.mkdirs()) {
            toast("无法创建 libs 目录");
            return;
        }
        final File out = new File(libsDir, fileName);
        final File tmp = new File(libsDir, fileName + ".part");
        final TextView msg = makeDialogMessage("准备下载…");
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("下载 " + fileName)
                .setView(msg)
                .setCancelable(false)
                .create();
        dlg.show();
        new Thread(() -> {
            HttpURLConnection conn = null;
            InputStream in = null;
            FileOutputStream fos = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(120000);
                conn.setRequestProperty("User-Agent", "JavaForge/1.1.0");
                int code = conn.getResponseCode();
                if (code != 200) {
                    throw new IOException("HTTP " + code + "（404 表示坐标或地址不存在）");
                }
                final long total = conn.getContentLengthLong();
                in = conn.getInputStream();
                fos = new FileOutputStream(tmp);
                byte[] buf = new byte[16384];
                long done = 0;
                int lastUi = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    done += n;
                    if (done - lastUi > 128 * 1024) {
                        lastUi = (int) done;
                        final long fd = done;
                        ui.post(() -> msg.setText("已下载 " + (fd / 1024) + " KB"
                                + (total > 0 ? " / " + (total / 1024) + " KB" : "")));
                    }
                }
                fos.flush();
                fos.close();
                fos = null;
                if (done <= 0) {
                    throw new IOException("下载内容为空");
                }
                // 校验是不是合法的 zip/jar（魔数 PK）
                FileInputStream fis = new FileInputStream(tmp);
                int b0 = fis.read();
                int b1 = fis.read();
                fis.close();
                if (b0 != 'P' || b1 != 'K') {
                    throw new IOException("下载内容不是 jar 文件（可能地址错误或返回了错误页）");
                }
                if (out.exists()) {
                    out.delete();
                }
                if (!tmp.renameTo(out)) {
                    throw new IOException("保存文件失败");
                }
                final long fsize = out.length();
                ui.post(() -> {
                    dlg.dismiss();
                    if (currentDir != null) {
                        refresh();
                    }
                    Toast.makeText(this, "已下载 " + fileName + "（" + FileUtils.formatSize(fsize) + "）到 " + libsRel + "/",
                            Toast.LENGTH_LONG).show();
                });
            } catch (final Throwable t) {
                if (fos != null) {
                    try {
                        fos.close();
                    } catch (IOException ignored) {
                    }
                }
                if (in != null) {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
                if (conn != null) {
                    conn.disconnect();
                }
                if (tmp.exists()) {
                    tmp.delete();
                }
                final String m = t.getMessage() == null ? t.toString() : t.getMessage();
                ui.post(() -> {
                    dlg.dismiss();
                    new AlertDialog.Builder(this)
                            .setTitle("下载失败")
                            .setMessage(m)
                            .setPositiveButton("知道了", null)
                            .show();
                });
            }
        }, "dep-download").start();
    }

    // ------------------------- 文件操作 -------------------------

    private interface NameCallback {
        void onName(String name);
    }

    private void promptName(String title, String hint, String def, boolean javaSuggest, NameCallback cb) {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        et.setSingleLine(true);
        et.setHint(hint);
        et.setText(def);
        et.setSelection(et.getText().length());
        int pad = dp(16);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(pad, dp(6), pad, 0);
        box.addView(et);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("确定", (d, w) -> {
                    String n = et.getText().toString().trim();
                    if (n.isEmpty()) {
                        toast("名称不能为空");
                        return;
                    }
                    if (n.contains("/") || n.equals(".") || n.equals("..")) {
                        toast("名称不合法");
                        return;
                    }
                    cb.onName(n);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void dialogNewFile() {
        promptName("新建文件", "例如 Hello.java", "Main.java", true, name -> {
            if (!name.contains(".")) {
                name = name + ".java";
            }
            File f = new File(currentDir, name);
            if (f.exists()) {
                toast("已存在同名文件或文件夹");
                return;
            }
            try {
                if (f.createNewFile()) {
                    refresh();
                    openEditor(f);
                } else {
                    toast("创建失败（当前目录不可写）");
                }
            } catch (IOException e) {
                toast("创建失败：" + e.getMessage());
            }
        });
    }

    private void dialogNewDir() {
        promptName("新建文件夹", "文件夹名称", "", false, name -> {
            File f = new File(currentDir, name);
            if (f.exists()) {
                toast("已存在同名文件或文件夹");
                return;
            }
            if (f.mkdirs()) {
                refresh();
            } else {
                toast("创建失败（当前目录不可写）");
            }
        });
    }

    private void showFileMenu(FileEntry e, View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenuInflater().inflate(R.menu.menu_file, pm.getMenu());
        pm.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.file_rename) {
                doRename(e);
            } else if (id == R.id.file_copy) {
                clipboard = e.file;
                clipboardCut = false;
                toast("已复制「" + e.name + "」，进入目标目录后点右上角 ⋮ 粘贴");
            } else if (id == R.id.file_cut) {
                clipboard = e.file;
                clipboardCut = true;
                toast("已剪切「" + e.name + "」，进入目标目录后点右上角 ⋮ 粘贴");
            } else if (id == R.id.file_delete) {
                confirmDelete(e);
            } else if (id == R.id.file_props) {
                showProps(e);
            }
            return true;
        });
        pm.show();
    }

    private void doRename(FileEntry e) {
        promptName("重命名", "新名称", e.name, false, name -> {
            if (name.equals(e.name)) {
                return;
            }
            File dst = new File(e.file.getParentFile(), name);
            if (dst.exists()) {
                toast("已存在同名文件或文件夹");
                return;
            }
            if (e.file.renameTo(dst)) {
                if (clipboard != null && clipboard.equals(e.file)) {
                    clipboard = dst;
                }
                refresh();
            } else {
                toast("重命名失败");
            }
        });
    }

    private void confirmDelete(FileEntry e) {
        String extra = e.isDir ? "（文件夹里的所有内容会一并删除）" : "";
        new AlertDialog.Builder(this)
                .setTitle("删除")
                .setMessage("确定删除「" + e.name + "」" + extra + "？\n此操作不可撤销。")
                .setPositiveButton("删除", (d, w) -> {
                    if (FileUtils.deleteRecursive(e.file)) {
                        if (clipboard != null && clipboard.equals(e.file)) {
                            clipboard = null;
                        }
                        refresh();
                        toast("已删除");
                    } else {
                        toast("删除失败");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showProps(FileEntry e) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
        long size = e.isDir ? FileUtils.sizeRecursive(e.file) : e.size;
        String msg = "路径：" + e.file.getAbsolutePath() + "\n"
                + "类型：" + (e.isDir ? "文件夹" : (FileUtils.extension(e.name).isEmpty() ? "文件" : FileUtils.extension(e.name).toUpperCase(Locale.ROOT) + " 文件")) + "\n"
                + "大小：" + FileUtils.formatSize(size) + (e.isDir ? "（含子项）" : "") + "\n"
                + "修改时间：" + fmt.format(new Date(e.lastModified))
                + (e.isDir ? "\n位置：" + (isUnder(privateRoot(), e.file) ? "私有目录" : "手机存储") : "");
        new AlertDialog.Builder(this)
                .setTitle(e.name)
                .setMessage(msg)
                .setPositiveButton("关闭", null)
                .show();
    }

    private void pasteClipboard() {
        if (clipboard == null) {
            return;
        }
        final File src = clipboard;
        if (!src.exists()) {
            clipboard = null;
            toast("源文件已不存在，已清空剪贴板");
            refresh();
            return;
        }
        File dst = new File(currentDir, src.getName());
        try {
            String sc = src.getCanonicalPath();
            String dc = dst.getCanonicalPath();
            if (dc.equals(sc)) {
                if (clipboardCut) {
                    toast("源文件和目标位置相同");
                    return;
                }
                // 同目录粘贴 = 生成副本
                dst = uniqueTarget(currentDir, src.getName());
            } else if (dc.startsWith(sc + File.separator)) {
                toast("不能粘贴到自身或子目录");
                return;
            }
        } catch (IOException e) {
            toast("路径检查失败");
            return;
        }
        final File target = dst;
        if (target.exists()) {
            new AlertDialog.Builder(this)
                    .setTitle("目标已存在")
                    .setMessage("「" + target.getName() + "」已存在，是否覆盖？")
                    .setPositiveButton("覆盖", (d, w) -> doPaste(src, target, true))
                    .setNegativeButton("取消", null)
                    .show();
        } else {
            doPaste(src, target, false);
        }
    }

    private void doPaste(File src, File dst, boolean overwrite) {
        boolean cut = clipboardCut;
        if (overwrite && dst.exists()) {
            FileUtils.deleteRecursive(dst);
        }
        boolean ok;
        if (cut) {
            ok = src.renameTo(dst);
            if (!ok) {
                ok = FileUtils.copyRecursive(src, dst);
                if (ok) {
                    FileUtils.deleteRecursive(src);
                }
            }
            if (ok) {
                clipboard = null;
                clipboardCut = false;
            }
        } else {
            ok = FileUtils.copyRecursive(src, dst);
        }
        toast(ok ? (cut ? "移动完成" : "复制完成") : "粘贴失败（权限不足或空间不够）");
        refresh();
    }

    private static File uniqueTarget(File dir, String name) {
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i < 1000; i++) {
            File f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) {
                return f;
            }
        }
        return new File(dir, base + " (copy)" + ext);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }
}
