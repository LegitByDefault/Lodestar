package com.ledcomm

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import kotlin.concurrent.thread

/** Blinks the camera torch with a fixed bit period, scheduled against absolute time. */
class Transmitter(ctx: Context) {
    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    @Volatile var abort = false

    private fun torchId(): String? {
        try {
            for (id in cm.cameraIdList) {
                val c = cm.getCameraCharacteristics(id)
                val flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val back = c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                if (flash && back) return id
            }
        } catch (e: Exception) {
        }
        return null
    }

    private fun waitUntil(t: Long) {
        while (true) {
            if (abort) return
            val rem = t - System.nanoTime()
            if (rem <= 0) return
            if (rem > 4_000_000L) {
                try {
                    Thread.sleep((rem - 3_000_000L) / 1_000_000L)
                } catch (e: InterruptedException) {
                    return
                }
            }
        }
    }

    fun send(bits: BooleanArray, bitMs: Int, onDone: (Boolean) -> Unit) {
        abort = false
        thread(start = true, name = "tx") {
            val id = torchId()
            if (id == null) {
                onDone(false)
                return@thread
            }
            var cur = false
            fun setTorch(on: Boolean) {
                try {
                    cm.setTorchMode(id, on)
                    cur = on
                } catch (e: Exception) {
                }
            }
            val period = bitMs * 1_000_000L
            val start = System.nanoTime() + 400_000_000L
            for (k in bits.indices) {
                waitUntil(start + k * period)
                if (abort) break
                if (bits[k] != cur) setTorch(bits[k])
            }
            if (!abort) waitUntil(start + bits.size * period)
            setTorch(false)
            try {
                Thread.sleep(300)
            } catch (e: InterruptedException) {
            }
            onDone(!abort)
        }
    }
}
