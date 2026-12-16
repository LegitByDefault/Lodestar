package com.ledcomm

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Camera receiver. Every frame is reduced to a grid of 16px cells holding the max luma.
 * The cell with the most temporal contrast is tracked, its 3x3 neighbourhood is turned into a
 * time series, and the series is decoded as on/off keying at three possible bit periods.
 */
class Receiver(private val ctx: Context, private val cb: Callback) {

    interface Callback {
        fun onMessage(m: Codec.Msg)
        fun onFrame(bmp: Bitmap, nx: Float, ny: Float, locked: Boolean)
        fun onStatus(s: String)
    }

    companion object {
        const val CELL = 16
        const val MIN_CONTRAST = 35
        val PERIODS = intArrayOf(133, 100, 75)
    }

    private class Frame(val ts: Long, val cells: ByteArray)

    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var builder: CaptureRequest.Builder? = null
    private var chars: CameraCharacteristics? = null

    @Volatile var running = false
    @Volatile var framesSeen = 0L
    @Volatile var maxZoom = 1f
    @Volatile private var zoom = 1f
    @Volatile private var aeLocked = false
    private var sensorRot = 90

    private var yBuf = ByteArray(0)
    private var cols = 0
    private var rows = 0
    private val frames = ArrayDeque<Frame>()
    private var tracked = -1
    private var frameCount = 0
    private var locked = false
    private var lastEnd = 0.0
    private var lastKey = ""
    private var lastKeyTs = 0.0
    private var bmpA: Bitmap? = null
    private var bmpB: Bitmap? = null
    private var useA = true
    private var px = IntArray(0)

    private fun backCameraId(): String? {
        try {
            var fallback: String? = null
            for (id in cm.cameraIdList) {
                val c = cm.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    if (c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) return id
                    if (fallback == null) fallback = id
                }
            }
            return fallback
        } catch (e: Exception) {
            return null
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        if (thread != null) stop()
        running = true
        framesSeen = 0L
        frames.clear()
        tracked = -1
        frameCount = 0
        lastEnd = 0.0
        locked = false
        aeLocked = false
        val id = backCameraId()
        if (id == null) {
            cb.onStatus("no camera")
            running = false
            return
        }
        val t = HandlerThread("rx")
        t.start()
        thread = t
        handler = Handler(t.looper)
        try {
            val ch = cm.getCameraCharacteristics(id)
            chars = ch
            sensorRot = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val mz = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            maxZoom = min(10f, mz)
            cm.openCamera(id, stateCb, handler)
        } catch (e: Exception) {
            cb.onStatus("camera error")
            running = false
        }
    }

    fun stop() {
        running = false
        try { session?.close() } catch (e: Exception) { }
        try { device?.close() } catch (e: Exception) { }
        try { reader?.close() } catch (e: Exception) { }
        session = null
        device = null
        reader = null
        builder = null
        val t = thread
        t?.quitSafely()
        try { t?.join(300) } catch (e: Exception) { }
        thread = null
        handler = null
    }

    fun setZoom(z: Float) {
        zoom = z.coerceIn(1f, max(1f, maxZoom))
        handler?.post { applyControls() }
    }

    fun remeter() {
        val h = handler ?: return
        h.post {
            aeLocked = false
            applyControls()
            h.postDelayed({
                aeLocked = true
                applyControls()
            }, 1200)
        }
    }

    private val stateCb = object : CameraDevice.StateCallback() {
        override fun onOpened(d: CameraDevice) {
            if (!running) {
                d.close()
                return
            }
            device = d
            startSession(d)
        }

        override fun onDisconnected(d: CameraDevice) {
            d.close()
            device = null
        }

        override fun onError(d: CameraDevice, error: Int) {
            d.close()
            device = null
            cb.onStatus("camera error $error")
        }
    }

