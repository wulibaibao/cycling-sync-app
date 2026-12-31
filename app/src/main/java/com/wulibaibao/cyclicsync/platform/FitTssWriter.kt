package com.wulibaibao.cyclicsync.platform

import java.io.ByteArrayOutputStream
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 给 FIT 的 session 消息补上功率分析字段（NP / IF / TSS / FTP）。
 *
 * 为什么需要：IGPSPORT **不会**自己从 record 算 TSS / NP / IF —— 它直接读 FIT
 * session 里的 `normalized_power`(fdn 34) / `training_stress_score`(35) /
 * `intensity_factor`(36) / `threshold_power`(45)。顽鹿 / 迈金云端下载的 FIT
 * **没有**这几个字段（app 里的 TSS 是云端自己算的 load_tss），所以顽鹿 →
 * IGPSPORT 传上去后 TSS 是空的（行者同样读 FIT 字段）。
 *
 * 做法：字节级重打包 —— 扫描一遍 definition / data message，
 *  - 读 record 的 power 序列算 NP（30 个样本滚动平均 → 四次方均值 → 开四次方）
 *  - 读 session 的 total_timer_time 算 TSS
 *  - 把 session 的 definition 消息加上缺的 4 个字段，session 的 data 消息补上值
 *  - 重新计算 header data_size / header CRC / 文件尾 CRC
 * 大小端按 definition 的 architecture 字节判断（顽鹿小端、IGPSPORT 大端）。
 *
 * 幂等：session 里已有 normalized_power 或 training_stress_score 时原样返回。
 */
object FitTssWriter {

    /** 用户的 FTP（瓦）。IGPSPORT / 顽鹿 账号里设的是 230。 */
    const val DEFAULT_FTP = 230.0

    private const val HEADER_SIZE = 14
    private const val GMN_SESSION = 18
    private const val GMN_RECORD = 20

    private const val FDN_RECORD_TIMESTAMP = 253
    private const val FDN_RECORD_POWER = 7
    private const val FDN_SESSION_TOTAL_TIMER_TIME = 8

    private const val FDN_NORMALIZED_POWER = 34
    private const val FDN_TRAINING_STRESS_SCORE = 35
    private const val FDN_INTENSITY_FACTOR = 36
    private const val FDN_THRESHOLD_POWER = 45

    private const val BT_UINT16 = 0x84

    private class FieldDef(val num: Int, val size: Int, val baseType: Int)

    private class Def(
        val id: Int,
        val gmn: Int,
        val bigEndian: Boolean,
        val fields: List<FieldDef>,
        val devBytes: Int,
    )

    private class Chunk(
        val start: Int,
        val end: Int,
        val local: Int,
        val isDef: Boolean,
        val def: Def,
    )

