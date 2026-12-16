package com.ledcomm

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Camera viewer: draws the latest frame, a red frame, and a box on the tracked light. */
class ViewerView(ctx: Context) : View(ctx) {
    private var bmp: Bitmap? = null
    private var nx = -1f
    private var ny = -1f
    private var locked = false
    private val framePaint = Paint().apply {
        color = Color.rgb(190, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val boxPaint = Paint().apply {
        color = Color.rgb(255, 60, 60)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val dst = RectF()

    fun setFrame(b: Bitmap?, x: Float, y: Float, l: Boolean) {
        bmp = b
        nx = x
        ny = y
        locked = l
        postInvalidate()
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        val b = bmp
        if (b != null) {
            val s = Math.min(width.toFloat() / b.width, height.toFloat() / b.height)
            val dw = b.width * s
            val dh = b.height * s
            val l = (width - dw) / 2f
            val t = (height - dh) / 2f
            dst.set(l, t, l + dw, t + dh)
            c.drawBitmap(b, null, dst, null)
            if (nx >= 0f && locked) {
                val cx = l + nx * dw
                val cy = t + ny * dh
                val r = 28f
                c.drawRect(cx - r, cy - r, cx + r, cy + r, boxPaint)
            }
        }
        c.drawRect(1.5f, 1.5f, width - 1.5f, height - 1.5f, framePaint)
    }
}

class MainActivity : Activity(), Receiver.Callback {

    private lateinit var prefs: SharedPreferences
    private lateinit var receiver: Receiver
    private lateinit var transmitter: Transmitter
    private lateinit var root: FrameLayout
    private lateinit var msgView: TextView
    private lateinit var viewer: ViewerView
    private lateinit var statusView: TextView
    private lateinit var zoomBar: SeekBar
    private lateinit var panelWrap: FrameLayout
    private lateinit var panel: LinearLayout
    private lateinit var curtain: View
    private lateinit var input: EditText
    private lateinit var estView: TextView
    private lateinit var stopView: TextView
    private lateinit var rxBtn: TextView

    private val ui = Handler(Looper.getMainLooper())
    private var curtainDown = false
    private var txActive = false
    private var wantReceive = false
    private var pendingReceive = false
    private var lastTx: BooleanArray? = null
    private var repeatRunnable: Runnable? = null
    private var paused = false
    private var rxRetries = 0

    // ------------------------------------------------------------------ helpers

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun call(): String = prefs.getString("call", "") ?: ""
    private fun bitMs(): Int = intArrayOf(133, 100, 75)[prefs.getInt("speed", 1).coerceIn(0, 2)]
    private fun repSeconds(): Int = prefs.getInt("rep", 0)
    private fun hasCam(): Boolean = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun rounded(color: Int): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = dp(6).toFloat()
        return g
    }

    private fun hideKb() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun applyDim() {
        val lp = window.attributes
        lp.screenBrightness = if (prefs.getBoolean("dim", true)) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        applyDim()
        receiver = Receiver(this, this)
        transmitter = Transmitter(this)
        buildUi()
        setContentView(root)
        updateEstimate()
    }

    override fun onPause() {
        super.onPause()
        paused = true
        ui.removeCallbacks(watchdog)
        if (txActive) abortTx()
        receiver.stop()
    }

    override fun onResume() {
        super.onResume()
        paused = false
        if (wantReceive && hasCam()) beginReceive()
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(10), dp(8), dp(10), dp(8))
        root.addView(col, FrameLayout.LayoutParams(-1, -1))

        // incoming message (stays visible above the curtain)
        msgView = TextView(this)
        msgView.setTextColor(Color.rgb(190, 190, 190))
        msgView.typeface = Typeface.DEFAULT_BOLD
        msgView.textSize = 20f
        msgView.minHeight = dp(64)
        msgView.setPadding(dp(4), dp(4), dp(4), dp(4))
        msgView.setOnClickListener { msgView.text = "" }
        col.addView(msgView, LinearLayout.LayoutParams(-1, -2))

        // viewer with thin red frame, status and zoom
        val vbox = FrameLayout(this)
        viewer = ViewerView(this)
        viewer.setOnClickListener { receiver.remeter() }
        vbox.addView(viewer, FrameLayout.LayoutParams(-1, -1))
        statusView = TextView(this)
        statusView.setTextColor(Color.rgb(140, 30, 30))
        statusView.textSize = 11f
        statusView.setPadding(dp(8), dp(4), dp(8), dp(4))
        vbox.addView(statusView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        zoomBar = SeekBar(this)
        zoomBar.max = 100
        val trackBg = GradientDrawable()
        trackBg.setColor(Color.rgb(55, 22, 22))
        trackBg.cornerRadius = dp(7).toFloat()
        trackBg.setSize(10, dp(14))
        val trackFg = GradientDrawable()
        trackFg.setColor(Color.rgb(175, 35, 35))
        trackFg.cornerRadius = dp(7).toFloat()
        trackFg.setSize(10, dp(14))
        val layers = LayerDrawable(arrayOf<Drawable>(trackBg, ClipDrawable(trackFg, Gravity.START, ClipDrawable.HORIZONTAL)))
        layers.setId(0, android.R.id.background)
        layers.setId(1, android.R.id.progress)
        zoomBar.progressDrawable = layers
        val thumb = GradientDrawable()
        thumb.shape = GradientDrawable.OVAL
        thumb.setColor(Color.rgb(230, 50, 50))
        thumb.setSize(dp(36), dp(36))
        zoomBar.thumb = thumb
        zoomBar.splitTrack = false
        zoomBar.setPadding(dp(18), 0, dp(18), 0)
        zoomBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val mz = Math.max(receiver.maxZoom, 1f)
                receiver.setZoom(1f + (p / 100f) * (mz - 1f))
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        val zoomRow = LinearLayout(this)
        zoomRow.orientation = LinearLayout.HORIZONTAL
        zoomRow.gravity = Gravity.CENTER_VERTICAL
        zoomRow.setBackgroundColor(Color.argb(150, 0, 0, 0))
        zoomRow.setPadding(dp(10), dp(4), dp(10), dp(4))
        val zoomLabel = TextView(this)
        zoomLabel.text = "ZOOM"
        zoomLabel.setTextColor(Color.rgb(175, 40, 40))
        zoomLabel.textSize = 13f
        zoomLabel.typeface = Typeface.DEFAULT_BOLD
        zoomRow.addView(zoomLabel, LinearLayout.LayoutParams(-2, -2))
        zoomRow.addView(zoomBar, LinearLayout.LayoutParams(0, dp(48), 1f))
        vbox.addView(zoomRow, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        val vlp = LinearLayout.LayoutParams(-1, 0, 1f)
        vlp.topMargin = dp(4)
        vlp.bottomMargin = dp(8)
        col.addView(vbox, vlp)

        // control panel (hidden by the curtain)
        panelWrap = FrameLayout(this)
        panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL

        val strip = LinearLayout(this)
        strip.orientation = LinearLayout.HORIZONTAL
        val labels = arrayOf("ID", "QUICK", "MIC", "LOG", "SET")
        val actions = arrayOf<() -> Unit>(
            { sendId() }, { showQuick() }, { voice() }, { showHistory() }, { showSettings() }
        )
        for (i in labels.indices) {
            val t = TextView(this)
            t.text = labels[i]
            t.setTextColor(Color.rgb(135, 135, 135))
            t.textSize = 12f
            t.typeface = Typeface.DEFAULT_BOLD
            t.gravity = Gravity.CENTER
            t.setPadding(0, dp(10), 0, dp(10))
            t.background = rounded(Color.rgb(24, 24, 24))
            val act = actions[i]
            t.setOnClickListener { act() }
            val lp = LinearLayout.LayoutParams(0, -2, 1f)
            if (i < labels.size - 1) lp.rightMargin = dp(5)
            strip.addView(t, lp)
        }
        panel.addView(strip, LinearLayout.LayoutParams(-1, -2))

        input = EditText(this)
        input.setTextColor(Color.rgb(200, 200, 200))
        input.setHintTextColor(Color.rgb(85, 85, 85))
        input.hint = "message"
        input.background = rounded(Color.rgb(18, 18, 18))
        input.minLines = 2
        input.maxLines = 4
        input.setPadding(dp(12), dp(10), dp(12), dp(10))
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { updateEstimate() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val ilp = LinearLayout.LayoutParams(-1, -2)
        ilp.topMargin = dp(8)
        panel.addView(input, ilp)

        estView = TextView(this)
        estView.setTextColor(Color.rgb(100, 100, 100))
        estView.textSize = 11f
        estView.setPadding(dp(4), dp(2), dp(4), dp(2))
        panel.addView(estView, LinearLayout.LayoutParams(-1, -2))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        rxBtn = bigButton("RECEIVE") { doReceive() }
        val tx = bigButton("TRANSMIT") { doTransmit() }
        val l1 = LinearLayout.LayoutParams(0, dp(56), 1f)
        l1.rightMargin = dp(6)
        row.addView(rxBtn, l1)
        row.addView(tx, LinearLayout.LayoutParams(0, dp(56), 1f))
        val rlp = LinearLayout.LayoutParams(-1, -2)
        rlp.topMargin = dp(6)
        panel.addView(row, rlp)

        panelWrap.addView(panel, FrameLayout.LayoutParams(-1, -2))
        curtain = View(this)
        curtain.setBackgroundColor(Color.BLACK)
        curtain.visibility = View.GONE
        curtain.setOnClickListener { liftCurtain() }
        panelWrap.addView(curtain, FrameLayout.LayoutParams(-1, -1))
        col.addView(panelWrap, LinearLayout.LayoutParams(-1, -2))

        stopView = TextView(this)
        stopView.text = "STOP"
        stopView.setTextColor(Color.rgb(120, 25, 25))
        stopView.textSize = 15f
        stopView.typeface = Typeface.DEFAULT_BOLD
        stopView.setPadding(dp(30), dp(14), dp(30), dp(14))
        stopView.visibility = View.GONE
        stopView.setOnClickListener { stopAll() }
        val slp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        slp.bottomMargin = dp(10)
        root.addView(stopView, slp)
    }

    private fun bigButton(label: String, action: () -> Unit): TextView {
        val t = TextView(this)
        t.text = label
        t.setTextColor(Color.rgb(176, 176, 176))
        t.textSize = 16f
        t.typeface = Typeface.DEFAULT_BOLD
        t.gravity = Gravity.CENTER
        t.background = rounded(Color.rgb(30, 30, 30))
        t.setOnClickListener { action() }
        return t
    }

    private fun dropCurtain() {
        hideKb()
        if (curtainDown) return
        curtainDown = true
        val h = (if (panelWrap.height > 0) panelWrap.height else dp(300)).toFloat()
        curtain.animate().cancel()
        curtain.translationY = -h
        curtain.visibility = View.VISIBLE
        curtain.animate().translationY(0f).setDuration(400).start()
    }

    private fun liftCurtain() {
        if (!curtainDown || txActive) return
        curtainDown = false
        val h = (if (panelWrap.height > 0) panelWrap.height else dp(300)).toFloat()
        curtain.animate().cancel()
        curtain.animate().translationY(-h).setDuration(400).withEndAction {
            if (!curtainDown) curtain.visibility = View.GONE
        }.start()
        input.visibility = View.VISIBLE
        estView.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------------ transmit

    private fun doTransmit() {
        val text = input.text.toString()
        if (text.isBlank()) {
            toast("nothing to send")
            return
        }
        val body = Codec.encodeMessage(text, call(), prefs.getBoolean("inc", true))
        if (body == null) {
            toast("message too long")
            return
        }
        startTx(Codec.buildFrame(body))
    }

    private fun sendId() {
        val c = call()
        if (c.isBlank()) {
            toast("set your callsign in SET first")
            return
        }
        startTx(Codec.buildFrame(Codec.encodeBeacon(c)))
    }

    private fun startTx(bits: BooleanArray) {
        abortTx()
        lastTx = bits
        txActive = true
        wantReceive = false
        stopView.visibility = View.VISIBLE
        stopRx()
        dropCurtain()
        ui.postDelayed({ runTx() }, 900)
    }

    private fun runTx() {
        if (!txActive) return
        val bits = lastTx ?: return
        transmitter.send(bits, bitMs()) { ok -> ui.post { afterTx(ok) } }
    }

    private fun afterTx(ok: Boolean) {
        if (!txActive || !ok) return
        val rep = repSeconds()
        if (hasCam()) beginReceive()
        if (rep > 0) {
            val r = Runnable {
                if (txActive) {
                    stopRx()
                    ui.postDelayed({ runTx() }, 800)
                }
            }
            repeatRunnable = r
            ui.postDelayed(r, rep * 1000L)
        } else {
            txActive = false
            stopView.visibility = View.GONE
            liftCurtain()
        }
    }

    private fun abortTx() {
        txActive = false
        transmitter.abort = true
        val r = repeatRunnable
        if (r != null) ui.removeCallbacks(r)
        repeatRunnable = null
        stopView.visibility = View.GONE
    }

    private fun stopAll() {
        abortTx()
        ui.postDelayed({ if (hasCam()) beginReceive() }, 700)
    }

    // ------------------------------------------------------------------ receive

    private fun doReceive() {
        if (!hasCam()) {
            pendingReceive = true
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 7)
            return
        }
        if (txActive) abortTx()
        beginReceive()
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (!wantReceive || txActive || paused) return
            if (receiver.framesSeen > 0L) {
                rxRetries = 0
                return
            }
            if (rxRetries >= 3) {
                statusView.text = "camera did not start - tap RECEIVE again"
                return
            }
            rxRetries++
            receiver.stop()
            ui.postDelayed({
                if (wantReceive && !txActive && !paused) {
                    receiver.start()
                    ui.postDelayed(this, 2500)
                }
            }, 400)
        }
    }

    private fun beginReceive() {
        wantReceive = true
        rxRetries = 0
        statusView.text = "starting camera..."
        rxBtn.text = "RECEIVING"
        rxBtn.setTextColor(Color.rgb(200, 50, 50))
        receiver.start()
        ui.removeCallbacks(watchdog)
        ui.postDelayed(watchdog, 2500)
    }

    private fun stopRx() {
        receiver.stop()
        viewer.setFrame(null, -1f, -1f, false)
        statusView.text = ""
        rxBtn.text = "RECEIVE"
        rxBtn.setTextColor(Color.rgb(176, 176, 176))
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (pendingReceive) {
                    pendingReceive = false
                    doReceive()
                }
            } else {
                pendingReceive = false
                toast("camera permission is needed to receive")
            }
        }
    }

    override fun onFrame(bmp: Bitmap, nx: Float, ny: Float, locked: Boolean) {
        viewer.setFrame(bmp, nx, ny, locked)
    }

    override fun onStatus(s: String) {
        runOnUiThread { statusView.text = s }
    }

    override fun onMessage(m: Codec.Msg) {
        runOnUiThread { handleMessage(m) }
    }

    private fun handleMessage(m: Codec.Msg) {
        val line = if (m.type == 1) "ID  " + m.call else (if (m.call.isNotEmpty()) m.call + ": " else "") + m.text
        saveHistory(line)
        vibrate()
        if (prefs.getInt("alert", 0) == 0) {
            msgView.text = line
        } else {
            notify(line)
        }
    }

    private fun vibrate() {
        try {
            val v = getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
        }
    }

    private fun notify(line: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel("rx", "Received", NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val n = Notification.Builder(this, "rx")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("LED message")
                .setContentText(line)
                .setStyle(Notification.BigTextStyle().bigText(line))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() % 100000L).toInt(), n)
        } catch (e: Exception) {
        }
    }

    // ------------------------------------------------------------------ history / quick / voice

    private fun saveHistory(line: String) {
        val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
        val old = prefs.getString("hist", "") ?: ""
        val list = ArrayList<String>()
        list.add(stamp + "  " + line.replace('\n', ' '))
        for (e in old.split("\n")) if (e.isNotEmpty()) list.add(e)
        prefs.edit().putString("hist", list.take(200).joinToString("\n")).apply()
    }

    private fun dlg(): AlertDialog.Builder = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)

    private fun showHistory() {
        val h = prefs.getString("hist", "") ?: ""
        dlg().setTitle("Received")
            .setMessage(if (h.isEmpty()) "(nothing yet)" else h)
            .setPositiveButton("Close", null)
            .setNegativeButton("Clear") { _, _ -> prefs.edit().remove("hist").apply() }
            .show()
    }

    private fun quickList(): List<String> {
        val s = prefs.getString("quick", null) ?: Codec.CANNED.joinToString("\n")
        return s.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun showQuick() {
        val list = quickList()
        dlg().setTitle("Quick replies")
            .setItems(list.toTypedArray()) { _, i ->
                input.setText(list[i])
                input.setSelection(input.text.length)
                input.visibility = View.VISIBLE
                estView.visibility = View.VISIBLE
            }
            .setNeutralButton("Edit") { _, _ -> editQuick() }
            .setPositiveButton("Close", null)
            .show()
    }

    private fun editQuick() {
        val et = EditText(this)
        et.setText(quickList().joinToString("\n"))
        et.setTextColor(Color.WHITE)
        et.minLines = 6
        et.gravity = Gravity.TOP or Gravity.START
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        dlg().setTitle("One phrase per line")
            .setView(et)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putString("quick", et.text.toString()).apply()
            }
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Reset") { _, _ -> prefs.edit().remove("quick").apply() }
            .show()
    }

    private fun voice() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, 42)
        } catch (e: Exception) {
            toast("no speech service on this phone")
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 42 && resultCode == RESULT_OK) {
            val r = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            if (r != null && r.isNotEmpty()) {
                val cur = input.text.toString()
                input.setText(if (cur.isBlank()) r[0] else cur + " " + r[0])
                input.setSelection(input.text.length)
                input.visibility = View.VISIBLE
                estView.visibility = View.VISIBLE
            }
        }
    }

    // ------------------------------------------------------------------ settings

    private fun onOff(b: Boolean) = if (b) "on" else "off"

    private fun showSettings() {
        val speeds = arrayOf("Slow", "Normal", "Fast")
        val rep = repSeconds()
        val items = arrayOf(
            "Callsign: " + (if (call().isEmpty()) "(none)" else call()),
            "Speed: " + speeds[prefs.getInt("speed", 1).coerceIn(0, 2)],
            "Repeat: " + (if (rep == 0) "off" else "every ${rep}s"),
            "Alerts: " + (if (prefs.getInt("alert", 0) == 0) "banner" else "notification"),
            "Send callsign with messages: " + onOff(prefs.getBoolean("inc", true)),
            "Dim screen on open: " + onOff(prefs.getBoolean("dim", true)),
            "Edit quick replies",
            "Clear history"
        )
        dlg().setTitle("Settings")
            .setItems(items) { _, i ->
                when (i) {
                    0 -> { editCallsign(); return@setItems }
                    1 -> prefs.edit().putInt("speed", (prefs.getInt("speed", 1) + 1) % 3).apply()
                    2 -> {
                        val opts = intArrayOf(0, 15, 30, 60)
                        val idx = opts.indexOf(rep)
                        prefs.edit().putInt("rep", opts[(idx + 1) % opts.size]).apply()
                    }
                    3 -> {
                        val next = if (prefs.getInt("alert", 0) == 0) 1 else 0
                        prefs.edit().putInt("alert", next).apply()
                        if (next == 1 && Build.VERSION.SDK_INT >= 33) {
                            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 9)
                        }
                    }
                    4 -> prefs.edit().putBoolean("inc", !prefs.getBoolean("inc", true)).apply()
                    5 -> {
                        prefs.edit().putBoolean("dim", !prefs.getBoolean("dim", true)).apply()
                        applyDim()
                    }
                    6 -> { editQuick(); return@setItems }
                    7 -> { prefs.edit().remove("hist").apply(); toast("history cleared"); return@setItems }
                }
                updateEstimate()
                showSettings()
            }
            .setPositiveButton("Close", null)
            .show()
    }

    private fun editCallsign() {
        val et = EditText(this)
        et.setText(call())
        et.setTextColor(Color.WHITE)
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        dlg().setTitle("Callsign (letters, digits, - /)")
            .setView(et)
            .setPositiveButton("Save") { _, _ ->
                val c = et.text.toString().uppercase().filter {
                    (it in 'A'..'Z') || (it in '0'..'9') || it == '-' || it == '/'
                }.take(12)
                prefs.edit().putString("call", c).apply()
                updateEstimate()
                showSettings()
            }
            .setNegativeButton("Cancel") { _, _ -> showSettings() }
            .show()
    }

    private fun updateEstimate() {
        val t = input.text.toString()
        if (t.isBlank()) {
            estView.text = ""
            return
        }
        val body = Codec.encodeMessage(t, call(), prefs.getBoolean("inc", true))
        if (body == null) {
            estView.text = "too long (max 255 bits)"
        } else {
            val bits = body.size + 32
            val secs = Math.round(bits * bitMs() / 1000.0)
            estView.text = "${t.length} chars -> $bits bits, about ${secs}s"
        }
    }
}
