package com.leafmark.reader.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.content.IntentCompat
import com.leafmark.reader.core.App
import com.leafmark.reader.reader.ReaderActivity
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Receives files opened or shared from other apps, imports them, then shows the reader. */
class OpenActivity : ComponentActivity() {
    private val scope = MainScope()
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        val u: Uri = (if (intent.action == Intent.ACTION_SEND) IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) else intent.data) ?: return finish()
        // Never let another app make us read our own private files through a file path.
        if (u.scheme == "file" && u.path.orEmpty().let { java.io.File(it).canonicalPath }.startsWith(applicationInfo.dataDir)) return finish()
        setContent { AppTheme { Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() } } }
        scope.launch {
            runCatching { App.library.import(u) }.onSuccess { startActivity(ReaderActivity.intent(this@OpenActivity, it).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) /* our own task, not the other app's */ }
                .onFailure { Toast.makeText(this@OpenActivity, "Cannot open this file: ${it.message}", Toast.LENGTH_LONG).show() }
            finish()
        }
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
