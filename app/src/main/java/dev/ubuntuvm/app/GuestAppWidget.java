package dev.ubuntuvm.app;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.RemoteViews;

/** Keeps home screen widgets created by earlier versions working. */
public final class GuestAppWidget extends AppWidgetProvider {
    private static final String APP_ID = "app_id";
    private static final String APP_NAME = "app_name";

    @Override
    public void onUpdate(Context context, AppWidgetManager widgets, int[] ids) {
        SharedPreferences saved = preferences(context);
        for (int id : ids) {
            String appId = saved.getString(APP_ID + id, null);
            String name = saved.getString(APP_NAME + id, null);
            if (appId != null && name != null) update(context, widgets, id, new GuestApps.Application(appId, name));
        }
    }

    @Override
    public void onDeleted(Context context, int[] ids) {
        SharedPreferences.Editor saved = preferences(context).edit();
        for (int id : ids) saved.remove(APP_ID + id).remove(APP_NAME + id);
        saved.apply();
    }

    private static void update(Context context, AppWidgetManager widgets, int id, GuestApps.Application app) {
        RemoteViews views = views(context, app);
        Intent intent = GuestAppActivity.launchIntent(context, app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent open = PendingIntent.getActivity(context, id, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        views.setOnClickPendingIntent(android.R.id.background, open);
        widgets.updateAppWidget(id, views);
    }

    private static RemoteViews views(Context context, GuestApps.Application app) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.guest_app_widget);
        views.setTextViewText(R.id.guest_app_widget_name, app.name());
        views.setContentDescription(android.R.id.background,
                context.getString(R.string.vm_guest_app_widget_open, app.name()));
        return views;
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("guest_app_widgets", Context.MODE_PRIVATE);
    }
}
