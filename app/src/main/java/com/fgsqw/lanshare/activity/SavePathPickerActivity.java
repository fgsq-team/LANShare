package com.fgsqw.lanshare.activity;

import android.content.Intent;
import android.os.Bundle;
import android.os.Environment;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.base.BaseActivity;
import com.fgsqw.lanshare.config.PreConfig;
import com.fgsqw.lanshare.dialog.SelectStorageDialog;
import com.fgsqw.lanshare.pojo.StorageInfo;
import com.fgsqw.lanshare.pojo.message.MessageFileContent;
import com.fgsqw.lanshare.pojo.message.MessageFolderContent;
import com.fgsqw.lanshare.pojo.message.MessageUriContent;
import com.fgsqw.lanshare.toast.T;
import com.fgsqw.lanshare.utils.DeviceDataScanner;
import com.fgsqw.lanshare.utils.PermissionsUtils;
import com.fgsqw.lanshare.widget.EmptyAwareAdapter;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 文件储存路径 · 应用内目录选择器。
 * 与内置文件浏览（FragmentFileList）共用 DeviceDataScanner 和 SelectStorageDialog，
 * 直接遍历真实文件系统，不经过 SAF ACTION_OPEN_DOCUMENT_TREE，
 * 因此不受外置文件管理器限制，也不存在 content:// URI 转换失败的问题。
 */
public class SavePathPickerActivity extends BaseActivity implements View.OnClickListener {

    public static final String EXTRA_INITIAL_PATH = "extra_initial_path";
    public static final String EXTRA_PATH = "extra_path";

    private TextView tvCurrentPath;
    private RecyclerView recyclerView;
    private View emptyView;
    private final List<MessageFileContent> items = new ArrayList<>();
    private final FolderAdapter adapter = new FolderAdapter();

    private String currentPath;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_save_path_picker);

        TextView tvTitle = bind(R.id.page_toolbar_title);
        tvTitle.setText(R.string.pick_save_path_title);
        bind(R.id.page_toolbar_back).setOnClickListener(this);
        bind(R.id.save_path_picker_storage).setOnClickListener(this);
        MaterialButton confirm = bind(R.id.save_path_picker_confirm);
        confirm.setOnClickListener(this);

        tvCurrentPath = bind(R.id.save_path_picker_current);
        recyclerView = bind(R.id.save_path_picker_recy);
        emptyView = bind(R.id.save_path_picker_empty);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));
        recyclerView.setAdapter(adapter);

        String initial = getIntent().getStringExtra(EXTRA_INITIAL_PATH);
        loadDirectory(resolveInitialPath(initial));
    }

    /** 把设置里保存的相对/绝对路径统一解析成真实绝对路径 */
    private String resolveInitialPath(String path) {
        if (path != null && !path.trim().isEmpty()) {
            File dir = new File(path.trim());
            if (!dir.isAbsolute()) {
                dir = new File(PermissionsUtils.ROOT_PATH, path.trim());
            }
            if (dir.isDirectory() && dir.canRead()) {
                return dir.getAbsolutePath();
            }
        }
        return PermissionsUtils.ROOT_PATH;
    }

    /** 复用内置文件浏览的扫描逻辑，只保留文件夹和首项「返回上一级」 */
    private void loadDirectory(String path) {
        MessageFolderContent dir = new MessageFolderContent();
        dir.setPath(path);
        List<MessageFileContent> raw;
        try {
            raw = DeviceDataScanner.listDirectoryContents(dir,
                    prefUtil.getBoolean(PreConfig.SHOW_HIDDEN_FILES, false),
                    prefUtil.getInt(PreConfig.FILE_SORT_METHOD, 0),
                    this);
        } catch (RuntimeException e) {
            T.s(e.getMessage());
            return;
        }

        items.clear();
        if (!raw.isEmpty()) {
            // 第 0 项是 DeviceDataScanner 生成的「...」返回项
            items.add(raw.get(0));
            for (int i = 1; i < raw.size(); i++) {
                MessageFileContent item = raw.get(i);
                if (item instanceof MessageFolderContent || isUriFolder(item)) {
                    items.add(item);
                }
            }
        }
        currentPath = path;
        tvCurrentPath.setText(path);
        adapter.notifyDataSetChanged();
        // 即使目录里没有子文件夹也要保留首项「...」返回入口，不能让空态盖住它
        emptyView.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private boolean isUriFolder(MessageFileContent item) {
        return item instanceof MessageUriContent && !((MessageUriContent) item).isFile();
    }

    private void openFolder(MessageFileContent item, int position) {
        String target;
        if (position == 0) {
            File parent = new File(currentPath).getParentFile();
            if (parent == null || !parent.isDirectory() || !parent.canRead()) {
                T.s(R.string.pick_save_path_failed);
                return;
            }
            target = parent.getAbsolutePath();
        } else {
            target = item.getPath();
            File dir = new File(target);
            if (!dir.isDirectory() || !dir.canRead()) {
                T.s(R.string.pick_save_path_failed);
                return;
            }
        }
        loadDirectory(target);
    }

    /** 与设置页历史保存格式保持一致：内部存储转相对根路径，外置存储保留绝对路径 */
    private String normalizeSavePath(String absPath) {
        String path = new File(absPath).getAbsolutePath();
        String externalRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
        if (path.startsWith(externalRoot + File.separator)) {
            path = path.substring(externalRoot.length());
        } else if (path.equals(externalRoot)) {
            path = "/";
        }
        if (!path.endsWith(File.separator)) {
            path += File.separator;
        }
        return path;
    }

    @Override
    public void onClick(View v) {
        int id = v.getId();
        if (id == R.id.page_toolbar_back) {
            finish();
        } else if (id == R.id.save_path_picker_storage) {
            SelectStorageDialog dialog = new SelectStorageDialog(this);
            dialog.setOnStorageSelect((StorageInfo info) -> loadDirectory(info.getPath()));
            dialog.show();
        } else if (id == R.id.save_path_picker_confirm) {
            if (currentPath == null) {
                T.s(R.string.pick_save_path_failed);
                return;
            }
            Intent intent = new Intent();
            intent.putExtra(EXTRA_PATH, normalizeSavePath(currentPath));
            setResult(RESULT_OK, intent);
            finish();
        }
    }

    private class FolderAdapter extends EmptyAwareAdapter<FolderAdapter.ViewHolder> {

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.file_list_item, parent, false);
            return new ViewHolder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            MessageFileContent item = items.get(position);
            holder.name.setText(position == 0 ? "..." : item.getName());
            holder.info.setText("");
            holder.selectLayout.setVisibility(View.GONE);
            holder.img.setImageBitmap(item.getPreviewBitmap());
            holder.itemView.setOnClickListener(v -> openFolder(item, position));
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        class ViewHolder extends RecyclerView.ViewHolder {
            final ImageView img;
            final TextView name;
            final TextView info;
            final View selectLayout;

            ViewHolder(View view) {
                super(view);
                img = view.findViewById(R.id.file_item_img);
                name = view.findViewById(R.id.file_item_name);
                info = view.findViewById(R.id.file_item_info);
                selectLayout = view.findViewById(R.id.file_item_select_layout);
            }
        }
    }
}
