package com.ledcomm

/**
 * Message format (v0).
 * Frame on the wire: PREAMBLE(8: 10101010) SYNC(8: 0xD3) LEN(8, body bits) BODY(LEN bits) CRC8(8)
 * Body: ver(2) type(2) ...  type 0 = text, type 1 = callsign beacon, types 2-3 reserved.
 * Text body: hasCall(1) [callsign literal] then tokens:
 *   00 + 10-bit dictionary word, 01 + literal (6-bit chars, 0 terminates), 10 + 8-bit canned phrase, 11 reserved.
 */
object Codec {
    const val VERSION = 0
    const val CHARS = " abcdefghijklmnopqrstuvwxyz0123456789-/'@:#+=_"

    val CANNED: List<String> = listOf(
        "ok", "yes", "no", "help", "need help", "stop", "wait", "come here",
        "on my way", "all clear", "danger", "where are you", "i am ok", "i am hurt",
        "copy", "repeat", "go back", "meet at camp", "need water", "need food",
        "found it", "lost", "stand by", "message received", "thanks", "turn on radio",
        "check radio", "come to my location", "do not move", "return to camp",
        "all good here", "sos"
    )

    private val WORD_TEXT = """
        the a an and or but if then so to of in on at by for with from up down out off over under near far
        here there where when what who why how which that this these those it its is are was were be been am
        do does did not no yes ok okay please thanks thank sorry hey hello hi bye goodbye
        i me my mine we us our you your he him his she her they them their
        don't can't won't i'm it's that's i'll we'll isn't aren't didn't
        go going went come coming came stay wait stop start keep take bring give get got have has had need want
        see saw look watch hear listen call send receive copy repeat say said tell ask answer help move run walk
        drive stand sit meet find found lost lose leave arrive arrived return turn follow lead hold carry pick
        drop open close lock check fix build make use try think know believe hope feel
        zero one two three four five six seven eight nine ten twenty thirty forty fifty hundred thousand
        first second third last next
        now soon later today tonight tomorrow yesterday morning noon afternoon evening night minute minutes
        hour hours day days week time early late until before after again always never
        north south east west northeast northwest southeast southwest left right ahead behind forward back
        straight above below inside outside around across between beside toward away together alone
        camp cabin house home base road trail path river creek lake pond bridge hill ridge peak mountain
        valley forest woods field meadow beach coast shore island trailhead parking lot gate fence town city
        village store shop station tower site spot place area location position
        truck car boat plane helicopter bike sled snowmachine atv vehicle engine tire fuel gas diesel battery
        power generator light flashlight lamp
        man woman men women people person group team friend family kid child children dog dogs
        food water fire wood shelter tent bag pack gear rope knife tool tools radio phone map compass gps
        medic doctor hospital ambulance police rescue blanket jacket boots clothes dry wet warm
        safe danger hurt injured sick broken bleeding bear moose wolf animal animals weather storm snow rain
        wind fog cold hot ice smoke flood
        channel frequency signal weak strong clear static roger standby message relay test net mic antenna range
        ready done good bad fine all everything nothing something stuck working fixed closed full empty low
        high fast slow big small more less many few some none every each both
        very too also still just only maybe probably must should can could will would may might cannot
        sos mayday emergency urgent critical
    """

    val WORDS: List<String> = (". , ? ! " + WORD_TEXT).trim().split(Regex("\\s+")).take(1024)

    private val INDEX: HashMap<String, Int> = HashMap()

    init {
        for (i in WORDS.indices) {
            if (!INDEX.containsKey(WORDS[i])) INDEX[WORDS[i]] = i
        }
    }

    private val TOKEN = Regex("[a-z0-9'@:#+=_/\\-]+|[.,?!]")

    class BitWriter {
        val bits = ArrayList<Boolean>()
        fun put(v: Int, n: Int) {
            for (i in n - 1 downTo 0) bits.add(((v shr i) and 1) == 1)
        }
    }

    class BitReader(private val bits: BooleanArray, private val n: Int) {
        var pos = 0
        fun left(): Int = n - pos
        fun get(k: Int): Int {
            var v = 0
            for (i in 0 until k) {
                v = (v shl 1) or (if (bits[pos]) 1 else 0)
                pos++
            }
            return v
        }
    }

    data class Msg(val type: Int, val call: String, val text: String)

