package com.leafmark.reader.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.view.View
import android.widget.RemoteViews
import com.leafmark.reader.R
import com.leafmark.reader.core.App
import com.leafmark.reader.reader.ReaderActivity
import kotlinx.coroutines.launch

class ContinueWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) {
        val done = goAsync()
        App.library.scope.launch { try { draw(c) } finally { done.finish() } }
    }
    companion object {
        fun refresh(c: Context) { val a = c.applicationContext; App.library.scope.launch { draw(a) } }
        private fun draw(c: Context) {
            val m = AppWidgetManager.getInstance(c) ?: return
            val name = ComponentName(c, ContinueWidget::class.java)
            if (m.getAppWidgetIds(name).isEmpty()) return
            val b = App.library.db.books().filter { it.opened > 0 && !it.trashed }.maxByOrNull { it.opened }
            val v = RemoteViews(c.packageName, R.layout.widget)
            v.setTextViewText(R.id.title, b?.title ?: c.getString(R.string.widget_empty))
            v.setTextViewText(R.id.author, b?.author.orEmpty())
            v.setViewVisibility(R.id.progress, if (b == null) View.GONE else View.VISIBLE)
            v.setProgressBar(R.id.progress, 100, ((b?.progress ?: 0f) * 100).toInt(), false)
            val bmp = b?.takeIf { it.cover }?.let { BitmapFactory.decodeFile(App.library.coverFile(it.id).path, BitmapFactory.Options().apply { inSampleSize = 2 }) }
            if (bmp != null) v.setImageViewBitmap(R.id.cover, bmp) else v.setImageViewResource(R.id.cover, R.drawable.ic_leaf)
            val i = if (b != null) ReaderActivity.intent(c, b.id) else Intent(c, MainActivity::class.java)
            v.setOnClickPendingIntent(R.id.root, PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            m.updateAppWidget(name, v)
        }
    }
}
