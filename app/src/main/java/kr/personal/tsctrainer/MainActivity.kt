package kr.personal.tsctrainer

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.net.Uri
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    private lateinit var web: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC

        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(applicationContext), "Native")
        web.loadUrl("file:///android_asset/index.html")

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        web.evaluateJavascript("window.onNativeResume && window.onNativeResume()", null)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}

/** 웹 화면(JS)에서 window.Native 로 부르는 기능들 */
class Bridge(private val ctx: Context) {
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val prefs = ctx.getSharedPreferences("tsc", Context.MODE_PRIVATE)

    @JavascriptInterface fun getMaxVolume(): Int = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    @JavascriptInterface fun getVolume(): Int = am.getStreamVolume(AudioManager.STREAM_MUSIC)

    /** 미디어 볼륨을 n칸으로 맞추고, 실제로 맞춰진 칸수를 돌려줌 */
    @JavascriptInterface fun setVolume(v: Int): Int {
        try { am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0) } catch (e: Exception) { }
        return am.getStreamVolume(AudioManager.STREAM_MUSIC)
    }

    /** 연결된 출력 장치: wired / bluetooth / usb / none */
    @JavascriptInterface fun outputDevice(): String {
        val devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        var result = "none"
        for (d in devs) {
            when (d.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> return "wired"
                AudioDeviceInfo.TYPE_USB_HEADSET -> result = "usb"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> if (result == "none") result = "bluetooth"
                else -> { if (Build.VERSION.SDK_INT >= 31 && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET && result == "none") result = "bluetooth" }
            }
        }
        return result
    }

    @JavascriptInterface fun load(): String = prefs.getString("data", "") ?: ""
    @JavascriptInterface fun save(json: String) { prefs.edit().putString("data", json).apply() }

    /** 서비스가 기록해 둔 재생 시간(분)을 가져오고 비움 */
    @JavascriptInterface fun takePending(): String {
        val s = prefs.getString("pending", "[]") ?: "[]"
        prefs.edit().putString("pending", "[]").apply()
        return s
    }

    /** pairsJson: [{"ear":"R","f":4000,"db":-55}, ...]  restoreVol: 끝나면 되돌릴 볼륨(-1이면 그대로) */
    @JavascriptInterface fun startTherapy(pairsJson: String, minutes: Int, restoreVol: Int, offsetDb: Int) {
        TherapyService.offsetDb = offsetDb.toDouble()
        val i = Intent(ctx, TherapyService::class.java)
            .putExtra("pairs", pairsJson)
            .putExtra("minutes", minutes)
            .putExtra("restoreVol", restoreVol)
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
    }

    /** 재생 중 역치 대비 크기(dB) 바로 변경 */
    @JavascriptInterface fun setOffset(offsetDb: Int) { TherapyService.offsetDb = offsetDb.toDouble() }

    @JavascriptInterface fun stopTherapy() {
        ctx.startService(Intent(ctx, TherapyService::class.java).setAction(TherapyService.ACTION_STOP))
    }

    /**
     * 지난 재생이 어떻게 끝났는지 한 번만 돌려줌 (없으면 "").
     * 재생 중이 아닌데 진행 기록(hb)이 남아 있으면 휴대폰이 앱을 강제로 끈 것 → "killed"
     */
    @JavascriptInterface fun takeLastStop(): String {
        if (TherapyService.playing) return ""
        val hb = prefs.getString("hb", null)
        if (hb != null) {
            try {
                val o = JSONObject(hb)
                val mins = Math.round(o.getInt("elapsed") / 60.0).toInt()
                val ed = prefs.edit().remove("hb")
                if (mins >= 1) {
                    val arr = try { JSONArray(prefs.getString("pending", "[]")) } catch (e: Exception) { JSONArray() }
                    arr.put(JSONObject().put("date", o.getString("date")).put("minutes", mins))
                    ed.putString("pending", arr.toString())
                }
                ed.putString("lastStop", JSONObject().put("reason", "killed").put("minutes", mins)
                    .put("total", o.getInt("total") / 60).toString())
                ed.commit()
            } catch (e: Exception) { prefs.edit().remove("hb").commit() }
        }
        val s = prefs.getString("lastStop", "") ?: ""
        prefs.edit().remove("lastStop").apply()
        return s
    }

    /** 배터리 최적화에서 빠져 있는지 (빠져 있어야 화면 꺼도 안 꺼짐) */
    @JavascriptInterface fun isBatteryExempt(): Boolean {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    /** "배터리 사용량 최적화 중지" 허용 창 띄우기 */
    @JavascriptInterface fun requestBatteryExempt() {
        try {
            ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:" + ctx.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e2: Exception) { }
        }
    }

    @JavascriptInterface fun therapyState(): String = JSONObject()
        .put("playing", TherapyService.playing)
        .put("elapsed", TherapyService.elapsedSec)
        .put("total", TherapyService.totalSec)
        .put("ear", TherapyService.curEar)
        .put("f", TherapyService.curF)
        .toString()
}