    /**
     * 返回带 TSS 字段的 FIT；文件无效 / 没有 session / 已有 TSS / 没有功率 → 原样返回。
     */
    fun addTss(fit: ByteArray, ftp: Double = DEFAULT_FTP): ByteArray {
        if (ftp <= 0.0) return fit
        if (fit.size < 16) return fit
        val headerSize = fit[0].toInt() and 0xFF
        if (headerSize < 12 || headerSize > fit.size) return fit
        if (fit[8] != '.'.code.toByte() || fit[9] != 'F'.code.toByte() ||
            fit[10] != 'I'.code.toByte() || fit[11] != 'T'.code.toByte()
        ) return fit
        val dataSize = readUInt(fit, 4, 4, bigEndian = false).toInt()
        val dataStart = headerSize
        val dataEnd = dataStart + dataSize
        if (dataEnd + 2 > fit.size) return fit

        val defs = HashMap<Int, Def>()
        val chunks = ArrayList<Chunk>()
        val powers = ArrayList<Double>()
        var timerSeconds = 0.0

        var defSeq = 0
        var off = dataStart
        while (off < dataEnd) {
            val start = off
            val hb = fit[off].toInt() and 0xFF
            when {
                hb and 0x80 != 0 -> {
                    // compressed timestamp header（2 字节头）
                    val local = (hb shr 5) and 0x03
                    val def = defs[local] ?: return fit
                    val valueOff = off + 2
                    val len = def.fields.sumOf { it.size } + def.devBytes
                    if (valueOff + len > dataEnd) return fit
                    collect(def, fit, valueOff, powers) { timerSeconds = it }
                    off = valueOff + len
                    chunks += Chunk(start, off, local, false, def)
                }
                hb and 0x40 != 0 -> {
                    // definition message
                    val local = hb and 0x0F
                    val isDev = hb and 0x20 != 0
                    if (off + 6 > dataEnd) return fit
                    val bigEndian = (fit[off + 2].toInt() and 0xFF) != 0
                    val gmn = if (bigEndian) {
                        ((fit[off + 3].toInt() and 0xFF) shl 8) or (fit[off + 4].toInt() and 0xFF)
                    } else {
                        ((fit[off + 4].toInt() and 0xFF) shl 8) or (fit[off + 3].toInt() and 0xFF)
                    }
                    val numFields = fit[off + 5].toInt() and 0xFF
                    var p = off + 6
                    if (p + numFields * 3 > dataEnd) return fit
                    val fields = ArrayList<FieldDef>(numFields)
                    repeat(numFields) {
                        fields += FieldDef(
                            fit[p].toInt() and 0xFF,
                            fit[p + 1].toInt() and 0xFF,
                            fit[p + 2].toInt() and 0xFF,
                        )
                        p += 3
                    }
                    var devBytes = 0
                    if (isDev) {
                        if (p >= dataEnd) return fit
                        val numDev = fit[p].toInt() and 0xFF
                        p += 1
                        if (p + numDev * 3 > dataEnd) return fit
                        repeat(numDev) {
                            devBytes += fit[p + 1].toInt() and 0xFF
                            p += 3
                        }
                    }
                    val nd = Def(defSeq++, gmn, bigEndian, fields, devBytes)
                    defs[local] = nd
                    off = p
                    chunks += Chunk(start, off, local, true, nd)
                }
                else -> {
                    // data message
                    val local = hb and 0x0F
                    val def = defs[local] ?: return fit
                    val valueOff = off + 1
                    val len = def.fields.sumOf { it.size } + def.devBytes
                    if (valueOff + len > dataEnd) return fit
                    collect(def, fit, valueOff, powers) { timerSeconds = it }
                    off = valueOff + len
                    chunks += Chunk(start, off, local, false, def)
                }
            }
        }

        // 已有 TSS 字段 → 不动
        // 注意：同一个 local type 会被反复重定义（顽鹿 FIT 全程复用 local 0），
        // 所以必须按「定义对象」而不是 local 号来认 session。
        val sessionDefs = chunks.filter { it.isDef && it.def.gmn == GMN_SESSION }.map { it.def }
        if (sessionDefs.isEmpty()) return fit
        if (sessionDefs.any { d ->
                d.fields.any { it.num == FDN_NORMALIZED_POWER } ||
                    d.fields.any { it.num == FDN_TRAINING_STRESS_SCORE }
            }
        ) return fit

        if (powers.size < 30) return fit
        val np = normalizedPower(powers)
        if (np <= 0.0) return fit
        val intensity = np / ftp
        val duration = if (timerSeconds > 0.0) timerSeconds else powers.size.toDouble()
        val tss = duration * np * intensity / (ftp * 3600.0) * 100.0

        val npRaw = np.roundToInt().coerceIn(0, 65535)
        val tssRaw = (tss * 10.0).roundToInt().coerceIn(0, 65535)
        val ifRaw = (intensity * 1000.0).roundToInt().coerceIn(0, 65535)
        val ftpRaw = ftp.roundToInt().coerceIn(1, 65535)

        // 每个 session 定义需要补的字段（按 definition 的 id 记）
        val augment = HashMap<Int, List<FieldDef>>()
        for (def in sessionDefs) {
            val missing = listOf(
                FDN_NORMALIZED_POWER,
                FDN_TRAINING_STRESS_SCORE,
                FDN_INTENSITY_FACTOR,
                FDN_THRESHOLD_POWER,
            ).filter { n -> def.fields.none { it.num == n } }
                .map { FieldDef(it, 2, BT_UINT16) }
            if (missing.isNotEmpty()) augment[def.id] = missing
        }
        if (augment.isEmpty()) return fit

        val dataOut = ByteArrayOutputStream(fit.size + 128)
        for (c in chunks) {
            val extra = augment[c.def.id]
            when {
                c.isDef && extra != null -> {
                    val oldNumFields = fit[c.start + 5].toInt() and 0xFF
                    // local/reserved/arch/gmn(2) —— 前 5 字节原样
                    dataOut.write(fit, c.start, 5)
                    dataOut.write((oldNumFields + extra.size) and 0xFF)
                    // 旧字段定义
                    dataOut.write(fit, c.start + 6, oldNumFields * 3)
                    // 新字段定义
                    for (f in extra) {
                        dataOut.write(f.num)
                        dataOut.write(f.size)
                        dataOut.write(f.baseType)
                    }
                    // developer 字段定义段（如果有）
                    val restStart = c.start + 6 + oldNumFields * 3
                    if (restStart < c.end) dataOut.write(fit, restStart, c.end - restStart)
                }
                !c.isDef && extra != null -> {
                    val def = c.def
                    val hdrLen = if ((fit[c.start].toInt() and 0x80) != 0) 2 else 1
                    val fieldBytes = def.fields.sumOf { it.size }
                    val insertAt = c.start + hdrLen + fieldBytes
                    // 头 + 原有字段值
                    dataOut.write(fit, c.start, insertAt - c.start)
                    for (f in extra) {
                        val v = when (f.num) {
                            FDN_NORMALIZED_POWER -> npRaw
                            FDN_TRAINING_STRESS_SCORE -> tssRaw
                            FDN_INTENSITY_FACTOR -> ifRaw
                            FDN_THRESHOLD_POWER -> ftpRaw
                            else -> 0
                        }
                        writeUInt16(dataOut, v, def.bigEndian)
                    }
                    // developer 字段值（如果有，排在普通字段之后）
                    if (insertAt < c.end) dataOut.write(fit, insertAt, c.end - insertAt)
                }
                else -> dataOut.write(fit, c.start, c.end - c.start)
            }
        }

        val dataBytes = dataOut.toByteArray()
        val hdr = fit.copyOfRange(0, headerSize)
        val newDataSize = dataBytes.size
        hdr[4] = (newDataSize and 0xFF).toByte()
        hdr[5] = ((newDataSize shr 8) and 0xFF).toByte()
        hdr[6] = ((newDataSize shr 16) and 0xFF).toByte()
        hdr[7] = ((newDataSize shr 24) and 0xFF).toByte()
        if (headerSize >= HEADER_SIZE) {
            val hcrc = FitCoordRewriter.fitCrc(hdr, headerSize - 2)
            hdr[headerSize - 2] = (hcrc and 0xFF).toByte()
            hdr[headerSize - 1] = ((hcrc shr 8) and 0xFF).toByte()
        }

        val out = ByteArrayOutputStream(hdr.size + dataBytes.size + 2)
        out.write(hdr)
        out.write(dataBytes)
        val body = out.toByteArray()
        val finalBytes = body.copyOf(body.size + 2)
        val crc = FitCoordRewriter.fitCrc(finalBytes, finalBytes.size - 2)
        finalBytes[finalBytes.size - 2] = (crc and 0xFF).toByte()
        finalBytes[finalBytes.size - 1] = ((crc shr 8) and 0xFF).toByte()
        return finalBytes
    }

