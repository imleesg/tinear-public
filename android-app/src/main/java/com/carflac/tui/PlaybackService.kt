package com.carflac.tui
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.IBinder
import android.os.SystemClock
import android.view.KeyEvent
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
class PlaybackService : Service() {
private val monitor=android.os.Handler(android.os.Looper.getMainLooper())
private val sample=object:Runnable {
    override fun run(){
        val rt=Runtime.getRuntime()
        diagnostic("memory java_kb=${(rt.totalMemory()-rt.freeMemory())/1024} native_kb=${android.os.Debug.getNativeHeapAllocatedSize()/1024}")
        monitor.postDelayed(this,30000L)
    }
}
private lateinit var audioManager: AudioManager
private lateinit var focusRequest: AudioFocusRequest
private lateinit var mediaSession: MediaSessionCompat
private val playbackUpdates = object : Runnable {
    override fun run() {
        publishPlaybackState()
        monitor.postDelayed(this, 500L)
    }
}

private fun publishPlaybackState() {
    val status = NativeEngine.pollStatus().split('|')
    val state = when (status.firstOrNull()) {
        "PLAY" -> PlaybackStateCompat.STATE_PLAYING
        "PAUSE" -> PlaybackStateCompat.STATE_PAUSED
        else -> PlaybackStateCompat.STATE_STOPPED
    }
    val position = status.getOrNull(4)?.toLongOrNull() ?: 0L
    mediaSession.setPlaybackState(
        PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_STOP or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
            )
            .setState(state, position, if (state == PlaybackStateCompat.STATE_PLAYING) 1f else 0f,
                SystemClock.elapsedRealtime())
            .build()
    )
}

override fun onCreate() {
super.onCreate()
diagnostic("service_start v1.12")
monitor.post(sample)
NativeEngine.setOutputBoost(getSharedPreferences("library", MODE_PRIVATE).getInt("output_boost_db", 0))
audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
.setAudioAttributes(
AudioAttributes.Builder()
.setUsage(AudioAttributes.USAGE_MEDIA)
.setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
.build()
)
.setOnAudioFocusChangeListener { change ->
diagnostic("audio_focus change=$change")
handleFocus(change)
}
.build()
mediaSession = MediaSessionCompat(this, "TINEAR").apply {
setCallback(object : MediaSessionCompat.Callback() {
override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
    @Suppress("DEPRECATION")
    val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
        ?: return super.onMediaButtonEvent(mediaButtonIntent)
    val operation = when (event.keyCode) {
        KeyEvent.KEYCODE_MEDIA_PAUSE -> "pause"
        KeyEvent.KEYCODE_MEDIA_STOP -> "stop"
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "toggle"
        else -> return super.onMediaButtonEvent(mediaButtonIntent)
    }
    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
        command(operation)
    }
    return true
}
override fun onPlay() {
diagnostic("media_Play")
CarFlacWidget.schedule(this@PlaybackService)
command("play")
}
override fun onPause() {
diagnostic("media_Pause")
command("pause")
}
override fun onStop() {
command("stop")
}
override fun onSkipToNext() {
diagnostic("media_SkipToNext")
CarFlacWidget.schedule(this@PlaybackService)
command("next")
}
override fun onSkipToPrevious() {
diagnostic("media_SkipToPrevious")
CarFlacWidget.schedule(this@PlaybackService)
command("prev")
}
})
isActive = true
}
live=this
playbackUpdates.run()
createNotificationChannel()
startForeground(
101,
Notification.Builder(this, "flac_tui")
.setContentTitle(getString(R.string.app_name))
.setContentText("로컬 음악 재생")
.setSmallIcon(android.R.drawable.ic_media_play)
.build()
)
}
companion object {
    @Volatile private var live:PlaybackService?=null
    fun control(op:String,path:String="",index:Int=-1):Boolean {
        // A cold widget launch posts service creation to the main thread.
        if(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper()){
            for(i in 0 until 25){if(live!=null)break; Thread.sleep(20)}
        }
        return live?.command(op,path,index)?:false
    }
}
private var resumeOnGain=false
private var focused=false
@Synchronized private fun handleFocus(change:Int){
    if(live!==this)return
    when(change){
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> NativeEngine.setDucking(true)
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,AudioManager.AUDIOFOCUS_LOSS -> {
            focused=false
            val playing=NativeEngine.pauseOutput(true)
            resumeOnGain=change==AudioManager.AUDIOFOCUS_LOSS_TRANSIENT && (playing || resumeOnGain)
            NativeEngine.setDucking(false)
        }
        AudioManager.AUDIOFOCUS_GAIN -> {
            focused=true
            NativeEngine.setDucking(false)
            val resume=resumeOnGain
            resumeOnGain=false
            if(resume && NativeEngine.pollStatus().startsWith("PAUSE|")){
                diagnostic("focus_resume success=${NativeEngine.togglePlayPause()}")
            }
        }
    }
    CarFlacWidget.schedule(this)
}
@Synchronized private fun command(op:String,path:String="",index:Int=-1):Boolean {
    if(live!==this)return false
    if(op=="append" || op=="play_next") return NativeEngine.enqueueFile(path,op=="play_next")
    if(op=="clear_queue"){NativeEngine.clearQueue();CarFlacWidget.schedule(this);return true}
    val playing=NativeEngine.pollStatus().startsWith("PLAY|")
    monitor.post { if (live === this) publishPlaybackState() }
    if(op=="pause" || op=="stop" || (op=="toggle" && playing)){
        resumeOnGain=false
        if(op=="stop")NativeEngine.stop() else NativeEngine.pauseOutput(false)
        CarFlacWidget.schedule(this)
        return true
    }
    if(!focused){
        val result=audioManager.requestAudioFocus(focusRequest)
        diagnostic("focus_request result=$result")
        if(result!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED)return false
        focused=true
        NativeEngine.setDucking(false)
    }
    resumeOnGain=false
    return when(op){
        "next"->NativeEngine.next()
        "prev"->NativeEngine.prev()
        "file"->NativeEngine.playFileInDir(path)
        "queue_play"->NativeEngine.playQueueItem(index,path)
        "play","toggle"->playing || NativeEngine.togglePlayPause()
        else->false
    }
}
private fun createNotificationChannel() {
val mgr = getSystemService(NotificationManager::class.java)
mgr.createNotificationChannel(
NotificationChannel("flac_tui", "TINEAR 음악 재생", NotificationManager.IMPORTANCE_LOW)
)
}
override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
return START_STICKY
}
override fun onDestroy() {
live=null
monitor.removeCallbacks(sample)
monitor.removeCallbacks(playbackUpdates)
diagnostic("service_destroy")
CarFlacWidget.schedule(this)
NativeEngine.stop()
audioManager.abandonAudioFocusRequest(focusRequest)
mediaSession.release()
super.onDestroy()
}
override fun onBind(intent: Intent?): IBinder? = null
}
internal fun diagnostic(message:String) { android.util.Log.i("CarFlacDiag",message) }
