package com.ariana.launcher.ui;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.TextView;

import com.ariana.launcher.R;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class AgentTaskAdapter extends BaseAdapter {

    public enum TaskStatus {
        ACTIVE, PENDING, COMPLETED, FAILED
    }

    public static class AgentTask {
        public final String id;
        public String name;
        public String detail;
        public TaskStatus status;
        public int iconResId;
        public long timestampMs;

        public AgentTask(String id, String name, String detail, TaskStatus status,
                         int iconResId, long timestampMs) {
            this.id = id;
            this.name = name;
            this.detail = detail;
            this.status = status;
            this.iconResId = iconResId;
            this.timestampMs = timestampMs;
        }
    }

    public interface OnTaskClickListener {
        void onTaskClick(AgentTask task);
    }

    private static final int COLOR_GREEN = 0xFF00E676;
    private static final int COLOR_AMBER = 0xFFFFB300;
    private static final int COLOR_CYAN  = 0xFF00E5FF;
    private static final int COLOR_RED   = 0xFFFF1744;

    private final CopyOnWriteArrayList<AgentTask> tasks = new CopyOnWriteArrayList<AgentTask>();
    private OnTaskClickListener listener;

    public void setOnTaskClickListener(OnTaskClickListener listener) {
        this.listener = listener;
    }

    @Override
    public int getCount() {
        return tasks.size();
    }

    @Override
    public AgentTask getItem(int position) {
        return tasks.get(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        TaskViewHolder holder;
        if (convertView == null) {
            LayoutInflater inflater = LayoutInflater.from(parent.getContext());
            convertView = inflater.inflate(R.layout.item_agent_task, parent, false);
            holder = new TaskViewHolder();
            holder.icon = (ImageView) convertView.findViewById(R.id.task_icon);
            holder.taskName = (TextView) convertView.findViewById(R.id.task_name);
            holder.taskDetail = (TextView) convertView.findViewById(R.id.task_detail);
            holder.statusDot = convertView.findViewById(R.id.status_indicator);
            holder.timestamp = (TextView) convertView.findViewById(R.id.task_timestamp);
            convertView.setTag(holder);
        } else {
            holder = (TaskViewHolder) convertView.getTag();
        }

        final AgentTask task = tasks.get(position);

        holder.taskName.setText(task.name);
        holder.taskDetail.setText(task.detail);
        if (task.iconResId != 0) {
            holder.icon.setImageResource(task.iconResId);
        }
        holder.timestamp.setText(formatRelativeTime(task.timestampMs));

        int dotColor;
        switch (task.status) {
            case ACTIVE:
                dotColor = COLOR_GREEN;
                break;
            case PENDING:
                dotColor = COLOR_AMBER;
                break;
            case COMPLETED:
                dotColor = COLOR_CYAN;
                break;
            case FAILED:
                dotColor = COLOR_RED;
                break;
            default:
                dotColor = COLOR_CYAN;
                break;
        }
        holder.statusDot.setBackgroundColor(dotColor);

        convertView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (listener != null) {
                    listener.onTaskClick(task);
                }
            }
        });

        return convertView;
    }

    public void addTask(AgentTask task) {
        tasks.add(task);
        notifyDataSetChanged();
    }

    public void updateTask(String taskId, TaskStatus newStatus, String newDetail) {
        for (int i = 0; i < tasks.size(); i++) {
            AgentTask t = tasks.get(i);
            if (t.id.equals(taskId)) {
                t.status = newStatus;
                if (newDetail != null) {
                    t.detail = newDetail;
                }
                t.timestampMs = System.currentTimeMillis();
                notifyDataSetChanged();
                return;
            }
        }
    }

    public void removeTask(String taskId) {
        for (int i = 0; i < tasks.size(); i++) {
            if (tasks.get(i).id.equals(taskId)) {
                tasks.remove(i);
                notifyDataSetChanged();
                return;
            }
        }
    }

    public void clearTasks() {
        tasks.clear();
        notifyDataSetChanged();
    }

    public List<AgentTask> getTasks() {
        return new ArrayList<AgentTask>(tasks);
    }

    private static String formatRelativeTime(long timestampMs) {
        long now = System.currentTimeMillis();
        long diffMs = now - timestampMs;
        if (diffMs < 0) diffMs = 0;

        long seconds = diffMs / 1000;
        if (seconds < 10) return "just now";
        if (seconds < 60) return seconds + "s ago";

        long minutes = seconds / 60;
        if (minutes < 60) return minutes + "m ago";

        long hours = minutes / 60;
        if (hours < 24) return hours + "h ago";

        long days = hours / 24;
        return days + "d ago";
    }

    private static class TaskViewHolder {
        ImageView icon;
        TextView taskName;
        TextView taskDetail;
        View statusDot;
        TextView timestamp;
    }
}
