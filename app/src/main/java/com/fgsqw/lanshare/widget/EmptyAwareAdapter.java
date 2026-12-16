package com.fgsqw.lanshare.widget;

import android.view.View;

import androidx.recyclerview.widget.RecyclerView;

/**
 * 带空态占位的适配器基类。
 * 各列表的刷新点分散在数据回调、选择模式切换等多处，逐个通知入口补占位容易漏；
 * RecyclerView.Adapter.notifyDataSetChanged 是 final 没法重写，所以走数据观察者，
 * 任何一次刷新通知都会回调过来，再按条目数切换占位视图。
 * 一个列表可能先后挂不同适配器（相册的目录网格和目录内的图片网格），
 * 所以同步前先确认自己还挂在这个列表上，否则被换掉的适配器一刷新就会把占位盖到当前列表上。
 */
public abstract class EmptyAwareAdapter<VH extends RecyclerView.ViewHolder> extends RecyclerView.Adapter<VH> {

    private RecyclerView hostList;
    private View emptyView;
    private boolean observerBound;

    private final RecyclerView.AdapterDataObserver emptyObserver = new RecyclerView.AdapterDataObserver() {
        @Override
        public void onChanged() {
            syncEmptyView();
        }

        @Override
        public void onItemRangeChanged(int positionStart, int itemCount) {
            syncEmptyView();
        }

        @Override
        public void onItemRangeInserted(int positionStart, int itemCount) {
            syncEmptyView();
        }

        @Override
        public void onItemRangeRemoved(int positionStart, int itemCount) {
            syncEmptyView();
        }

        @Override
        public void onItemRangeMoved(int fromPosition, int toPosition, int itemCount) {
            syncEmptyView();
        }
    };

    public void bindEmptyView(RecyclerView recyclerView, View view) {
        hostList = recyclerView;
        emptyView = view;
        if (!observerBound) {
            registerAdapterDataObserver(emptyObserver);
            observerBound = true;
        }
        syncEmptyView();
    }

    private void syncEmptyView() {
        if (emptyView == null) {
            return;
        }
        if (hostList != null && hostList.getAdapter() != this) {
            return;
        }
        emptyView.setVisibility(getItemCount() == 0 ? View.VISIBLE : View.GONE);
    }
}
