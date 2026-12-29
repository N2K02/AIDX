package com.aidx.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.widget.RemoteViews

/** Home screen widget with the video watched last. */
class ContinueWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = ids.forEach { manager.updateAppWidget(it, view(context)) }

    companion object {
        fun refresh(context: Context) = runCatching {
            val manager = AppWidgetManager.getInstance(context) ?: return@runCatching
            val name = ComponentName(context, ContinueWidget::class.java)
            if (manager.getAppWidgetIds(name).isNotEmpty()) manager.updateAppWidget(name, view(context))
        }

        private fun view(context: Context) = RemoteViews(context.packageName, R.layout.widget_continue).apply {
            val v = RecentVideos(context).load().firstOrNull()
            setTextViewText(R.id.widget_label, context.getString(if (v == null) R.string.app_name else R.string.widget_continue))
            setTextViewText(R.id.widget_title, v?.title ?: context.getString(R.string.widget_nothing))
            setProgressBar(R.id.widget_progress, 1000, ((v?.progress ?: 0f) * 1000).toInt(), false)
            val intent = if (v == null) android.content.Intent(context, MainActivity::class.java) else PlayerActivity.intent(context, Uri.parse(v.uri))
            setOnClickPendingIntent(R.id.widget_root, PendingIntent.getActivity(context, 7, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
    }
}
