package com.enfoque.camara

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * Fusión de ráfagas propia de Enfoque, inspirada en la idea de HDR+ (alinear y promediar con rechazo
 * de "fantasmas"). Es Kotlin puro, sin Android, para poder medirla en una PC.
 */
object BurstMerge {
    interface Image {
        val width: Int
        val height: Int
        /** Lee un rectángulo ARGB que está completamente dentro de la imagen. */
        fun read(dst: IntArray, x: Int, y: Int, w: Int, h: Int)
    }

    fun interface Sink {
        /** Escribe filas completas. Puede llamarse desde varios hilos, nunca con filas repetidas. */
        fun write(rows: IntArray, y: Int, h: Int)
    }

    private const val T = 32
    private const val STEP = T / 2
    private const val CELL = 64
    private const val SMALL = 8
    private const val REACH = 8 // búsqueda fina: 4 + 2 + 1

    private fun luma(c: Int) = (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8

    private class Small(val w: Int, val h: Int, val p: IntArray)

    private fun downscale(img: Image): Small {
        val w = img.width / SMALL
        val h = img.height / SMALL
        val out = IntArray(w * h)
        val strip = IntArray(img.width * SMALL)
        for (y in 0 until h) {
            img.read(strip, 0, y * SMALL, img.width, SMALL)
            for (x in 0 until w) {
                var s = 0
                for (j in 0 until SMALL step 2) for (i in 0 until SMALL step 2) s += luma(strip[j * img.width + x * SMALL + i])
                out[y * w + x] = s / 16
            }
        }
        return Small(w, h, out)
    }

    /** Desplazamiento global (en píxeles de la imagen chica) de [b] respecto de [a]. */
    private fun globalShift(a: Small, b: Small): Pair<Int, Int> {
        val r = min(12, min(a.w, a.h) / 4)
        var best = Long.MAX_VALUE
        var bx = 0
        var by = 0
        for (dy in -r..r) for (dx in -r..r) {
            var s = 0L
            var y = r
            while (y < a.h - r) {
                var x = r
                while (x < a.w - r) {
                    s += abs(a.p[y * a.w + x] - b.p[(y + dy) * b.w + x + dx])
                    x += 2
                }
                y += 2
            }
            if (s < best || (s == best && abs(dx) + abs(dy) < abs(bx) + abs(by))) { best = s; bx = dx; by = dy }
        }
        return bx to by
    }

    private fun sharpness(s: Small): Long {
        var sum = 0L
        for (y in 0 until s.h - 1) for (x in 0 until s.w - 1) {
            val c = s.p[y * s.w + x]
            sum += abs(c - s.p[y * s.w + x + 1]) + abs(c - s.p[(y + 1) * s.w + x])
        }
        return sum
    }

    /** Lee un rectángulo que puede salirse de la imagen (repite el borde). */
    private fun readClamped(img: Image, dst: IntArray, x: Int, y: Int, w: Int, h: Int, tmp: IntArray) {
        if (x >= 0 && y >= 0 && x + w <= img.width && y + h <= img.height) { img.read(dst, x, y, w, h); return }
        val cx = x.coerceIn(0, img.width - w)
        val cy = y.coerceIn(0, img.height - h)
        img.read(tmp, cx, cy, w, h)
        for (j in 0 until h) {
            val sy = (y + j - cy).coerceIn(0, h - 1)
            for (i in 0 until w) dst[j * w + i] = tmp[sy * w + (x + i - cx).coerceIn(0, w - 1)]
        }
    }

    /** Diferencia media al cuadrado de brillo entre dos bloques T×T (1 de cada 4 píxeles). */
    private fun diff2(a: IntArray, b: IntArray): Float {
        var s = 0L
        var j = 0
        while (j < T) {
            var i = (j shr 1) and 1
            while (i < T) {
                val d = luma(a[j * T + i]) - luma(b[j * T + i])
                s += d * d
                i += 2
            }
            j += 2
        }
        return s.toFloat() / (T * T / 4)
    }

    private class Aligned(val cols: Int, val dx: IntArray, val dy: IntArray, val noise: FloatArray)

    /** Alinea por celdas y estima cuánta diferencia es "solo ruido" según el brillo. */
    private fun align(ref: Image, img: Image, gx: Int, gy: Int): Aligned {
        val cols = (ref.width + CELL - 1) / CELL
        val rows = (ref.height + CELL - 1) / CELL
        val dx = IntArray(cols * rows)
        val dy = IntArray(cols * rows)
        // Se lee una sola vez una ventana más grande y se busca dentro de ella.
        val big = CELL + 2 * REACH
        val a = IntArray(CELL * CELL)
        val win = IntArray(big * big)
        val aL = IntArray(CELL * CELL)
        val wL = IntArray(big * big)
        val tmp = IntArray(big * big)
        val samples = Array(8) { ArrayList<Float>() }
        for (r in 0 until rows) for (c in 0 until cols) {
            readClamped(ref, a, c * CELL, r * CELL, CELL, CELL, tmp)
            readClamped(img, win, c * CELL + gx - REACH, r * CELL + gy - REACH, big, big, tmp)
            var mean = 0L
            for (i in a.indices) { aL[i] = luma(a[i]); mean += aL[i] }
            for (i in win.indices) wL[i] = luma(win[i])
            var bx = 0
            var by = 0
            var best = Float.MAX_VALUE
            fun tryShift(x: Int, y: Int) {
                var s = 0
                var j = 0
                while (j < CELL) {
                    var i = 0
                    val row = (j + y + REACH) * big + x + REACH
                    while (i < CELL) {
                        s += abs(aL[j * CELL + i] - wL[row + i])
                        i += 3
                    }
                    j += 3
                }
                // Ante empate preferimos el movimiento global: en zonas lisas no hay que inventar.
                val score = s * (1f + 0.002f * (abs(x) + abs(y)))
                if (score < best) { best = score; bx = x; by = y }
            }
            tryShift(0, 0)
            for (step in intArrayOf(4, 2, 1)) {
                val ox = bx
                val oy = by
                for (j in -1..1) for (i in -1..1) if (i != 0 || j != 0) tryShift(ox + i * step, oy + j * step)
            }
            dx[r * cols + c] = gx + bx
            dy[r * cols + c] = gy + by
            var d2 = 0L
            for (j in 0 until CELL step 2) for (i in 0 until CELL step 2) {
                val d = aL[j * CELL + i] - wL[(j + by + REACH) * big + i + bx + REACH]
                d2 += d * d
            }
            samples[((mean / a.size) / 32).toInt().coerceIn(0, 7)].add(d2.toFloat() / (a.size / 4))
        }
        val all = samples.flatMap { it }.sorted()
        val global = max(3f, all[all.size / 2])
        val noise = FloatArray(8) { k ->
            val s = samples[k].sorted()
            if (s.size < 12) global else max(3f, s[s.size * 2 / 5])
        }
        return Aligned(cols, dx, dy, noise)
    }

    /**
     * Fusiona [frames] (mismo tamaño) y entrega el resultado a [sink].
     * [shadowGain] > 1 levanta las sombras sin quemar las luces (para ráfagas subexpuestas).
     */
    fun merge(frames: List<Image>, sink: Sink, shadowGain: Float = 1f, threads: Int = 4, progress: (Int) -> Unit = {}) {
        require(frames.isNotEmpty())
        val width = frames[0].width
        val height = frames[0].height
        require(frames.all { it.width == width && it.height == height })
        val smalls = frames.map { downscale(it) }
        val refIdx = smalls.indices.maxByOrNull { sharpness(smalls[it]) }!!
        val ref = frames[refIdx]
        val others = frames.indices.filter { it != refIdx }.map { frames[it] }
        val results = arrayOfNulls<Aligned>(others.size)
        var alignError: Throwable? = null
        var k = 0
        for (group in frames.indices.filter { it != refIdx }.chunked(threads.coerceAtLeast(1))) {
            group.map { i ->
                val slot = k++
                Thread {
                    try {
                        val (gx, gy) = globalShift(smalls[refIdx], smalls[i])
                        results[slot] = align(ref, frames[i], gx * SMALL, gy * SMALL)
                    } catch (e: Throwable) { alignError = e }
                }.also { it.start() }
            }.forEach { it.join() }
            progress(30 * k / others.size)
        }
        alignError?.let { throw it }
        val aligned = results.map { it!! }

        val window = FloatArray(T) { (0.5 - 0.5 * cos(2 * PI * (it + 0.5) / T)).toFloat() }
        val tone = FloatArray(256) { v ->
            if (v == 0) shadowGain else {
                val x = v / 255f
                shadowGain / (1f + (shadowGain - 1f) * x)
            }
        }
        val tileRows = (height + STEP - 1) / STEP
        var done = 0
        val lock = Any()
        val n = threads.coerceIn(1, tileRows)
        var failure: Throwable? = null
        val workers = (0 until n).map { t ->
            val first = tileRows * t / n
            val last = tileRows * (t + 1) / n
            Thread {
                try {
                    mergeStripe(ref, others, aligned, window, tone, first, last, sink, lock) {
                        synchronized(lock) { done++; if (done % 8 == 0) progress(30 + 70 * done / tileRows) }
                    }
                } catch (e: Throwable) { failure = e }
            }.also { it.start() }
        }
        workers.forEach { it.join() }
        failure?.let { throw it }
    }

    /** Procesa las filas de salida [first*STEP, last*STEP). */
    private fun mergeStripe(
        ref: Image, others: List<Image>, aligned: List<Aligned>, window: FloatArray, tone: FloatArray,
        first: Int, last: Int, sink: Sink, lock: Any, rowDone: () -> Unit
    ) {
        val width = ref.width
        val height = ref.height
        val acc = Array(4) { FloatArray(width * T) } // r, g, b, peso de ventana
        val a = IntArray(T * T)
        val b = IntArray(T * T)
        val tmp = IntArray(T * T)
        val sum = Array(3) { FloatArray(T * T) }
        val outRows = IntArray(width * STEP)
        // La fila de bloques anterior a la franja aporta a sus primeras filas.
        for (ty in first - 1 until last) {
            val y0 = ty * STEP
            var x0 = -STEP
            while (x0 < width) {
                readClamped(ref, a, x0, y0, T, T, tmp)
                var mean = 0L
                for (i in 0 until T * T) {
                    val c = a[i]
                    mean += luma(c)
                    sum[0][i] = ((c shr 16) and 255).toFloat()
                    sum[1][i] = ((c shr 8) and 255).toFloat()
                    sum[2][i] = (c and 255).toFloat()
                }
                val bin = ((mean / (T * T)) / 32).toInt().coerceIn(0, 7)
                var total = 1f
                val cx = (x0 + STEP).coerceIn(0, width - 1) / CELL
                val cy = (y0 + STEP).coerceIn(0, height - 1) / CELL
                for (k in others.indices) {
                    val al = aligned[k]
                    val cell = cy * al.cols + cx
                    readClamped(others[k], b, x0 + al.dx[cell], y0 + al.dy[cell], T, T, tmp)
                    val ratio = diff2(a, b) / al.noise[bin]
                    val w = if (ratio <= 1.6f) 1f else max(0f, 1f - (ratio - 1.6f) / 1.6f)
                    if (w <= 0f) continue
                    total += w
                    for (i in 0 until T * T) {
                        val c = b[i]
                        sum[0][i] += w * ((c shr 16) and 255)
                        sum[1][i] += w * ((c shr 8) and 255)
                        sum[2][i] += w * (c and 255)
                    }
                }
                for (j in 0 until T) {
                    for (i in 0 until T) {
                        val x = x0 + i
                        if (x < 0 || x >= width) continue
                        val wv = window[j] * window[i]
                        val p = j * width + x
                        val q = j * T + i
                        acc[0][p] += wv * sum[0][q] / total
                        acc[1][p] += wv * sum[1][q] / total
                        acc[2][p] += wv * sum[2][q] / total
                        acc[3][p] += wv
                    }
                }
                x0 += STEP
            }
            // Las primeras STEP filas del acumulador ya están completas.
            if (ty >= first && y0 < height) {
                val rows = min(STEP, height - y0)
                for (p in 0 until width * rows) {
                    val w = acc[3][p]
                    var r = acc[0][p] / w
                    var g = acc[1][p] / w
                    var bl = acc[2][p] / w
                    val peak = max(r, max(g, bl))
                    val gain = tone[peak.toInt().coerceIn(0, 255)]
                    r *= gain; g *= gain; bl *= gain
                    outRows[p] = (255 shl 24) or
                        (min(255, (r + 0.5f).toInt()) shl 16) or
                        (min(255, (g + 0.5f).toInt()) shl 8) or
                        min(255, (bl + 0.5f).toInt())
                }
                synchronized(lock) { sink.write(outRows, y0, rows) }
                rowDone()
            }
            for (ch in acc) {
                System.arraycopy(ch, width * STEP, ch, 0, width * (T - STEP))
                ch.fill(0f, width * (T - STEP), width * T)
            }
        }
    }
}
