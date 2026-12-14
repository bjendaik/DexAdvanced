package com.dexadvanced.notifications;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;

/** All app-process foreground services and notices publish to the same notification. */
public final class ActivityNotifications {
    public enum Slot { DISPLAY_TRIAL, UPDATE, SPEN, BYPASS, WEB, DISPLAY, PHONE_MIRROR, MULTI_MONITOR, RECOVERY }

    public record Entry(String title, String detail, PendingIntent open, List<Notification.Action> actions) {
        public Entry(String title, String detail, PendingIntent open, Notification.Action... actions) {
            this(title, detail, open, List.of(actions));
        }

        String line() { return detail.isEmpty() ? title : title + " · " + detail; }
    }

    private static final int ID = 945;
    private static final String CHANNEL = "dex_activity";
    private static final EnumSet<Slot> foreground = EnumSet.noneOf(Slot.class);
    private static final EnumMap<Slot, Entry> entries = new EnumMap<>(Slot.class);

    private ActivityNotifications() {}

    public static synchronized void start(Service service, Slot slot, Entry entry, int type) {
        boolean added = foreground.add(slot);
        Entry previous = entries.put(slot, entry);
        try {
            NotificationManager manager = service.getSystemService(NotificationManager.class);
            ensureChannel(manager, service);
            Notification notification = build(service);
            if (type == 0) service.startForeground(ID, notification);
            else service.startForeground(ID, notification, type);
        } catch (RuntimeException error) {
            if (added) foreground.remove(slot);
            if (previous == null) entries.remove(slot);
            else entries.put(slot, previous);
            throw error;
        }
    }

    public static synchronized void update(Context context, Slot slot, Entry entry) {
        if (foreground.contains(slot)) setNotice(context, slot, entry);
    }

    public static synchronized void stop(Service service, Slot slot) {
        if (!foreground.remove(slot)) return;
        entries.remove(slot);
        // Release this service's association while leaving the shared notification for other modules.
        service.stopForeground(Service.STOP_FOREGROUND_DETACH);
        publish(service);
    }

    public static synchronized void setNotice(Context context, Slot slot, Entry entry) {
        Entry previous = entry == null ? entries.remove(slot) : entries.put(slot, entry);
        if (!Objects.equals(previous, entry)) publish(context);
    }

    public static boolean enabled(Context context) {
        return enabled(context, CHANNEL);
    }

    /** Checks the app permission and the selected channel without creating the channel. */
    public static boolean enabled(Context context, String channelId) {
        if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(channelId);
        return manager.areNotificationsEnabled() && (channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE);
    }

    private static void ensureChannel(NotificationManager manager, Context context) {
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL, AppLocales.localizedContext(context).getString(R.string.dex_activity_channel),
                NotificationManager.IMPORTANCE_LOW));
    }

    @SuppressLint("MissingPermission") // enabled() checks the Android notification permission.
    private static void publish(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (foreground.isEmpty() && entries.isEmpty()) {
            manager.cancel(ID);
            return;
        }
        if (!enabled(context)) return;
        ensureChannel(manager, context);
        manager.notify(ID, build(context));
    }

    private static Notification build(Context context) {
        context = AppLocales.localizedContext(context);
        List<Entry> visible = entries.values().stream().filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toList());
        String summary = visible.isEmpty() ? context.getString(R.string.dex_activity_background) : visible.get(0).line();
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        PendingIntent target = launch == null ? null : PendingIntent.getActivity(context, ID,
                launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        if (!visible.isEmpty() && visible.get(0).open() != null) target = visible.get(0).open();
        Notification.Builder notification = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(context.getApplicationInfo().icon)
                .setContentTitle(context.getString(R.string.dex_activity_title))
                .setContentText(summary)
                .setContentIntent(target)
                .setOnlyAlertOnce(true)
                .setOngoing(!foreground.isEmpty())
                .setAutoCancel(foreground.isEmpty())
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PRIVATE);
        if (visible.size() > 1) {
            Notification.InboxStyle expanded = new Notification.InboxStyle();
            for (Entry entry : visible) expanded.addLine(entry.line());
            notification.setStyle(expanded);
        } else {
            notification.setStyle(new Notification.BigTextStyle().bigText(summary));
        }
        int actions = 0;
        for (Entry entry : visible) {
            for (Notification.Action action : entry.actions()) {
                if (actions == 3) return notification.build();
                notification.addAction(action);
                actions++;
            }
        }
        return notification.build();
    }
}
