package com.fgsqw.lanshare.fragment.adapter;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;

import android.util.TypedValue;

import androidx.annotation.NonNull;
import androidx.appcompat.content.res.AppCompatResources;
import androidx.core.widget.TextViewCompat;
import androidx.recyclerview.widget.RecyclerView;
import com.fgsqw.lanshare.widget.EmptyAwareAdapter;

import android.view.GestureDetector;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.request.RequestOptions;
import com.fgsqw.lanshare.R;
import com.fgsqw.lanshare.fragment.adapter.viewolder.*;
import com.fgsqw.lanshare.fragment.FragmentChat;
import com.fgsqw.lanshare.pojo.Device;
import com.fgsqw.lanshare.pojo.message.*;
import com.fgsqw.lanshare.utils.DateUtils;
import com.fgsqw.lanshare.utils.FileUtil;
import com.fgsqw.lanshare.utils.mUtil;
import com.fgsqw.lanshare.toast.T;

import java.util.List;

public class ChatAdapter extends EmptyAwareAdapter<RecyclerView.ViewHolder> {

    public static final int TYPE_TIME_MSG = -1;
    public static final int TYPE_MSG_LEFT = 1;
    public static final int TYPE_MSG_RIGHT = 2;
    public static final int TYPE_FILE_MSG_LEFT = 3;
    public static final int TYPE_FILE_MSG_RIGHT = 4;
    public static final int TYPE_MEDIA_MSG_LEFT = 5;
    public static final int TYPE_MEDIA_MSG_RIGHT = 6;
    public static final int TYPE_GPS_MSG_RIGHT = 7;
    public static final int TYPE_GPS_MSG_LEFT = 8;
    private final Context mContext;
    private final LayoutInflater mInflater;
    private final RequestOptions options;
    private final FragmentChat fragmentChat;
    private final int leftSuccessColor;
    private final int rightSuccessColor;
    private final int errorColor;
    private final int leftInfoColor;
    private final int rightInfoColor;
    private boolean checkMode = false;
    private OnItemLongClickListener mLongListener;
    private OnItemClickListener mListener;
    private OnCheckedChangeListener mCheckedChangeListener;

    public ChatAdapter(FragmentChat fragmentChat) {
        mContext = fragmentChat.getContext();
        leftSuccessColor = resolveThemeAttr(mContext, R.attr.chatLeftSuccessColor);
        rightSuccessColor = resolveThemeAttr(mContext, R.attr.chatRightSuccessColor);
        errorColor = resolveThemeAttr(mContext, R.attr.errorTextColor);
        leftInfoColor = resolveThemeAttr(mContext, R.attr.chatLeftInfoTextColor);
        rightInfoColor = resolveThemeAttr(mContext, R.attr.chatRightInfoTextColor);
        this.fragmentChat = fragmentChat;
        mInflater = LayoutInflater.from(mContext);
        options = new RequestOptions().diskCacheStrategy(DiskCacheStrategy.AUTOMATIC);
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup viewGroup, int viewType) {
        AbsMsgHolder msgHolder;
        if (viewType == TYPE_TIME_MSG) {
            msgHolder = new TimeMsgHolder(mInflater, viewGroup);
        } else if (viewType == TYPE_MSG_LEFT) {
            msgHolder = new MsgHolder(true, mInflater, viewGroup);
        } else if (viewType == TYPE_MSG_RIGHT) {
            msgHolder = new MsgHolder(false, mInflater, viewGroup);
        } else if (viewType == TYPE_FILE_MSG_LEFT) {
            msgHolder = new FileMsgHolder(true, mInflater, viewGroup);
        } else if (viewType == TYPE_FILE_MSG_RIGHT) {
            msgHolder = new FileMsgHolder(false, mInflater, viewGroup);
        } else if (viewType == TYPE_MEDIA_MSG_LEFT) {
            msgHolder = new MediaMsgHolder(true, mInflater, viewGroup);
        } else if (viewType == TYPE_MEDIA_MSG_RIGHT) {
            msgHolder = new MediaMsgHolder(false, mInflater, viewGroup);
        } else if (viewType == TYPE_GPS_MSG_RIGHT) {
            msgHolder = new GPSMsgHolder(false, mInflater, viewGroup);
        } else/* if (viewType == TYPE_GPS_MSG_LEFT) */ {
            msgHolder = new GPSMsgHolder(true, mInflater, viewGroup);
        }
        return msgHolder;
    }

