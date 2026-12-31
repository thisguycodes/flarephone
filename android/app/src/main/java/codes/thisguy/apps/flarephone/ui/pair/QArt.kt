package codes.thisguy.apps.flarephone.ui.pair

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import codes.thisguy.apps.flarephone.R
import java.util.BitSet
import kotlin.math.abs
import kotlin.math.max

// QR code version 10, level L, mask 3: 4 blocks with 18 check bytes each; where their data bytes start and end:
private const val SIZE = 57
private val BLOCKS = listOf(0, 68, 136, 205, 274)
private const val CHECK = 18

/** The light border that every QR code needs. */
private const val BORDER = 4
private val NAVY = Color.rgb(0x10, 0x1A, 0x2F)
private val GRADIENT = listOf(Color.rgb(0xFF, 0xC9, 0x3F), Color.rgb(0xFF, 0x8C, 0x32), Color.rgb(0xF4, 0x51, 0x2F))

/** The code in the colours of the app, one pixel per module, so enlarge it without a filter. Takes a moment. */
fun codePicture(context: Context, url: String, digits: String): Bitmap {
    val logo = createBitmap(SIZE, SIZE)
    checkNotNull(ContextCompat.getDrawable(context, R.drawable.ic_launcher_foreground)).run {
        setBounds(-14, -18, 78, 74)
        draw(Canvas(logo))
    }
    val code = qart(url, digits) { x, y -> Color.alpha(logo[x, y]) > 127 }
    val size = SIZE + 2 * BORDER
    val colors = IntArray(size * size) {
        val (x, y) = it % size to it / size
        if (code.getOrNull(y - BORDER)?.getOrNull(x - BORDER) == true) NAVY else light(x / (size - 1f), y / (size - 1f))
    }
    return Bitmap.createBitmap(colors, size, size, Bitmap.Config.ARGB_8888)
}

/** From the top right to the bottom left. */
private fun light(x: Float, y: Float): Int {
    val t = ((1 - x) * .45f + y) / 1.45f * 2
    return if (t < 1) ColorUtils.blendARGB(GRADIENT[0], GRADIENT[1], t) else ColorUtils.blendARGB(GRADIENT[1], GRADIENT[2], t - 1)
}

/**
 * A QR code of [url], [digits] (a multiple of three) and as many more digits as fit, chosen so that the light modules draw [logo].
 * Every module is a xor of data bits, so a free bit can be spent on any one module it changes
 * (https://research.swtch.com/qart). The logo comes first, then the dark around it.
 */
internal fun qart(url: String, digits: String, logo: (x: Int, y: Int) -> Boolean): Array<BooleanArray> {
    val data = BitSet()
    var end = 0
    fun put(value: Int, bits: Int) = repeat(bits) { data[end++] = value shr (bits - 1 - it) and 1 == 1 }
    put(4, 4) // bytes
    put(url.length, 16)
    url.forEach { put(it.code, 8) }
    val groups = (BLOCKS.last() * 8 - end - 16) / 10 - digits.length / 3 // free ones, three digits in ten bits
    put(1, 4) // digits
    put(digits.length + 3 * groups, 12)
    digits.chunked(3).forEach { put(it.toInt(), 10) }

    val modules = fixedModules()
    val places = freePlaces(modules)
    val light = (0 until SIZE * SIZE).filter { logo(it % SIZE, it / SIZE) }
    val distance = places.map { p -> light.minOf { square(it % SIZE - p % SIZE) + square(it / SIZE - p / SIZE) } }
    val order = places.indices.sortedBy { distance[it] }

    val zeros = mutableSetOf<Int>() // the first bits of groups that came out above 999
    while (true) {
        val code = encode(data)
        val free = (end until end + 10 * groups).filter { it !in zeros }.map { encode(BitSet().apply { set(it) }) }.toMutableList()
        for (i in order) {
            val row = free.removeAt(free.indexOfLast { it[i] }.takeIf { it >= 0 } ?: continue)
            free.forEach { if (it[i]) it.xor(row) }
            if (code[i] xor mask(places[i]) != (distance[i] != 0)) code.xor(row)
        }
        val bad = (end until end + 10 * groups step 10).filter { g -> (0..9).fold(0) { n, i -> 2 * n + code.bit(position(g + i)) } > 999 }
        if (bad.isEmpty()) {
            places.forEachIndexed { i, p -> modules[p] = code[i] xor mask(p) }
            return Array(SIZE) { y -> BooleanArray(SIZE) { x -> modules[y * SIZE + x]!! } }
        }
        zeros += bad
    }
}

