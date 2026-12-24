package com.astrocam

import android.graphics.*
import java.io.File
import java.util.stream.IntStream
import kotlin.math.*

/** Multi-frame HDR: tile alignment, merge that skips movement, shadow lift, color and sharpening. */
object Hdr {
    private const val TILE = 256
    private const val PAD = 8
    private const val CELL = 32

    private fun lum(c: Int) = ((c shr 16 and 255) + (c shr 8 and 255) * 2 + (c and 255)) shr 2
    private fun clip(v: Int) = v.coerceIn(0, 255)

    private class Small(val w: Int, val h: Int, val p: IntArray)

    private fun small(file: File): Small {
        val b = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 8 })
        val p = IntArray(b.width * b.height)
        b.getPixels(p, 0, b.width, 0, 0, b.width, b.height)
        for (i in p.indices) p[i] = lum(p[i])
        return Small(b.width, b.height, p).also { b.recycle() }
    }

    private fun offset(a: Small, b: Small): Pair<Int, Int> {
        var best = Long.MAX_VALUE
        var bx = 0
        var by = 0
        for (dy in -10..10) for (dx in -10..10) {
            var sum = 0L
            for (y in 10 until a.h - 10 step 3) for (x in 10 until a.w - 10 step 3)
                sum += abs(a.p[y * a.w + x] - b.p[(y + dy) * b.w + x + dx])
            if (sum < best) { best = sum; bx = dx; by = dy }
        }
        return bx * 8 to by * 8
    }

    fun merge(files: List<File>, say: (String) -> Unit): Bitmap {
        // The biggest JPEG is usually the sharpest frame
        val base = files.maxBy { it.length() }
        val ref = BitmapFactory.decodeFile(base.path, BitmapFactory.Options().apply { inMutable = true })
        val w = ref.width
        val h = ref.height
        val sum = ShortArray(w * h * 3)
        val count = ByteArray(w * h)
        val refSmall = small(base)
        val cols = (w + TILE - 1) / TILE
        val rows = (h + TILE - 1) / TILE
        for ((k, file) in files.withIndex()) {
            say("Uniendo ${k + 1} de ${files.size}…")
            val frame = if (file == base) ref else BitmapFactory.decodeFile(file.path)
            val (gx, gy) = if (frame === ref) 0 to 0 else offset(refSmall, small(file))
            IntStream.range(0, cols * rows).parallel().forEach { t ->
                addTile(ref, frame, t % cols * TILE, t / cols * TILE, gx, gy, sum, count)
            }
            if (frame !== ref) frame.recycle()
        }
        say("Revelando la foto…")
        develop(ref, sum, count)
        sharpen(ref)
        return ref
    }

    private fun addTile(ref: Bitmap, frame: Bitmap, x0: Int, y0: Int, gx: Int, gy: Int, sum: ShortArray, count: ByteArray) {
        val w = ref.width
        val h = ref.height
        val tw = min(TILE, w - x0)
        val th = min(TILE, h - y0)
        val r = IntArray(tw * th)
        ref.getPixels(r, 0, tw, x0, y0, tw, th)
        val left = (x0 + gx - PAD).coerceIn(0, w - 1)
        val top = (y0 + gy - PAD).coerceIn(0, h - 1)
        val fw = (x0 + gx + tw + PAD).coerceIn(left + 1, w) - left
        val fh = (y0 + gy + th + PAD).coerceIn(top + 1, h) - top
        val f = IntArray(fw * fh)
        frame.getPixels(f, 0, fw, left, top, fw, fh)
        val ox = x0 + gx - left
        val oy = y0 + gy - top

        fun cost(dx: Int, dy: Int): Int {
            var total = 0
            var n = 0
            for (y in 0 until th step 4) for (x in 0 until tw step 4) {
                val fx = x + ox + dx
                val fy = y + oy + dy
                if (fx in 0 until fw && fy in 0 until fh) {
                    total += abs(lum(r[y * tw + x]) - lum(f[fy * fw + fx]))
                    n++
                }
            }
            return if (n < 16) Int.MAX_VALUE else total * 64 / n
        }
        var bx = 0
        var by = 0
        var best = cost(0, 0)
        for (jump in intArrayOf(2, 1)) {
            val cx = bx
            val cy = by
            val range = if (jump == 2) 6 else 1
            for (dy in -range..range step jump) for (dx in -range..range step jump) {
                val c = cost(cx + dx, cy + dy)
                if (c < best) { best = c; bx = cx + dx; by = cy + dy }
            }
        }
        for (y in 0 until th) for (x in 0 until tw) {
            val fx = x + ox + bx
            val fy = y + oy + by
            if (fx !in 0 until fw || fy !in 0 until fh) continue
            val c = f[fy * fw + fx]
            if (abs(lum(c) - lum(r[y * tw + x])) > 22) continue
            val i = (y0 + y) * w + x0 + x
            sum[i * 3] = (sum[i * 3] + (c shr 16 and 255)).toShort()
            sum[i * 3 + 1] = (sum[i * 3 + 1] + (c shr 8 and 255)).toShort()
            sum[i * 3 + 2] = (sum[i * 3 + 2] + (c and 255)).toShort()
            count[i]++
        }
    }

    private fun develop(out: Bitmap, sum: ShortArray, count: ByteArray) {
        val w = out.width
        val h = out.height
        val gw = (w + CELL - 1) / CELL
        val gh = (h + CELL - 1) / CELL
        val grid = FloatArray(gw * gh)
        val n = IntArray(gw * gh)
        for (y in 0 until h step 4) for (x in 0 until w step 4) {
            val i = y * w + x
            val g = y / CELL * gw + x / CELL
            grid[g] += (sum[i * 3] + 2 * sum[i * 3 + 1] + sum[i * 3 + 2]) / 4f / count[i]
            n[g]++
        }
        for (g in grid.indices) grid[g] /= max(1, n[g]).toFloat()
        repeat(2) {
            val old = grid.copyOf()
            for (y in 0 until gh) for (x in 0 until gw) {
                var s = 0f
                for (dy in -1..1) for (dx in -1..1) s += old[(y + dy).coerceIn(0, gh - 1) * gw + (x + dx).coerceIn(0, gw - 1)]
                grid[y * gw + x] = s / 9f
            }
        }
        // Dark areas get more light than bright ones
        val gain = FloatArray(grid.size) { val d = 1f - grid[it] / 255f; 1.2f * (1f + 1.1f * d * d) }
        val curve = IntArray(4096) { i ->
            var v = i / 4f / 255f
            if (v > 0.75f) v = 0.75f + 0.25f * tanh((v - 0.75f) * 4f)
            v += 0.25f * (v * v * (3f - 2f * v) - v)
            clip((v * 255f).toInt())
        }
        val row = IntArray(w)
        for (y in 0 until h) {
            val py = (y.toFloat() / CELL - 0.5f).coerceIn(0f, gh - 1f)
            val y0 = py.toInt()
            val y1 = min(y0 + 1, gh - 1)
            val ty = py - y0
            for (x in 0 until w) {
                val px = (x.toFloat() / CELL - 0.5f).coerceIn(0f, gw - 1f)
                val x0 = px.toInt()
                val x1 = min(x0 + 1, gw - 1)
                val tx = px - x0
                val a = gain[y0 * gw + x0] * (1 - tx) + gain[y0 * gw + x1] * tx
                val b = gain[y1 * gw + x0] * (1 - tx) + gain[y1 * gw + x1] * tx
                val i = y * w + x
                val k = 4f * (a * (1 - ty) + b * ty) / count[i]
                val red = curve[min(4095, (sum[i * 3] * k).toInt())]
                val green = curve[min(4095, (sum[i * 3 + 1] * k).toInt())]
                val blue = curve[min(4095, (sum[i * 3 + 2] * k).toInt())]
                val l = (red + 2 * green + blue) / 4
                row[x] = Color.rgb(clip(l + (red - l) * 6 / 5), clip(l + (green - l) * 6 / 5), clip(l + (blue - l) * 6 / 5))
            }
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
    }

    private fun sharpen(out: Bitmap) {
        val w = out.width
        val line = Array(3) { IntArray(w) }
        out.getPixels(line[0], 0, w, 0, 0, w, 1)
        out.getPixels(line[1], 0, w, 0, 1, w, 1)
        val result = IntArray(w)
        for (y in 1 until out.height - 1) {
            val up = line[(y - 1) % 3]
            val mid = line[y % 3]
            val down = line[(y + 1) % 3]
            out.getPixels(down, 0, w, 0, y + 1, w, 1)
            mid.copyInto(result)
            for (x in 1 until w - 1) {
                val c = mid[x]
                val d = lum(c) - (lum(up[x]) + lum(down[x]) + lum(mid[x - 1]) + lum(mid[x + 1])) / 4
                if (abs(d) < 3) continue
                val boost = (d * 3 / 4).coerceIn(-24, 24)
                result[x] = Color.rgb(clip((c shr 16 and 255) + boost), clip((c shr 8 and 255) + boost), clip((c and 255) + boost))
            }
            out.setPixels(result, 0, w, 0, y, w, 1)
        }
    }
}
