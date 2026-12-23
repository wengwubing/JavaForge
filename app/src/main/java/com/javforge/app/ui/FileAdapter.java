package com.javforge.app.ui;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.TextView;

import com.javforge.app.R;
import com.javforge.app.core.FileUtils;
import com.javforge.app.model.FileEntry;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 文件列表适配器 */
public class FileAdapter extends BaseAdapter {

    private final LayoutInflater inflater;
    private final List<FileEntry> data;
    private final SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault());

    public FileAdapter(Context context, List<FileEntry> data) {
        this.inflater = LayoutInflater.from(context);
        this.data = data;
    }

    @Override
    public int getCount() {
        return data.size();
    }

    @Override
    public FileEntry getItem(int position) {
        return data.get(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        View v = convertView;
        if (v == null) {
            v = inflater.inflate(R.layout.item_file, parent, false);
        }
        FileEntry e = data.get(position);
        ImageView icon = v.findViewById(R.id.iv_icon);
        TextView name = v.findViewById(R.id.tv_name);
        TextView meta = v.findViewById(R.id.tv_meta);

        name.setText(e.name);
        if (e.isDir) {
            icon.setImageResource(R.drawable.ic_folder);
            meta.setText("文件夹 · " + fmt.format(new Date(e.lastModified)));
        } else {
            String ext = FileUtils.extension(e.name);
            boolean code = ext.equals("java") || ext.equals("c") || ext.equals("h")
                    || ext.equals("cpp") || ext.equals("cc") || ext.equals("py")
                    || ext.equals("js") || ext.equals("kt") || ext.equals("sh");
            icon.setImageResource(code ? R.drawable.ic_file_code : R.drawable.ic_file);
            meta.setText(FileUtils.formatSize(e.size) + " · " + fmt.format(new Date(e.lastModified)));
        }
        return v;
    }
}