private fun square(n: Int) = n * n
private fun BitSet.bit(i: Int) = if (this[i]) 1 else 0
private fun mask(place: Int) = (place % SIZE + place / SIZE) % 3 == 0

/** Finders, timing, alignment, format and version. */
private fun fixedModules(): Array<Boolean?> {
    val m = arrayOfNulls<Boolean>(SIZE * SIZE)
    fun set(x: Int, y: Int, dark: Boolean) { if (x in 0 until SIZE && y in 0 until SIZE) m[y * SIZE + x] = dark }
    fun rings(cx: Int, cy: Int, radius: Int, light: Set<Int>) {
        for (x in -radius..radius) for (y in -radius..radius) set(cx + x, cy + y, max(abs(x), abs(y)) !in light)
    }
    for (i in 0 until SIZE) { set(i, 6, i % 2 == 0); set(6, i, i % 2 == 0) }
    for ((x, y) in listOf(28 to 6, 6 to 28, 28 to 28, 50 to 28, 28 to 50, 50 to 50)) rings(x, y, 2, setOf(1))
    for ((x, y) in listOf(3 to 3, SIZE - 4 to 3, 3 to SIZE - 4)) rings(x, y, 4, setOf(2, 4))
    for (i in 0..14) {
        val dark = 0x789D shr i and 1 == 1 // level L, mask 3
        if (i < 8) set(SIZE - 1 - i, 8, dark) else set(8, SIZE - 15 + i, dark)
        if (i < 8) set(8, if (i < 6) i else i + 1, dark) else set(if (i == 8) 7 else 14 - i, 8, dark)
    }
    set(8, SIZE - 8, true)
    for (i in 0..17) {
        val dark = 0x0A4D3 shr i and 1 == 1 // version 10
        set(SIZE - 11 + i % 3, i / 3, dark)
        set(i / 3, SIZE - 11 + i % 3, dark)
    }
    return m
}

/** Where the bits of the code go: up and down in columns two modules wide, from the right. */
private fun freePlaces(modules: Array<Boolean?>) = ((SIZE - 1 downTo 8 step 2) + listOf(5, 3, 1)).flatMapIndexed { i, x ->
    val rows = 0 until SIZE
    (if (i % 2 == 0) rows.reversed() else rows).flatMap { y -> listOf(y * SIZE + x, y * SIZE + x - 1) }
}.filter { modules[it] == null }

/** The blocks are interleaved byte by byte; the last two are one byte longer. */
private fun position(dataBit: Int): Int {
    val byte = dataBit / 8
    val block = BLOCKS.indexOfLast { it <= byte }
    val row = byte - BLOCKS[block]
    return (row * 4 + if (row < 68) block else block - 2) * 8 + dataBit % 8
}

private fun times(a: Int, b: Int): Int = // in GF(256)
    (7 downTo 0).fold(0) { r, i -> (r * 2 xor (r shr 7) * 0x11D) xor (b shr i and 1) * a }

private val generator = (1..CHECK).runningFold(1) { root, _ -> times(root, 2) }.take(CHECK)
    .fold(listOf(1)) { g, root -> List(g.size + 1) { g.getOrElse(it) { 0 } xor times(root, g.getOrElse(it - 1) { 0 }) } }
private val multiples = Array(256) { factor -> IntArray(CHECK) { times(generator[it + 1], factor) } }

/** The data bits in their places, with the Reed-Solomon check bytes of every block. */
private fun encode(data: BitSet): BitSet {
    val code = BitSet()
    data.stream().forEach { code.set(position(it)) }
    for (block in 0..3) {
        val bytes = BLOCKS[block] until BLOCKS[block + 1]
        if (data[bytes.first * 8, bytes.last * 8 + 8].isEmpty) continue
        val rest = IntArray(CHECK + 1)
        for (byte in bytes) {
            val factor = (0..7).fold(rest[0]) { n, i -> n xor (data.bit(byte * 8 + i) shl (7 - i)) }
            for (i in 0 until CHECK) rest[i] = rest[i + 1] xor multiples[factor][i]
        }
        for (i in 0 until CHECK * 8) code[(BLOCKS.last() + i / 8 * 4 + block) * 8 + i % 8] = rest[i / 8] shr (7 - i % 8) and 1 == 1
    }
    return code
}