    fun norm(s: String): String = s.lowercase().trim().replace(Regex("\\s+"), " ")

    private fun lit(w: BitWriter, s: String) {
        for (ch in s) {
            val i = CHARS.indexOf(ch)
            if (i > 0) w.put(i, 6)
        }
        w.put(0, 6)
    }

    private fun readLit(r: BitReader): String? {
        val sb = StringBuilder()
        while (true) {
            if (r.left() < 6) return null
            val c = r.get(6)
            if (c == 0) break
            if (c >= CHARS.length) return null
            sb.append(CHARS[c])
        }
        return sb.toString()
    }

    /** Returns body bits, or null if empty / too long (max 255 bits). */
    fun encodeMessage(text: String, call: String, includeCall: Boolean): BooleanArray? {
        val t = norm(text)
        val w = BitWriter()
        w.put(VERSION, 2)
        w.put(0, 2)
        val c = call.lowercase().trim()
        if (includeCall && c.isNotEmpty()) {
            w.put(1, 1)
            lit(w, c)
        } else {
            w.put(0, 1)
        }
        var tokens = 0
        val cid = CANNED.indexOf(t)
        if (cid >= 0) {
            w.put(2, 2)
            w.put(cid, 8)
            tokens++
        } else {
            for (m in TOKEN.findAll(t)) {
                val word = m.value
                val idx = INDEX[word]
                if (idx != null) {
                    w.put(0, 2)
                    w.put(idx, 10)
                } else {
                    w.put(1, 2)
                    lit(w, word)
                }
                tokens++
            }
        }
        if (tokens == 0) return null
        if (w.bits.size > 255) return null
        return w.bits.toBooleanArray()
    }

    fun encodeBeacon(call: String): BooleanArray {
        val w = BitWriter()
        w.put(VERSION, 2)
        w.put(1, 2)
        lit(w, call.lowercase().trim())
        return w.bits.toBooleanArray()
    }

    fun crc8(data: ByteArray): Int {
        var c = 0
        for (b in data) {
            c = c xor (b.toInt() and 0xFF)
            for (k in 0 until 8) {
                c = if ((c and 0x80) != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF
            }
        }
        return c
    }

    fun crcOf(len: Int, body: BooleanArray): Int {
        val nb = (body.size + 7) / 8
        val arr = ByteArray(1 + nb)
        arr[0] = len.toByte()
        for (i in body.indices) {
            if (body[i]) arr[1 + i / 8] = (arr[1 + i / 8].toInt() or (0x80 shr (i % 8))).toByte()
        }
        return crc8(arr)
    }

    fun buildFrame(body: BooleanArray): BooleanArray {
        val out = ArrayList<Boolean>()
        for (i in 0 until 8) out.add(i % 2 == 0)
        for (i in 7 downTo 0) out.add(((0xD3 shr i) and 1) == 1)
        for (i in 7 downTo 0) out.add(((body.size shr i) and 1) == 1)
        for (b in body) out.add(b)
        val crc = crcOf(body.size, body)
        for (i in 7 downTo 0) out.add(((crc shr i) and 1) == 1)
        return out.toBooleanArray()
    }

    fun decodeBody(bits: BooleanArray, n: Int): Msg? {
        val r = BitReader(bits, n)
        if (r.left() < 4) return null
        val ver = r.get(2)
        if (ver != VERSION) return null
        val type = r.get(2)
        if (type == 1) {
            val c = readLit(r) ?: return null
            return Msg(1, c.uppercase(), "")
        }
        if (type != 0) return null
        if (r.left() < 1) return null
        var call = ""
        if (r.get(1) == 1) {
            call = (readLit(r) ?: return null).uppercase()
        }
        val sb = StringBuilder()
        while (r.left() >= 2) {
            val t = r.get(2)
            val w: String
            if (t == 0) {
                if (r.left() < 10) return null
                val i = r.get(10)
                w = if (i < WORDS.size) WORDS[i] else "?"
            } else if (t == 1) {
                w = readLit(r) ?: return null
            } else if (t == 2) {
                if (r.left() < 8) return null
                val i = r.get(8)
                w = if (i < CANNED.size) CANNED[i] else "?"
            } else {
                w = "?"
            }
            if (w.length == 1 && ".,?!".contains(w)) {
                sb.append(w)
            } else {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(w)
            }
        }
        return Msg(0, call, sb.toString())
    }
}
