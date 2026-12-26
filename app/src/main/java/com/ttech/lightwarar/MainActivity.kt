package com.ttech.lightwarar

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.hardware.Camera
import android.hardware.ConsumerIrManager
import android.os.*
import android.view.*
import android.widget.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

@Suppress("DEPRECATION")
class MainActivity : Activity(), SurfaceHolder.Callback {

    private val espBaseUrl = "http://192.168.4.1"
    private var irManager: ConsumerIrManager? = null
    private var camera: Camera? = null
    private lateinit var surfaceView: SurfaceView

    private lateinit var txtP1Hp: TextView
    private lateinit var txtP2Hp: TextView
    private lateinit var txtStatus: TextView
    private lateinit var flashView: View

    private var shieldActive = false
    private var lastP1Shots = -1
    private var p2Hp = 5
    private var running = true
    private val executor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        irManager = getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager

        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#07090E")) }

        // 1. Canlı Kamera Katmanı
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))

        // 2. AR Nişangah Katmanı
        root.addView(CrosshairView(this), FrameLayout.LayoutParams(-1, -1))

        // 3. Ekran Flaş Katmanı (Vuruş/Kalkan efekti)
        flashView = View(this).apply { alpha = 0f }
        root.addView(flashView, FrameLayout.LayoutParams(-1, -1))

        // 4. Üst HUD (Canlar ve Sıfırlama)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(32, 48, 32, 16)
        }
        txtP1Hp = makeHudText("RAKİP (ESP32)\n5 HP", "#F87171", Gravity.START)
        txtP2Hp = makeHudText("SEN (REDMI)\n5 HP", "#22D3EE", Gravity.END)
        val btnReset = Button(this).apply {
            text = "🔄"
            setBackgroundColor(Color.parseColor("#1E293B"))
            setTextColor(Color.WHITE)
            setOnClickListener { sendGet("/reset") }
        }
        topBar.addView(txtP1Hp, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(btnReset, LinearLayout.LayoutParams(120, 120))
        topBar.addView(txtP2Hp, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // 5. Orta Durum Yazısı
        txtStatus = TextView(this).apply {
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FACC15"))
            gravity = Gravity.CENTER
        }
        root.addView(txtStatus, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))

        // 6. Alt Kontroller (Kalkan + Gerçek IR Ateş)
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(32, 16, 32, 64)
        }

        val btnShield = Button(this).apply {
            text = "🛡️ KALKAN"
            textSize = 16f
            setBackgroundColor(Color.parseColor("#0284C7"))
            setTextColor(Color.WHITE)
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        shieldActive = true
                        v.setBackgroundColor(Color.parseColor("#22D3EE"))
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        shieldActive = false
                        v.setBackgroundColor(Color.parseColor("#0284C7"))
                    }
                }
                true
            }
        }

        val btnFire = Button(this).apply {
            text = "🔥 IR ATEŞ ET"
            textSize = 18f
            setBackgroundColor(Color.parseColor("#EF4444"))
            setTextColor(Color.WHITE)
            setOnClickListener { fireIrLaser() }
        }

        bottomBar.addView(btnShield, LinearLayout.LayoutParams(0, 170, 1f).apply { marginEnd = 20 })
        bottomBar.addView(btnFire, LinearLayout.LayoutParams(0, 170, 2f))
        root.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        setContentView(root)

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 100)
        }

        startPolling()
    }

    private fun makeHudText(text: String, colorHex: String, grav: Int) = TextView(this).apply {
        this.text = text
        textSize = 18f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor(colorHex))
        gravity = grav
    }

    // --- GERÇEK 38kHz NEC KIZILÖTESİ SİNYALİ ---
    private fun fireIrLaser() {
        if (p2Hp <= 0) return
        flash("#00FFCC")
        vibrate(40)

        if (irManager?.hasIrEmitter() == true) {
            val necPattern = buildNecPattern(address = 0x02, command = 0x20)
            irManager?.transmit(38000, necPattern)
        } else {
            Toast.makeText(this, "Bu cihazda IR Blaster bulunamadı!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildNecPattern(address: Int, command: Int): IntArray {
        val list = mutableListOf(9000, 4500) // NEC Başlangıç Darbesi
        val bytes = intArrayOf(address, address.inv() and 0xFF, command, command.inv() and 0xFF)
        for (b in bytes) {
            for (i in 0..7) {
                list.add(562)
                list.add(if (((b shr i) and 1) == 1) 1687 else 562)
            }
        }
        list.add(562) // Bitiş Darbesi
        return list.toIntArray()
    }

    // --- ESP32 WI-FI SENKRONİZASYONU ---
    private fun startPolling() {
        executor.execute {
            while (running) {
                try {
                    val conn = (URL("$espBaseUrl/status").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 800
                        readTimeout = 800
                    }
                    if (conn.responseCode == 200) {
                        val json = JSONObject(conn.inputStream.bufferedReader().readText())
                        val p1Can = json.getInt("p1_can")
                        val p2Can = json.getInt("p2_can")
                        val p1Atis = json.getInt("p1_atis")

                        runOnUiThread {
                            txtP1Hp.text = "RAKİP (ESP32)\n$p1Can HP"
                            p2Hp = p2Can
                            txtP2Hp.text = "SEN (REDMI)\n$p2Hp HP"

                            if (lastP1Shots != -1 && p1Atis > lastP1Shots) {
                                if (shieldActive) {
                                    flash("#38BDF8")
                                } else {
                                    flash("#EF4444")
                                    vibrate(120)
                                    sendGet("/hit_p2")
                                }
                            }
                            lastP1Shots = p1Atis

                            txtStatus.text = when {
                                p1Can <= 0 -> "🏆 KAZANDIN!"
                                p2Can <= 0 -> "💀 VURULDUN!"
                                else -> ""
                            }
                        }
                    }
                    conn.disconnect()
                } catch (_: Exception) {}
                Thread.sleep(220)
            }
        }
    }

    private fun sendGet(path: String) {
        Thread {
            try {
                val conn = URL("$espBaseUrl$path").openConnection() as HttpURLConnection
                conn.connectTimeout = 800
                conn.responseCode
                conn.disconnect()
            } catch (_: Exception) {}
        }.start()
    }

    private fun flash(colorHex: String) {
        flashView.setBackgroundColor(Color.parseColor(colorHex))
        flashView.alpha = 0.5f
        flashView.animate().alpha(0f).setDuration(180).start()
    }

    private fun vibrate(ms: Long) {
        val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        if (Build.VERSION.SDK_INT >= 26) {
            v?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            v?.vibrate(ms)
        }
    }

    // --- KAMERA YÖNETİMİ ---
    override fun surfaceCreated(holder: SurfaceHolder) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            try {
                camera = Camera.open()
                camera?.setDisplayOrientation(90)
                camera?.setPreviewDisplay(holder)
                camera?.startPreview()
            } catch (_: Exception) {}
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        camera?.stopPreview()
        camera?.release()
        camera = null
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    // --- NİŞANGAH ÇİZİMİ ---
    class CrosshairView(ctx: Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00FFCC")
            strokeWidth = 5f
            style = Paint.Style.STROKE
        }
        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            canvas.drawCircle(cx, cy, 70f, paint)
            canvas.drawLine(cx - 100f, cy, cx + 100f, cy, paint)
            canvas.drawLine(cx, cy - 100f, cx, cy + 100f, paint)
        }
    }
}