    @SuppressLint("SetTextI18n")
    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder viewHolder, int position) {
        MessageContent messageContent = fragmentChat.getMessageContents().get(position);
        AbsMsgHolder absMsgHolder = (AbsMsgHolder) viewHolder;
        absMsgHolder.setCheckVisibility(checkMode);
        absMsgHolder.setCheck(messageContent.isChecked());
        // 头像
        if (messageContent.getDevMode() == Device.WINDOWS) {
            absMsgHolder.setHeaderRes(mContext, options, R.drawable.ic_pc);
        } else {
            absMsgHolder.setHeaderRes(mContext, options, R.drawable.ic_phone);
        }
        // 设置文本可自由复制
        absMsgHolder.setTextIsSelectable(messageContent.isTextSelection());
        // 设置消息
        absMsgHolder.setContentText(messageContent.getContent());
        // 设置用户名
        if (messageContent.isLeft()) {
            absMsgHolder.setUserText(messageContent.getUserName());
        } else {
            absMsgHolder.setUserText(messageContent.getToUser() + " ← " + messageContent.getUserName());
        }
        int itemViewType = messageContent.getViewType();
        // 判断为文件
        if (itemViewType == TYPE_FILE_MSG_LEFT || itemViewType == TYPE_FILE_MSG_RIGHT) {
            FileMsgHolder fileMsgHolder = (FileMsgHolder) viewHolder;
            MessageFileContent messageFileContent = (MessageFileContent) messageContent;
            fileMsgHolder.progressBar.setProgress(messageFileContent.getProgress());
            fileMsgHolder.content.setText(messageFileContent.getContent());
            fileMsgHolder.tvSize.setText(FileUtil.computeSize(messageFileContent.getLength()));
            if (messageFileContent.getFileType() == MessageFileContent.FILE_TYPE_FOLDER) {
                fileMsgHolder.fileTypeIcon.setImageDrawable(AppCompatResources.getDrawable(mContext, R.drawable.rc_file_blue_icon));
            } else {
                fileMsgHolder.fileTypeIcon.setImageDrawable(AppCompatResources.getDrawable(mContext, R.drawable.rc_file_icon_file));
            }
            boolean status = !messageFileContent.existStatus(MessageContent.IN);
            fileMsgHolder.progressBar.setVisibility(status ? View.GONE : View.VISIBLE);
            fileMsgHolder.stateTv.setVisibility(status ? View.VISIBLE : View.GONE);
            if (status) {
                fileMsgHolder.stateTv.setText(stateText(messageFileContent.getStateMessage()));
                boolean left = messageContent.isLeft();
                // 状态做成"胶囊徽章": 前置状态图标 + 文字; 右侧蓝色气泡用白色文字(深色徽章衬托), 左侧浅底用对应语义色
                if (messageFileContent.existStatus(MessageContent.SUCCESS)) {
                    TextViewCompat.setCompoundDrawablesRelativeWithIntrinsicBounds(fileMsgHolder.stateTv, R.drawable.ic_status_success, 0, 0, 0);
                    fileMsgHolder.stateTv.setTextColor(left ? leftSuccessColor : Color.WHITE);
                } else if (messageFileContent.existStatus(MessageContent.ERROR)) {
                    TextViewCompat.setCompoundDrawablesRelativeWithIntrinsicBounds(fileMsgHolder.stateTv, R.drawable.ic_status_error, 0, 0, 0);
                    fileMsgHolder.stateTv.setTextColor(left ? errorColor : Color.WHITE);
                } else {
                    // 已取消等其它终态: 不显示图标, 文字沿用信息色
                    TextViewCompat.setCompoundDrawablesRelativeWithIntrinsicBounds(fileMsgHolder.stateTv, 0, 0, 0, 0);
                    fileMsgHolder.stateTv.setTextColor(left ? leftInfoColor : rightInfoColor);
                }
            }
            // 判断为媒体文件
        } else if (itemViewType == TYPE_MEDIA_MSG_LEFT || itemViewType == TYPE_MEDIA_MSG_RIGHT) {
            MediaMsgHolder mediaMsgHolder = (MediaMsgHolder) viewHolder;
            MessageMediaContent mediaContent = (MessageMediaContent) messageContent;
            mediaMsgHolder.tvSize.setText(FileUtil.computeSize(mediaContent.getLength()));
            mediaMsgHolder.progressBar.setProgress(mediaContent.getProgress());
            mediaMsgHolder.videTimeLay.setVisibility(mediaContent.isVideo() ? View.VISIBLE : View.GONE);
            // 判断是否为视频
            if (mediaContent.isVideo()) {
                mediaMsgHolder.videTime.setText(mediaContent.getVideoTime());
            }
            // 判断文件传输是否已完成
            if (mediaContent.existStatus(MessageContent.SUCCESS, MessageContent.ERROR)) {
                mediaMsgHolder.progressBar.setVisibility(View.GONE);
                mediaMsgHolder.stateTv.setVisibility(View.VISIBLE);
                boolean statusSuccess = mediaContent.existStatus(MessageContent.SUCCESS);
                mediaMsgHolder.mediaInfo.setVisibility(statusSuccess ? View.GONE : View.VISIBLE);
                mediaMsgHolder.stateTv.setTextColor(statusSuccess ? (messageContent.isLeft() ? leftSuccessColor : rightSuccessColor) : errorColor);
                mediaMsgHolder.stateTv.setText(stateText(mediaContent.getStateMessage()));
                Glide.with(mContext).load(statusSuccess ? mediaContent.getPath() : ((Drawable) null))
                        .apply(options)
                        .into(mediaMsgHolder.media);
            } else {
                mediaMsgHolder.progressBar.setVisibility(View.VISIBLE);
                mediaMsgHolder.stateTv.setVisibility(View.GONE);
                mediaMsgHolder.mediaInfo.setVisibility(View.VISIBLE);
                Glide.with(mContext).load(R.drawable.image_background)
                        .apply(options)
                        .into(mediaMsgHolder.media);
            }

        } else if (itemViewType == TYPE_TIME_MSG) {
            TimeMsgHolder timeMsgHolder = (TimeMsgHolder) viewHolder;
            MessageTimeContent timeContent = (MessageTimeContent) messageContent;
            long time = timeContent.getCreateTime().getTime();
            boolean today = DateUtils.isToday(time);
            if (today) {
                String timeOfDay = DateUtils.getTimeOfDay(time);
                timeMsgHolder.tvTime.setText(timeOfDay + DateUtils.formatDate(timeContent.getCreateTime(), "HH:mm"));
            } else if (DateUtils.isYesterday(time)) {
                timeMsgHolder.tvTime.setText(mContext.getString(R.string.yesterday) + " " + DateUtils.formatDate(timeContent.getCreateTime(), "HH:mm"));
            } else if (DateUtils.isCurrentMonth(time) || DateUtils.isCurrentYear(time)) {
                timeMsgHolder.tvTime.setText(DateUtils.formatDate(timeContent.getCreateTime(), mContext.getString(R.string.date_pattern_month_day)));
            } else {
                timeMsgHolder.tvTime.setText(DateUtils.formatDate(timeContent.getCreateTime(), mContext.getString(R.string.date_pattern_full)));
            }
        } /*else if (itemViewType == TYPE_GPS_MSG_LEFT || itemViewType == TYPE_GPS_MSG_RIGHT) {
            GPSMsgHolder msgHolder = (GPSMsgHolder) absMsgHolder;
        }*/ else {
            MsgHolder msgHolder = (MsgHolder) absMsgHolder;
            GestureDetector copyDetector = new GestureDetector(mContext, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDoubleTap(MotionEvent event) {
                    mUtil.copyString(messageContent.getContent(), mContext);
                    T.s(R.string.copied_to_clipboard);
                    return true;
                }
            });
            View.OnTouchListener copyTouchListener = (v, event) ->
                    !checkMode && copyDetector.onTouchEvent(event);
            msgHolder.message.setOnTouchListener(null);
            msgHolder.content.setOnTouchListener(null);
            if (messageContent.isTextSelection()) {
                msgHolder.content.setOnTouchListener(copyTouchListener);
            } else {
                msgHolder.message.setOnTouchListener(copyTouchListener);
            }
            if (msgHolder.checkBox != null) {
                // checkbox 仅作为选中状态指示，点击由整条 item 统一处理，避免重复触发
                msgHolder.checkBox.setClickable(false);
                msgHolder.checkBox.setFocusable(false);
            } else {
                messageContent.setChecked(false);
            }
        }
        viewHolder.itemView.setOnClickListener((v) -> {
            if (checkMode) {
                // 多选模式下点击 item 任意位置切换选中状态
                if (absMsgHolder instanceof MsgHolder) {
                    MsgHolder msgHolder = (MsgHolder) absMsgHolder;
                    if (msgHolder.checkBox != null) {
                        boolean newCheck = !messageContent.isChecked();
                        messageContent.setChecked(newCheck);
                        msgHolder.checkBox.setChecked(newCheck);
                        if (mCheckedChangeListener != null) {
                            mCheckedChangeListener.onItemCheckedChanged(newCheck, messageContent, position);
                        }
                    }
                }
            } else if (mListener != null) {
                mListener.onItemClick(messageContent, position);
            }
        });
        viewHolder.itemView.setOnLongClickListener((v) -> {
            if (mLongListener != null)
                return mLongListener.onItemLongClick(messageContent, viewHolder.itemView, position);
            return false;
        });

    }

    public boolean isCheckMode() {
        return checkMode;
    }

    public void setCheckMode(boolean checkMode) {
        this.checkMode = checkMode;
        refresh();
    }

    public int getDataPosition(MessageContent messageContent) {
        List<MessageContent> messageContents = fragmentChat.getMessageContents();
        if (messageContents == null || messageContents.isEmpty())
            return -1;
        // V5 断点续传: 文件记录以稳定的 fileId 为准,
        // 续传时发送端/接收端都用同一个 fileId, 需命中之前那条记录而不是新增。
        String fileId = (messageContent instanceof MessageFileContent)
                ? ((MessageFileContent) messageContent).getFileId() : null;
        String id = messageContent.getId();
        for (int i = messageContents.size() - 1; i >= 0; i--) {
            MessageContent item = messageContents.get(i);
            if (id != null && id.equals(item.getId()))
                return i;
            if (fileId != null && item instanceof MessageFileContent
                    && fileId.equals(((MessageFileContent) item).getFileId()))
                return i;
        }
        return -1;
    }


    @Override
    public int getItemViewType(int position) {
        return fragmentChat.getMessageContents().get(position).getViewType();
    }

    @SuppressLint("NotifyDataSetChanged")
    public void refresh() {
        notifyDataSetChanged();
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public int getItemCount() {
        if (fragmentChat.getMessageContents() == null || fragmentChat.getMessageContents().isEmpty())
            return 0;
        return fragmentChat.getMessageContents().size();
    }

    public void setOnItemLongClickListener(OnItemLongClickListener mLongListener) {
        this.mLongListener = mLongListener;
    }

    public interface OnItemClickListener {
        void onItemClick(MessageContent messageContent, int position);
    }

    public interface OnCheckedChangeListener {
        void onItemCheckedChanged(boolean check, MessageContent messageContent, int position);
    }

    public void setOnCheckedChangeListener(OnCheckedChangeListener mCheckedChangeListener) {
        this.mCheckedChangeListener = mCheckedChangeListener;
    }

    public void setOnItemClickListener(OnItemClickListener mListener) {
        this.mListener = mListener;
    }

    public interface OnItemLongClickListener {
        boolean onItemLongClick(MessageContent messageContent, View view, int position);
    }

    private static int resolveThemeAttr(Context context, int attrRes) {
        TypedValue typedValue = new TypedValue();
        if (context.getTheme().resolveAttribute(attrRes, typedValue, true)) {
            return typedValue.data;
        }
        return 0;
    }

    /**
     * 传输状态文案：库里存的是写入当时的中文，
     * 这里在显示时映射一次，换语言后旧记录也能跟着翻。
     */
    private String stateText(String raw) {
        if (raw == null) {
            return null;
        }
        switch (raw) {
            case "发送成功":
                return mContext.getString(R.string.send_success);
            case "发送失败":
                return mContext.getString(R.string.send_failed);
            case "接收成功":
                return mContext.getString(R.string.recv_success);
            case "接收失败":
                return mContext.getString(R.string.recv_failed);
            case "未完成":
                return mContext.getString(R.string.state_incomplete);
            case "文件已被删除":
                return mContext.getString(R.string.state_file_deleted);
            default:
                return raw;
        }
    }
}
