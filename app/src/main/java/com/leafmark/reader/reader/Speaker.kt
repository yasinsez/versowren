package com.leafmark.reader.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.leafmark.reader.R
import com.leafmark.reader.core.App
import java.util.Locale

data class Sentence(val start: Int, val end: Int, val text: String)

/** Read-aloud engine. The open reader supplies the text; the service keeps it alive in the background. */
object Speaker {
    interface Source {
        val title: String
        val subtitle: String
        val language: String
        /** Called with (-1, -1) when speech stops. */
        fun highlight(s: Int, e: Int)
        /** The voice has reached character [k] of the sentence starting at [s]. */
        fun word(s: Int, k: Int) {}
        /** Move to the next chapter or page and call [play] again; false at the end of the book. */
        fun advance(): Boolean
        val reopen: Intent
    }

    var active by mutableStateOf(false); private set
    var playing by mutableStateOf(false); private set
    var sleepAt by mutableStateOf(0L)
    var sleepMinutes by mutableStateOf(0)
    fun sleepIn(minutes: Int) { sleepMinutes = minutes; sleepAt = if (minutes == 0) 0 else System.currentTimeMillis() + minutes * 60_000L }
    var error by mutableStateOf<String?>(null)
    var voices by mutableStateOf<List<Voice>>(emptyList()); private set
    var source: Source? = null; private set

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var list = emptyList<Sentence>()
    private var at = 0
    private var gen = 0
    private lateinit var app: Context
    private var resumeOnFocus = false
    private var focus: AudioFocusRequest? = null
    internal var changed: () -> Unit = {}

    fun play(ctx: Context, src: Source, sentences: List<Sentence>, from: Int) {
        app = ctx.applicationContext
        source = src
        list = sentences
        at = sentences.indexOfFirst { it.end > from }.let { if (it < 0) sentences.size else it }
        active = true
        playing = true
        if (sleepAt != 0L && System.currentTimeMillis() > sleepAt) sleepAt = 0
        ContextCompat.startForegroundService(app, Intent(app, SpeakService::class.java))
        if (tts == null) init() else if (ready) speak()
        changed()
    }

    private fun init() {
        tts = TextToSpeech(app) { status -> main.post {
            if (status != TextToSpeech.SUCCESS) { error = "No text-to-speech engine is available on this device."; stop(); return@post }
            ready = true
            tts?.setAudioAttributes(attrs)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                private fun mine(id: String?, f: (Int) -> Unit) = main.post { val p = id?.split(':') ?: return@post; if (p[0].toInt() == gen && playing) f(p[1].toInt()) }
                override fun onStart(id: String?) { mine(id) { i -> started = true; at = i; list.getOrNull(i)?.let { source?.highlight(it.start, it.end); began = SystemClock.elapsedRealtime(); if (!exact) estimate(gen, i) } } }
                override fun onRangeStart(id: String?, start: Int, end: Int, frame: Int) { mine(id) { i -> exact = true; list.getOrNull(i)?.let { source?.word(it.start, start) } } }
                override fun onDone(id: String?) { mine(id) { i -> learn(i); if (sleepAt != 0L && System.currentTimeMillis() >= sleepAt) { sleepAt = 0; at = i + 1; pause() } else if (i + 1 >= list.size) { at = list.size; next() } else if (i + 1 >= queued) enqueue(i + 1) } }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { mine(id) { i -> error = "The speech engine could not read this text."; at = i; pause() } }
            })
            if (active && playing) speak()
        } }
    }

    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    private fun configure() {
        val t = tts ?: return
        val lang = source?.language.orEmpty()
        if (lang.isNotEmpty()) { val l = Locale.forLanguageTag(lang.replace('_', '-')); if (t.isLanguageAvailable(l) >= TextToSpeech.LANG_AVAILABLE) t.language = l }
        voices = runCatching { t.voices.orEmpty().filter { !it.isNetworkConnectionRequired && (lang.isEmpty() || it.locale.language == Locale.forLanguageTag(lang).language) }.sortedBy { it.name } }.getOrDefault(emptyList())
        voices.firstOrNull { it.name == App.prefs.ttsVoice }?.let { t.voice = it }
        t.setSpeechRate(App.prefs.ttsRate)
        t.setPitch(App.prefs.ttsPitch)
    }

    // Engines that do not report each word are followed by their usual speed instead.
    private var exact = false
    private var began = 0L
    private var pace = 0f // characters per second at normal speed
    private fun learn(i: Int) { val n = list.getOrNull(i)?.text?.length ?: return; val s = (SystemClock.elapsedRealtime() - began) / 1000f; if (n > 40 && s > 1) pace = n / s / App.prefs.ttsRate }
    private fun estimate(g: Int, i: Int) {
        val x = list.getOrNull(i) ?: return
        if (exact || g != gen || !playing || at != i) return
        val k = ((SystemClock.elapsedRealtime() - began) / 1000f * (if (pace > 0) pace else 14f) * App.prefs.ttsRate).toInt()
        source?.word(x.start, k.coerceIn(0, x.text.length - 1))
        main.postDelayed({ estimate(g, i) }, 400)
    }

    private var queued = 0
    private fun speak() {
        if (!takeFocus()) { pause(); return }
        gen++
        tts?.stop()
        configure()
        if (at >= list.size) return next()
        enqueue(at)
        // Some engines accept text but never speak, for example before their voice data is installed.
        val g = gen
        started = false
        main.postDelayed({ if (g == gen && playing && !started) silent() }, 10_000)
    }
    private var started = false
    private fun silent() { error = "The speech engine is not producing any sound. Its voice data may be missing; check the system speech settings."; pause() }
    /** Hand the engine a few sentences ahead so there is no gap between them. */
    private fun enqueue(from: Int) {
        queued = minOf(list.size, from + 3)
        val ok = (from until queued).all { tts?.speak(list[it].text, TextToSpeech.QUEUE_ADD, null, "$gen:$it") == TextToSpeech.SUCCESS }
        if (!ok) return silent()
    }
    private fun next() { gen++; if (source?.advance() != true) stop() }

    fun toggle() = if (playing) pause() else resume()
    fun pause() { if (!active) return; playing = false; gen++; tts?.stop(); App.library.cloudSoon(1500); changed() }
    fun resume() { if (!active) return; playing = true; if (ready) speak(); changed() }
    fun skip(d: Int) { if (!active) return; at = (at + d).coerceIn(0, list.size); if (playing && ready) speak() else list.getOrNull(at)?.let { source?.highlight(it.start, it.end) } }
    fun retune() { if (playing && ready) speak() }
    fun stop() {
        gen++; exact = false; pace = 0f
        tts?.stop(); tts?.shutdown(); tts = null; ready = false
        active = false; playing = false; sleepAt = 0
        source?.highlight(-1, -1); source = null; list = emptyList()
        App.library.cloudSoon(1500) // the place where the voice stopped
        focus?.let { app.getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }; focus = null
        changed()
    }

    private fun takeFocus(): Boolean {
        if (focus != null) return true
        val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attrs).setWillPauseWhenDucked(true).setOnAudioFocusChangeListener({ c ->
            when (c) {
                AudioManager.AUDIOFOCUS_LOSS -> { resumeOnFocus = false; focus = null; pause() }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> { resumeOnFocus = playing; pause() }
                AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocus) { resumeOnFocus = false; resume() }
            }
        }, main).build()
        return (app.getSystemService(AudioManager::class.java).requestAudioFocus(r) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED).also { if (it) focus = r }
    }
}

