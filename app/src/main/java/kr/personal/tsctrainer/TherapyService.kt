package kr.personal.tsctrainer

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
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 화면이 꺼져도 계속 재생되는 치료음 서비스.
 * 측정한 역치 크기로 8Hz 진폭변조 톤을 6초마다 (귀, 주파수)를 바꿔 가며 재생한다.
 */
class TherapyService : Service() {

    companion object {
        const val ACTION_STOP = "kr.personal.tsctrainer.STOP"
        private const val CHANNEL = "therapy"
        private const val STEP_SEC = 6.0
        private const val AM_HZ = 8.0
        private const val RAMP_SEC = 0.3
        private const val RATE = 48000

        @Volatile var playing = false
        @Volatile var elapsedSec = 0.0
        @Volatile var totalSec = 0
        @Volatile var curEar = ""
        @Volatile var curF = 0
        @Volatile var offsetDb = 0.0
        /** 왜 멈췄는지: done / user / noisy / audio / system */
        @Volatile var stopReason = ""
    }

    private data class Tone(val ear: String, val f: Double, val db: Double)

    @Volatile private var stopFlag = false
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var noisyReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (stopReason.isEmpty()) stopReason = "user"
            stopFlag = true
            if (worker == null) stopSelf()
            return START_NOT_STICKY
        }
        if (playing) return START_NOT_STICKY

        val pairs = parsePairs(intent?.getStringExtra("pairs") ?: "[]")
        val minutes = intent?.getIntExtra("minutes", 60) ?: 60
        val restoreVol = intent?.getIntExtra("restoreVol", -1) ?: -1
        if (pairs.isEmpty()) { stopSelf(); return START_NOT_STICKY }

        val notif = buildNotification(minutes)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(1, notif)
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tsc:therapy").apply {
            acquire((minutes * 60L + 120L) * 1000L)
        }

        // 이어폰(블루투스 포함) 연결이 끊기면 스피커로 넘어가지 않게 정지하고 이유를 남김
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (stopReason.isEmpty()) stopReason = "noisy"
                stopFlag = true
            }
        }
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(rx, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(rx, filter)
        noisyReceiver = rx

        stopFlag = false
        stopReason = ""
        playing = true
        totalSec = minutes * 60
        elapsedSec = 0.0
        worker = Thread { run(pairs, minutes * 60, restoreVol) }.also { it.start() }
        return START_NOT_STICKY
    }

    private fun parsePairs(json: String): List<Tone> {
        val out = ArrayList<Tone>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val o: JSONObject = arr.getJSONObject(i)
                out.add(Tone(o.getString("ear"), o.getDouble("f"), o.getDouble("db")))
            }
        } catch (e: Exception) { }
        return out
    }

    private fun buildTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuf * 2, 16384))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
        return track
    }

    /** 오디오 장치가 바뀌거나 오류가 나면 몇 번까지 다시 연결해 봄 */
    private fun openTrack(): AudioTrack? {
        for (tryNo in 0 until 20) {
            if (stopFlag) return null
            try { return buildTrack() } catch (e: Exception) { }
            try { Thread.sleep(500) } catch (e: InterruptedException) { return null }
        }
        return null
    }

    private fun run(pairs: List<Tone>, total: Int, restoreVol: Int) {
        val prefs = getSharedPreferences("tsc", Context.MODE_PRIVATE)
        val startDate = LocalDate.now().toString()
        var track: AudioTrack? = openTrack()
        var errors = 0
        var lastHb = -RATE.toLong() * 10
        val frames = 1024
        val buf = FloatArray(frames * 2)
        val totalFrames = total.toLong() * RATE
        val stepFrames = (STEP_SEC * RATE).toLong()
        val rampFrames = (RAMP_SEC * RATE).toLong()
        var n = 0L
        var phase = 0.0
        var amPhase = 0.0
        val amInc = 2 * PI * AM_HZ / RATE
        var lastStep = -1L
        var lastOffset = Double.NaN
        var amp = 0.0

        try {
            if (track == null) stopReason = "audio"
            while (track != null && !stopFlag && n < totalFrames) {
                for (k in 0 until frames) {
                    val step = n / stepFrames
                    val p = pairs[(step % pairs.size).toInt()]
                    val pos = n - step * stepFrames
                    val off = offsetDb
                    if (step != lastStep || off != lastOffset) {
                        amp = 10.0.pow(min(-3.0, p.db + off) / 20.0)
                        lastStep = step; lastOffset = off
                    }
                    val env = when {
                        pos < rampFrames -> pos.toDouble() / rampFrames
                        pos > stepFrames - rampFrames -> (stepFrames - pos).toDouble() / rampFrames
                        else -> 1.0
                    }
                    if (pos == 0L) phase = 0.0
                    phase += 2 * PI * p.f / RATE
                    if (phase > 2 * PI) phase -= 2 * PI
                    amPhase += amInc
                    if (amPhase > 2 * PI) amPhase -= 2 * PI
                    val am = 0.5 + 0.5 * sin(amPhase)
                    val s = (sin(phase) * amp * env * am).toFloat()
                    buf[2 * k] = if (p.ear == "L") s else 0f
                    buf[2 * k + 1] = if (p.ear == "R") s else 0f
                    if (k == 0) { curEar = p.ear; curF = p.f.roundToInt() }
                    n++
                }
                val r = track!!.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING)
                if (r < 0) {
                    // 오디오가 끊긴 상태(장치 변경 등): 조용히 헛돌지 않게 다시 연결
                    errors++
                    try { track!!.release() } catch (e: Exception) { }
                    track = if (errors <= 10) openTrack() else null
                    if (track == null) { if (stopReason.isEmpty()) stopReason = "audio"; break }
                } else {
                    errors = 0
                    if (track!!.playState != AudioTrack.PLAYSTATE_PLAYING) try { track!!.play() } catch (e: Exception) { }
                }
                elapsedSec = n.toDouble() / RATE
                // 5초마다 진행 상황 저장: 휴대폰이 앱을 강제로 끄면 이 기록으로 알아냄
                if (n - lastHb >= RATE * 5L) {
                    lastHb = n
                    prefs.edit().putString("hb", JSONObject()
                        .put("date", startDate).put("elapsed", elapsedSec.toInt()).put("total", total)
                        .put("ts", System.currentTimeMillis()).toString()).apply()
                }
            }
            if (stopReason.isEmpty()) stopReason = if (n >= totalFrames) "done" else "system"
        } catch (e: Exception) {
            if (stopReason.isEmpty()) stopReason = "audio"
        } finally {
            try { track?.stop() } catch (e: Exception) { }
            try { track?.release() } catch (e: Exception) { }
            noisyReceiver?.let { try { unregisterReceiver(it) } catch (e: Exception) { } }
            noisyReceiver = null
            val mins = (n.toDouble() / RATE / 60.0).roundToInt()
            logMinutes(mins)
            prefs.edit().remove("hb").putString("lastStop", JSONObject()
                .put("reason", stopReason).put("minutes", mins).put("total", total / 60).toString()).apply()
            if (restoreVol >= 0) {
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, restoreVol, 0)
                } catch (e: Exception) { }
            }
            playing = false
            worker = null
            wakeLock?.let { if (it.isHeld) it.release() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun logMinutes(mins: Int) {
        if (mins < 1) return
        val prefs = getSharedPreferences("tsc", Context.MODE_PRIVATE)
        val arr = try { JSONArray(prefs.getString("pending", "[]")) } catch (e: Exception) { JSONArray() }
        arr.put(JSONObject().put("date", LocalDate.now().toString()).put("minutes", mins))
        prefs.edit().putString("pending", arr.toString()).apply()
    }

    private fun buildNotification(minutes: Int): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "치료음 재생", NotificationManager.IMPORTANCE_LOW))

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TherapyService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("치료음 재생 중")
            .setContentText("${minutes}분 재생 · 같은 이어폰과 볼륨을 유지하세요")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "정지", stop).build())
            .build()
    }

    override fun onDestroy() {
        if (playing && stopReason.isEmpty()) stopReason = "system"
        stopFlag = true
        super.onDestroy()
    }
}