    private fun collect(
        def: Def,
        data: ByteArray,
        valueOff: Int,
        powers: MutableList<Double>,
        onTimer: (Double) -> Unit,
    ) {
        when (def.gmn) {
            GMN_RECORD -> {
                var p = valueOff
                var power = -1
                for (f in def.fields) {
                    if (f.num == FDN_RECORD_POWER) {
                        val raw = readUInt(data, p, f.size, def.bigEndian).toInt()
                        power = if (raw == 0xFFFF) 0 else raw
                    }
                    p += f.size
                }
                if (power >= 0) powers += power.toDouble()
            }
            GMN_SESSION -> {
                var p = valueOff
                for (f in def.fields) {
                    if (f.num == FDN_SESSION_TOTAL_TIMER_TIME) {
                        val raw = readUInt(data, p, f.size, def.bigEndian)
                        onTimer(raw / 1000.0)
                    }
                    p += f.size
                }
            }
        }
    }

    /** 30 个样本滚动平均 → 四次方均值 → 开四次方。 */
    internal fun normalizedPower(pw: List<Double>): Double {
        val n = pw.size
        if (n < 30) return 0.0
        val w = 30
        var s = 0.0
        for (i in 0 until w) s += pw[i]
        var sum4 = (s / w).pow(4)
        for (i in w until n) {
            s += pw[i] - pw[i - w]
            sum4 += (s / w).pow(4)
        }
        return (sum4 / (n - w + 1)).pow(0.25)
    }

    private fun readUInt(data: ByteArray, off: Int, size: Int, bigEndian: Boolean): Long {
        var v = 0L
        if (bigEndian) {
            for (i in 0 until size) v = (v shl 8) or (data[off + i].toLong() and 0xFF)
        } else {
            for (i in size - 1 downTo 0) v = (v shl 8) or (data[off + i].toLong() and 0xFF)
        }
        return v
    }

    private fun writeUInt16(out: ByteArrayOutputStream, value: Int, bigEndian: Boolean) {
        if (bigEndian) {
            out.write((value shr 8) and 0xFF)
            out.write(value and 0xFF)
        } else {
            out.write(value and 0xFF)
            out.write((value shr 8) and 0xFF)
        }
    }
}