class SpeakService : Service() {
    private lateinit var session: MediaSessionCompat
    private val noisy = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = Speaker.pause() }

    override fun onBind(i: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("speak", "Read aloud", NotificationManager.IMPORTANCE_LOW))
        session = MediaSessionCompat(this, "leafmark").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = Speaker.resume()
                override fun onPause() = Speaker.pause()
                override fun onSkipToNext() = Speaker.skip(1)
                override fun onSkipToPrevious() = Speaker.skip(-1)
                override fun onStop() = Speaker.stop()
            })
            isActive = true
        }
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        Speaker.changed = ::update
    }
    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        // Always enter the foreground first: the system requires it even when we are about to stop.
        ServiceCompat.startForeground(this, 7, note(), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        when (i?.action) { "toggle" -> Speaker.toggle(); "next" -> Speaker.skip(1); "prev" -> Speaker.skip(-1); "stop" -> Speaker.stop() }
        update()
        return START_NOT_STICKY
    }
    private fun update() {
        if (!Speaker.active) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return }
        session.setPlaybackState(PlaybackStateCompat.Builder().setActions(PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_STOP)
            .setState(if (Speaker.playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f).build())
        session.setMetadata(MediaMetadataCompat.Builder().putString(MediaMetadataCompat.METADATA_KEY_TITLE, Speaker.source?.title.orEmpty()).putString(MediaMetadataCompat.METADATA_KEY_ARTIST, Speaker.source?.subtitle.orEmpty()).build())
        getSystemService(NotificationManager::class.java).notify(7, note())
    }
    private fun act(a: String) = PendingIntent.getService(this, a.hashCode(), Intent(this, SpeakService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)
    private fun note(): Notification = NotificationCompat.Builder(this, "speak").setSmallIcon(R.drawable.ic_leaf).setContentTitle(Speaker.source?.title ?: getString(R.string.app_name)).setContentText(Speaker.source?.subtitle)
        .setContentIntent(Speaker.source?.reopen?.let { PendingIntent.getActivity(this, 1, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }).setOngoing(Speaker.playing).setSilent(true)
        .addAction(R.drawable.ic_prev, "Previous sentence", act("prev")).addAction(if (Speaker.playing) R.drawable.ic_pause else R.drawable.ic_play, if (Speaker.playing) "Pause" else "Play", act("toggle")).addAction(R.drawable.ic_next, "Next sentence", act("next")).addAction(R.drawable.ic_close, "Stop", act("stop"))
        .setStyle(MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2)).build()
    override fun onDestroy() { Speaker.changed = {}; unregisterReceiver(noisy); session.release(); super.onDestroy() }
}
