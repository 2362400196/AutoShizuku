package com.shizuku.toolbox.ui;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.shizuku.toolbox.R;
import com.shizuku.toolbox.model.AppEntry;
import com.shizuku.toolbox.util.Ui;

import java.util.ArrayList;
import java.util.List;

public class AppListAdapter extends RecyclerView.Adapter<AppListAdapter.ViewHolder> {

    public interface OnAppClickListener {
        void onAppClick(AppEntry entry);
    }

    private final List<AppEntry> items = new ArrayList<>();
    private final OnAppClickListener listener;

    public AppListAdapter(OnAppClickListener listener) {
        this.listener = listener;
    }

    public void submit(List<AppEntry> entries) {
        items.clear();
        items.addAll(entries);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_app, parent, false);
        return new ViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        AppEntry entry = items.get(position);
        Context context = holder.itemView.getContext();

        holder.tvLabel.setText(entry.label);
        holder.tvPackage.setText(entry.packageName);
        if (entry.icon != null) {
            holder.ivIcon.setImageDrawable(entry.icon);
        } else {
            holder.ivIcon.setImageResource(R.drawable.ic_apps);
        }

        if (entry.systemApp) {
            holder.tvBadge.setText("系统");
            Ui.pill(holder.tvBadge,
                    ContextCompat.getColor(context, R.color.tertiaryContainer),
                    ContextCompat.getColor(context, R.color.onTertiaryContainer));
        } else {
            holder.tvBadge.setText("用户");
            Ui.pill(holder.tvBadge,
                    ContextCompat.getColor(context, R.color.primaryContainer),
                    ContextCompat.getColor(context, R.color.onPrimaryContainer));
        }

        holder.itemView.setOnClickListener(v -> listener.onAppClick(entry));
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class ViewHolder extends RecyclerView.ViewHolder {
        final ImageView ivIcon;
        final TextView tvLabel;
        final TextView tvPackage;
        final TextView tvBadge;

        ViewHolder(@NonNull View itemView) {
            super(itemView);
            ivIcon = itemView.findViewById(R.id.iv_icon);
            tvLabel = itemView.findViewById(R.id.tv_label);
            tvPackage = itemView.findViewById(R.id.tv_package);
            tvBadge = itemView.findViewById(R.id.tv_badge);
        }
    }
}
