import com.ledcomm.Codec
import com.ledcomm.Receiver
import java.lang.reflect.Proxy
import java.util.Random

fun sim(text: String, bitMs: Int, fps: Double, noise: Int, seed: Long, lead: Double): String {
    val body = Codec.encodeMessage(text, "WSKK463", true)!!
    val bits = Codec.buildFrame(body)
    val rnd = Random(seed)
    val period = bitMs / 1000.0
    val latency = 0.025 + rnd.nextDouble() * 0.01
    val start = lead
    val end = start + bits.size * period + 1.5
    val ts = ArrayList<Double>(); val v = ArrayList<Int>()
    var t = rnd.nextDouble() * 0.03
    while (t < end) {
        // exposure ~ 8 ms, torch state sampled at mid exposure; sender timing jitter 8 ms
        val k = Math.floor((t + 0.004 - start - latency) / period).toInt()
        var on = k >= 0 && k < bits.size && bits[k]
        // edge jitter
        val kj = Math.floor((t + 0.004 - start - latency + (rnd.nextDouble() - 0.5) * 0.016) / period).toInt()
        on = kj >= 0 && kj < bits.size && bits[kj]
        val base = if (on) 250 else 45
        v.add((base + (rnd.nextGaussian() * noise)).toInt().coerceIn(0, 255))
        ts.add(1000.0 + t)
        t += (1.0 / fps) * (1 + (rnd.nextDouble() - 0.5) * 0.06)
    }
    val tsA = ts.toDoubleArray(); val vA = v.toIntArray()
    // build edges like Receiver.tryDecode
    var lo = 255; var hi = 0
    for (q in vA) { if (q < lo) lo = q; if (q > hi) hi = q }
    val th = (lo + hi) / 2.0
    val et = ArrayList<Double>(); val er = ArrayList<Boolean>()
    for (i in 1 until vA.size) {
        val a = vA[i - 1]; val b = vA[i]
        if ((a < th) != (b < th)) { val fr = (th - a) / (b - a).toDouble(); et.add(tsA[i - 1] + fr * (tsA[i] - tsA[i - 1])); er.add(b >= th) }
    }
    val f = Receiver::class.java.getDeclaredField("lastEnd"); f.isAccessible = true
    val ufield = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe"); ufield.isAccessible = true
    val unsafe = ufield.get(null) as sun.misc.Unsafe
    val rx = unsafe.allocateInstance(Receiver::class.java) as Receiver
    var got = "none"
    val cbF = Receiver::class.java.getDeclaredField("cb"); cbF.isAccessible = true
    cbF.set(rx, Proxy.newProxyInstance(Receiver.Callback::class.java.classLoader, arrayOf(Receiver.Callback::class.java)) { _, m, args ->
        if (m.name == "onMessage") { val mm = args[0] as Codec.Msg; got = mm.call + ": " + mm.text }
        null
    })
    val da = Receiver::class.java.getDeclaredMethod("decodeAt", Double::class.java, List::class.java, DoubleArray::class.java, IntArray::class.java, Double::class.java)
    da.isAccessible = true
    f.setDouble(rx, 0.0)
    for (e in et.indices) {
        if (!er[e]) continue
        val r = da.invoke(rx, et[e], et, tsA, vA, period) as Int
        if (r == 1) break
    }
    return got
}

fun main() {
    val msg = "hey jim where is the food?"
    for (bm in intArrayOf(133, 100, 75)) for (noise in intArrayOf(5, 25)) {
        var ok = 0
        for (s in 1..20) if (sim(msg, bm, 30.0, noise, s.toLong(), 1.0).endsWith(msg)) ok++
        println("bit=${bm}ms noise=$noise @30fps: $ok/20 decoded")
    }
    var ok = 0
    for (s in 1..20) if (sim(msg, 67, 60.0, 15, s.toLong(), 1.0).endsWith(msg)) ok++
    println("bit=67ms noise=15 @60fps: $ok/20 decoded")
}