    @Suppress("DEPRECATION")
    private fun startSession(d: CameraDevice) {
        try {
            val ch = chars ?: return
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
            val sizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: return
            var best: Size? = null
            var bestScore = Double.MAX_VALUE
            for (s in sizes) {
                val ratio = s.width.toDouble() / s.height
                val penalty = if (abs(ratio - 16.0 / 9.0) < 0.03) 0.0 else 1e12
                val score = penalty + abs(s.width.toLong() * s.height - 1280L * 720L).toDouble()
                if (score < bestScore) {
                    bestScore = score
                    best = s
                }
            }
            val size = best ?: return
            val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
            reader = r
            r.setOnImageAvailableListener({ rd ->
                val img = try { rd.acquireLatestImage() } catch (e: Exception) { null }
                if (img != null) {
                    try {
                        if (running) process(img)
                    } catch (e: Exception) {
                    } finally {
                        img.close()
                    }
                }
            }, handler)
            d.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!running) {
                        s.close()
                        return
                    }
                    session = s
                    try {
                        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        b.addTarget(r.surface)
                        builder = b
                        applyControls()
                        handler?.postDelayed({
                            aeLocked = true
                            applyControls()
                        }, 1500)
                    } catch (e: Exception) {
                        cb.onStatus("camera error")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    cb.onStatus("camera session failed")
                }
            }, handler)
        } catch (e: Exception) {
            cb.onStatus("camera error")
        }
    }

    private fun applyControls() {
        val b = builder ?: return
        val s = session ?: return
        val ch = chars ?: return
        try {
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            if (ranges != null && ranges.isNotEmpty()) {
                var pick = ranges[0]
                var pickScore = -1
                for (rg in ranges) {
                    val sc = (if (rg.upper == 30) 1000 else rg.upper) + rg.lower
                    if (sc > pickScore) {
                        pickScore = sc
                        pick = rg
                    }
                }
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, pick)
            }
            val minFocus = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            if (minFocus > 0f) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
            }
            val act = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (act != null) {
                val z = zoom
                if (z > 1.01f) {
                    val w = (act.width() / z).toInt()
                    val h = (act.height() / z).toInt()
                    val x = act.left + (act.width() - w) / 2
                    val y = act.top + (act.height() - h) / 2
                    b.set(CaptureRequest.SCALER_CROP_REGION, Rect(x, y, x + w, y + h))
                } else {
                    b.set(CaptureRequest.SCALER_CROP_REGION, act)
                }
            }
            b.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (e: Exception) {
        }
    }

    // ---------------------------------------------------------------- frame processing

    private fun process(img: Image) {
        framesSeen++
        val plane = img.planes[0]
        val w = img.width
        val h = img.height
        val rs = plane.rowStride
        val buf = plane.buffer
        val need = rs * h
        if (yBuf.size < need) yBuf = ByteArray(need)
        val len = min(need, buf.remaining())
        buf.get(yBuf, 0, len)
        val ts = img.timestamp
        cols = (w + CELL - 1) / CELL
        rows = (h + CELL - 1) / CELL
        val mx = IntArray(cols * rows)
        for (y in 0 until h) {
            val base = y * rs
            if (base + w > len) break
            val rowCell = (y / CELL) * cols
            var cx = 0
            var x = 0
            while (x < w) {
                val xe = min(w, x + CELL)
                var m = 0
                var i = base + x
                val end = base + xe
                while (i < end) {
                    val v = yBuf[i].toInt() and 0xFF
                    if (v > m) m = v
                    i++
                }
                val ci = rowCell + cx
                if (m > mx[ci]) mx[ci] = m
                cx++
                x = xe
            }
        }
        val cells = ByteArray(mx.size)
        for (i in mx.indices) cells[i] = mx[i].toByte()
        frames.addLast(Frame(ts, cells))
        val cutoff = ts - 70_000_000_000L
        while (frames.size > 1 && frames.first().ts < cutoff) frames.removeFirst()
        frameCount++
        if (frameCount % 10 == 0) updateTracker()
        if (frameCount % 15 == 0) tryDecode()
        if (frameCount % 2 == 0) emitPreview(w, h, rs)
    }

    private fun updateTracker() {
        val n = frames.size
        val cnt = cols * rows
        if (n < 20 || cnt == 0) return
        val mn = IntArray(cnt) { 255 }
        val mxx = IntArray(cnt)
        val from = max(0, n - 45)
        for (fi in from until n) {
            val c = frames[fi].cells
            if (c.size != cnt) return
            for (i in 0 until cnt) {
                val v = c[i].toInt() and 0xFF
                if (v < mn[i]) mn[i] = v
                if (v > mxx[i]) mxx[i] = v
            }
        }
        var best = -1
        var bc = 0
        for (i in 0 until cnt) {
            val d = mxx[i] - mn[i]
            if (d > bc) {
                bc = d
                best = i
            }
        }
        val cur = if (tracked >= 0) mxx[tracked] - mn[tracked] else 0
        if (best >= 0 && best != tracked && bc >= MIN_CONTRAST && (tracked < 0 || bc > 2 * cur || cur < 20)) {
            tracked = best
        }
        val tc = if (tracked >= 0) mxx[tracked] - mn[tracked] else 0
        locked = tracked >= 0 && tc >= MIN_CONTRAST
        val z = String.format(Locale.US, "%.1f", zoom)
        cb.onStatus(if (locked) "LOCK  contrast $tc  zoom ${z}x" else "searching...  zoom ${z}x")
    }

    private fun emitPreview(w: Int, h: Int, rs: Int) {
        val sw = w / 2
        val sh = h / 2
        val rot = sensorRot
        val dw = if (rot == 90 || rot == 270) sh else sw
        val dh = if (rot == 90 || rot == 270) sw else sh
        var bmp = if (useA) bmpA else bmpB
        if (bmp == null || bmp.width != dw || bmp.height != dh) {
            bmp = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888)
            if (useA) bmpA = bmp else bmpB = bmp
        }
        useA = !useA
        if (px.size != dw * dh) px = IntArray(dw * dh)
        for (sy in 0 until sh) {
            val rb = sy * 2 * rs
            if (rb + sw * 2 >= yBuf.size) break
            for (sx in 0 until sw) {
                val v = yBuf[rb + sx * 2].toInt() and 0xFF
                val c = -0x1000000 or (v shl 16) or (v shl 8) or v
                val di = when (rot) {
                    90 -> sx * dw + (sh - 1 - sy)
                    270 -> (sw - 1 - sx) * dw + sy
                    180 -> (sh - 1 - sy) * dw + (sw - 1 - sx)
                    else -> sy * dw + sx
                }
                px[di] = c
            }
        }
        bmp.setPixels(px, 0, dw, 0, 0, dw, dh)
        var nx = -1f
        var ny = -1f
        if (tracked >= 0 && cols > 0) {
            val cx = tracked % cols
            val cy = tracked / cols
            val fx = ((cx + 0.5f) * CELL / w).coerceIn(0f, 1f)
            val fy = ((cy + 0.5f) * CELL / h).coerceIn(0f, 1f)
            when (rot) {
                90 -> { nx = 1f - fy; ny = fx }
                270 -> { nx = fy; ny = 1f - fx }
                180 -> { nx = 1f - fx; ny = 1f - fy }
                else -> { nx = fx; ny = fy }
            }
        }
        cb.onFrame(bmp, nx, ny, locked)
    }

    // ---------------------------------------------------------------- decoding

    private fun tryDecode() {
        if (tracked < 0 || cols == 0) return
        val n = frames.size
        if (n < 30) return
        val ts = DoubleArray(n)
        val v = IntArray(n)
        val tcx = tracked % cols
        val tcy = tracked / cols
        val cnt = cols * rows
        for (i in 0 until n) {
            val f = frames[i]
            ts[i] = f.ts / 1e9
            if (f.cells.size != cnt) return
            var m = 0
            for (dy in -1..1) {
                val yy = tcy + dy
                if (yy < 0 || yy >= rows) continue
                for (dx in -1..1) {
                    val xx = tcx + dx
                    if (xx < 0 || xx >= cols) continue
                    val q = f.cells[yy * cols + xx].toInt() and 0xFF
                    if (q > m) m = q
                }
            }
            v[i] = m
        }
        var lo = 255
        var hi = 0
        for (q in v) {
            if (q < lo) lo = q
            if (q > hi) hi = q
        }
        if (hi - lo < MIN_CONTRAST) return
        val th = (lo + hi) / 2.0
        val et = ArrayList<Double>()
        val er = ArrayList<Boolean>()
        for (i in 1 until n) {
            val a = v[i - 1]
            val b = v[i]
            if ((a < th) != (b < th)) {
                val fr = (th - a) / (b - a).toDouble()
                et.add(ts[i - 1] + fr * (ts[i] - ts[i - 1]))
                er.add(b >= th)
            }
        }
        for (bm in PERIODS) {
            val period = bm / 1000.0
            var finished = false
            for (e in et.indices) {
                if (!er[e]) continue
                if (et[e] < lastEnd) continue
                val r = decodeAt(et[e], et, ts, v, period)
                if (r == 1) {
                    finished = true
                    break
                }
                if (r == 2) break
            }
            if (finished) break
        }
    }

    private fun lowerBound(ts: DoubleArray, x: Double): Int {
        var l = 0
        var h = ts.size
        while (l < h) {
            val m = (l + h) ushr 1
            if (ts[m] < x) l = m + 1 else h = m
        }
        return l
    }

    /** 0 = no frame here, 1 = decoded, 2 = looks like a frame but data not complete yet. */
    private fun decodeAt(t0r: Double, et: List<Double>, ts: DoubleArray, v: IntArray, period: Double): Int {
        var sum = 0.0
        var c = 0
        for (e in et) {
            if (e < t0r - 0.4 * period) continue
            if (e > t0r + 8.4 * period) break
            val j = Math.round((e - t0r) / period).toInt()
            if (j in 0..8) {
                sum += e - j * period
                c++
            }
        }
        if (c < 6) return 0
        val t0 = sum / c
        val tLast = ts[ts.size - 1]

        fun bitVal(k: Int): Double {
            val ctr = t0 + (k + 0.5) * period
            val a = ctr - 0.25 * period
            val b = ctr + 0.25 * period
            var i = lowerBound(ts, a)
            var s = 0.0
            var cnt = 0
            while (i < ts.size && ts[i] <= b) {
                s += v[i]
                cnt++
                i++
            }
            return if (cnt == 0) Double.NaN else s / cnt
        }

        var hs = 0.0
        var ls = 0.0
        for (k in 0 until 8) {
            val x = bitVal(k)
            if (x.isNaN()) return 0
            if (k % 2 == 0) hs += x else ls += x
        }
        val hm = hs / 4
        val lm = ls / 4
        if (hm - lm < MIN_CONTRAST * 0.6) return 0
        val th = (hm + lm) / 2

        fun bit(k: Int): Int {
            val x = bitVal(k)
            if (x.isNaN()) return -1
            return if (x > th) 1 else 0
        }

        for (k in 0 until 8) {
            if (bit(k) != (if (k % 2 == 0) 1 else 0)) return 0
        }
        var sync = 0
        for (k in 8 until 16) {
            val b = bit(k)
            if (b < 0) return 0
            sync = (sync shl 1) or b
        }
        if (sync != 0xD3) return 0
        if (t0 + 24.75 * period > tLast) return 2
        var len = 0
        for (k in 16 until 24) {
            val b = bit(k)
            if (b < 0) return 0
            len = (len shl 1) or b
        }
        if (len < 5) return 0
        val total = 24 + len + 8
        if (t0 + (total - 1 + 0.75) * period > tLast) return 2
        val body = BooleanArray(len)
        for (k in 0 until len) {
            val b = bit(24 + k)
            if (b < 0) return 0
            body[k] = b == 1
        }
        var crc = 0
        for (k in 0 until 8) {
            val b = bit(24 + len + k)
            if (b < 0) return 0
            crc = (crc shl 1) or b
        }
        if (crc != Codec.crcOf(len, body)) return 0
        val msg = Codec.decodeBody(body, len) ?: return 0
        lastEnd = t0 + total * period
        deliver(msg, tLast)
        return 1
    }

    private fun deliver(m: Codec.Msg, nowSec: Double) {
        val key = m.type.toString() + "|" + m.call + "|" + m.text
        if (key == lastKey && nowSec - lastKeyTs < 60.0) {
            lastKeyTs = nowSec
            return
        }
        lastKey = key
        lastKeyTs = nowSec
        cb.onMessage(m)
    }
}
