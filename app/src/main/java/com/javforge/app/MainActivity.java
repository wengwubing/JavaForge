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
import com.javforge.app.model.FileEntry;
import com.javforge.app.ui.FileAdapter;

import java.io.File;
import java.io.IOException;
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
            if (id == R.id.action_new_file) {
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
                .setTitle("关于 JavaForge 1.0.0")
                .setMessage("一个能写代码的安卓文件管理器。\n\n"
                        + "• 浏览 / 新建 / 重命名 / 复制 / 移动 / 删除文件与文件夹\n"
                        + "• 代码编辑器：行号、Java 语法高亮、撤销重做、自动换行\n"
                        + "• 内置 Java 编译器：ECJ 编译 + dx 生成 dex + 直接运行，输出显示在底部面板\n\n"
                        + "内置编译支持 Java 7 语法、单文件、纯 Java 程序（System.out 等），暂不支持 Android API 与第三方库。")
                .setPositiveButton("知道了", null)
                .show();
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
