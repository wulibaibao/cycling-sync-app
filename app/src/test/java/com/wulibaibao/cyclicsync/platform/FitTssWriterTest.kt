package com.wulibaibao.cyclicsync.platform

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * FitTssWriter 单测：给合成 FIT（小端 + 大端）补 session 的
 * normalized_power(34) / training_stress_score(35) / intensity_factor(36) /
 * threshold_power(45)，并检查幂等（已有 TSS 的 FIT 原样返回）。
 *
 * 合成样本：120 条 record，power 恒 200W，total_timer_time=120s，FTP=230
 *  → NP=200，IF=0.8696（raw 870），TSS=2.52（raw 25）。
 */
class FitTssWriterTest {

    private fun fixture(name: String): ByteArray =
        File("src/test/resources/fit/$name").readBytes()

    /** 极简 FIT 读取：只取 session 的字段号 → 原始无符号值。 */
    private fun sessionRaw(fit: ByteArray): Map<Int, Long> {
        data class FD(val num: Int, val size: Int)
        data class Def(val gmn: Int, val big: Boolean, val fields: List<FD>)
        val defs = HashMap<Int, Def>()
        val out = HashMap<Int, Long>()

        fun u(off: Int, size: Int, big: Boolean): Long {
            var v = 0L
            if (big) for (i in 0 until size) v = (v shl 8) or (fit[off + i].toLong() and 0xFF)
            else for (i in size - 1 downTo 0) v = (v shl 8) or (fit[off + i].toLong() and 0xFF)
            return v
        }

        val hdrSize = fit[0].toInt() and 0xFF
        val dataSize = u(4, 4, false).toInt()
        var off = hdrSize
        val end = hdrSize + dataSize
        while (off < end) {
            val hb = fit[off].toInt() and 0xFF
            when {
                hb and 0x40 != 0 -> {
                    val local = hb and 0x0F
                    val big = (fit[off + 2].toInt() and 0xFF) != 0
                    val gmn = u(off + 3, 2, big).toInt()
                    val nf = fit[off + 5].toInt() and 0xFF
                    var p = off + 6
                    val fs = ArrayList<FD>()
                    repeat(nf) { fs += FD(fit[p].toInt() and 0xFF, fit[p + 1].toInt() and 0xFF); p += 3 }
                    defs[local] = Def(gmn, big, fs)
                    off = p
                }
                hb and 0x80 != 0 -> {
                    val local = (hb shr 5) and 0x03
                    val d = defs[local]!!
                    off += 2
                    if (d.gmn == 18) {
                        var p = off
                        for (f in d.fields) { out[f.num] = u(p, f.size, d.big); p += f.size }
                    }
                    off += d.fields.sumOf { it.size }
                }
                else -> {
                    val local = hb and 0x0F
                    val d = defs[local]!!
                    off += 1
                    if (d.gmn == 18) {
                        var p = off
                        for (f in d.fields) { out[f.num] = u(p, f.size, d.big); p += f.size }
                    }
                    off += d.fields.sumOf { it.size }
                }
            }
        }
        return out
    }

    private fun checkAdded(name: String) {
        val src = fixture(name)
        val out = FitTssWriter.addTss(src, 230.0)
        assertTrue("should grow", out.size > src.size)
        val s = sessionRaw(out)
        assertEquals("normalized_power", 200L, s[34])
        assertEquals("threshold_power", 230L, s[45])
        assertEquals("intensity_factor raw", 870L, s[36])
        assertEquals("training_stress_score raw", 25L, s[35])
        // total_timer_time 等原有字段没被改坏
        assertEquals("total_timer_time", 120000L, s[8])
        assertEquals("avg_power", 200L, s[20])
        // 再跑一遍是幂等的
        assertArrayEquals(out, FitTssWriter.addTss(out, 230.0))
    }

    @Test fun addsFieldsToLittleEndianFit() = checkAdded("synthetic_little.fit")

    @Test fun addsFieldsToBigEndianFit() = checkAdded("synthetic_big.fit")

    @Test fun leavesFitWithTssUnchanged() {
        for (n in listOf("synthetic_little_with_tss.fit", "synthetic_big_with_tss.fit")) {
            val src = fixture(n)
            assertArrayEquals(n, src, FitTssWriter.addTss(src, 230.0))
        }
    }

    @Test fun normalizedPowerOfConstantIsConstant() {
        val pw = List(120) { 200.0 }
        assertEquals(200.0, FitTssWriter.normalizedPower(pw), 1e-9)
        assertEquals(0.0, FitTssWriter.normalizedPower(List(10) { 100.0 }), 1e-9)
    }
}
