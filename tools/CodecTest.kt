import com.ledcomm.Codec

fun rt(text: String, call: String, inc: Boolean) {
    val body = Codec.encodeMessage(text, call, inc)
    if (body == null) { println("NULL for: $text"); return }
    val frame = Codec.buildFrame(body)
    // parse frame like the receiver does
    val len = (16 until 24).fold(0) { a, k -> (a shl 1) or (if (frame[k]) 1 else 0) }
    val b2 = BooleanArray(len) { frame[24 + it] }
    val crc = (0 until 8).fold(0) { a, k -> (a shl 1) or (if (frame[24 + len + k]) 1 else 0) }
    val ok = crc == Codec.crcOf(len, b2)
    val m = Codec.decodeBody(b2, len)
    println("[$text] bits=${frame.size} (~${frame.size / 10.0}s @100ms) crc=$ok -> ${m?.call}: ${m?.text}")
}

fun main() {
    println("words=${Codec.WORDS.size}")
    rt("hey jim where is the food?", "WSKK463", true)
    rt("hey jim where is the food?", "", false)
    rt("need help", "", false)
    rt("Meet at camp", "ak1", true)
    rt("check-in at 7pm, bring batteries.", "", false)
    val b = Codec.buildFrame(Codec.encodeBeacon("WSKK463"))
    val len = (16 until 24).fold(0) { a, k -> (a shl 1) or (if (b[k]) 1 else 0) }
    println("beacon bits=${b.size} -> ${Codec.decodeBody(BooleanArray(len) { b[24 + it] }, len)}")
}
