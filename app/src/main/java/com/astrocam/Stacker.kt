package com.astrocam

import android.graphics.*
import java.io.File
import kotlin.math.*

/** Aligns the burst on bright points (stars), averages it and stretches faint light. */
object Stacker {
    class Star(val x: Float, val y: Float, val power: Int)

    /** current = rotate(angle) * reference + (x, y), measured at half resolution */
    class Move(val angle: Float = 0f, val x: Float = 0f, val y: Float = 0f) {
        fun apply(s: Star) = floatArrayOf(cos(angle) * s.x - sin(angle) * s.y + x, sin(angle) * s.x + cos(angle) * s.y + y)
    }

    private fun stars(file: File): List<Star> {
        val b = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 2 })
        val w = b.width
        val h = b.height
        val p = IntArray(w * h)
        b.getPixels(p, 0, w, 0, 0, w, h)
        b.recycle()
        for (i in p.indices) {
            val c = p[i]
            p[i] = ((c shr 16 and 255) + (c shr 8 and 255) * 2 + (c and 255)) / 4
        }
        val found = ArrayList<Star>()
        for (y in 8 until h - 8) for (x in 8 until w - 8) {
            val i = y * w + x
            val v = p[i]
            val back = (p[i - 8] + p[i + 8] + p[i - 8 * w] + p[i + 8 * w]) / 4
            if (v - back < 25) continue
            var peak = true
            var sx = 0f
            var sy = 0f
            var total = 0
            for (dy in -3..3) for (dx in -3..3) {
                val u = p[i + dy * w + dx]
                if (u > v || (u == v && (dy < 0 || (dy == 0 && dx < 0)))) peak = false
                val weight = max(0, u - back)
                sx += dx * weight
                sy += dy * weight
                total += weight
            }
            if (peak) found.add(Star(x + sx / total, y + sy / total, v - back))
        }
        return found.sortedByDescending { it.power }.take(80)
    }

    private fun align(ref: List<Star>, current: List<Star>, previous: Move): Move? {
        var move = previous
        for (radius in listOf(30f, 6f)) {
            val pairs = ref.mapNotNull { r ->
                val q = move.apply(r)
                val near = current.minByOrNull { hypot(it.x - q[0], it.y - q[1]) }
                if (near != null && hypot(near.x - q[0], near.y - q[1]) < radius) r to near else null
            }
            if (pairs.size < 4) return null
            val rx = pairs.map { it.first.x }.average().toFloat()
            val ry = pairs.map { it.first.y }.average().toFloat()
            val cx = pairs.map { it.second.x }.average().toFloat()
            val cy = pairs.map { it.second.y }.average().toFloat()
            var dot = 0f
            var cross = 0f
            for ((r, c) in pairs) {
                dot += (r.x - rx) * (c.x - cx) + (r.y - ry) * (c.y - cy)
                cross += (r.x - rx) * (c.y - cy) - (r.y - ry) * (c.x - cx)
            }
            val a = atan2(cross, dot)
            move = Move(a, cx - (cos(a) * rx - sin(a) * ry), cy - (sin(a) * rx + cos(a) * ry))
        }
        return move
    }

    fun stack(files: List<File>, stretch: Boolean, count: (Int) -> Unit, say: (String) -> Unit): Bitmap {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(files[0].path, size)
        val w = size.outWidth
        val h = size.outHeight
        val sum = ShortArray(w * h * 3)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val row = IntArray(w)
        val ref = stars(files[0])
        var move = Move()
        var n = 0
        for ((k, file) in files.withIndex()) {
            say("Uniendo ${k + 1} de ${files.size}…")
            // Without enough stars the frames are averaged as they are
            if (k > 0 && ref.size >= 4) move = align(ref, stars(file), move) ?: continue
            val m = Matrix()
            m.setRotate(Math.toDegrees(move.angle.toDouble()).toFloat())
            m.postTranslate(move.x * 2, move.y * 2)
            val back = Matrix()
            m.invert(back)
            val source = BitmapFactory.decodeFile(file.path)
            canvas.drawBitmap(source, back, Paint(Paint.FILTER_BITMAP_FLAG))
            source.recycle()
            for (y in 0 until h) {
                out.getPixels(row, 0, w, 0, y, w, 1)
                var i = y * w * 3
                for (c in row) {
                    sum[i] = (sum[i] + (c shr 16 and 255)).toShort(); i++
                    sum[i] = (sum[i] + (c shr 8 and 255)).toShort(); i++
                    sum[i] = (sum[i] + (c and 255)).toShort(); i++
                }
            }
            n++
        }
        count(n)
        // Per-channel curve: removes sky glow and lifts faint stars (asinh stretch)
        val lut = Array(3) { channel ->
            val histogram = IntArray(255 * n + 1)
            for (i in channel until sum.size step 3) histogram[sum[i].toInt()]++
            var seen = 0
            var median = 0
            while (seen < w * h / 2) seen += histogram[median++]
            val black = median * 0.9f / n
            IntArray(histogram.size) { s ->
                val v = s.toFloat() / n
                if (!stretch) (v + 0.5f).toInt() else {
                    val t = max(0f, (v - black) / max(1f, 255f - black))
                    (255 * asinh(10f * t) / asinh(10f)).toInt().coerceIn(0, 255)
                }
            }
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = (y * w + x) * 3
                row[x] = Color.rgb(lut[0][sum[i].toInt()], lut[1][sum[i + 1].toInt()], lut[2][sum[i + 2].toInt()])
            }
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
        return out
    }
}
