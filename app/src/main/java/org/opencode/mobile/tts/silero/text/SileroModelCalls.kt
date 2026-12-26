/*
 * Ported from ruvoice-tts (https://github.com/kost-t-human/ruvoice-tts).
 * Copyright (c) kost-t-human. Licensed under CC BY-NC-SA 4.0.
 * Unmodified logic of SileroModels.accentor/homo/accentorOut; split into its own
 * class so modules are passed in (loaded from app storage by SileroTextRuntime).
 */
package org.opencode.mobile.tts.silero.text

import org.pytorch.IValue
import org.pytorch.Module
import org.pytorch.Tensor
import kotlin.math.exp

/** Нейросетевые вызовы текстового движка: акцентор (ударения и «ё») и BERT-омографы. */
class SileroModelCalls(
    private val data: SileroData,
    private val accentorModule: Module,
    private val homoModule: Module,
) : StressModels {
    @Synchronized
    override fun accentor(words: List<String>): Pair<Array<FloatArray>, Array<FloatArray>> =
        accentorOut(accentorModule.forward(IValue.listFrom(*words.map { IValue.from(it) }.toTypedArray())))

    @Synchronized
    override fun homo(
        ids: List<LongArray>,
        starts: LongArray,
        ends: LongArray,
    ): FloatArray {
        if (ids.isEmpty()) return FloatArray(0)
        val b = ids.size
        val len = ids.maxOf { it.size }
        val flat = LongArray(b * len) { data.bertPad.toLong() }
        for ((i, row) in ids.withIndex()) row.copyInto(flat, i * len)
        val logits = homoModule.forward(
            IValue.from(Tensor.fromBlob(flat, longArrayOf(b.toLong(), len.toLong()))),
            IValue.from(Tensor.fromBlob(starts, longArrayOf(b.toLong()))),
            IValue.from(Tensor.fromBlob(ends, longArrayOf(b.toLong()))),
        ).toTensor().dataAsFloatArray
        return FloatArray(b) { (1.0 / (1.0 + exp(-logits[it].toDouble()))).toFloat() }
    }

    companion object {
        private fun softmaxRows(t: Tensor): Array<FloatArray> {
            val rows = t.shape()[0].toInt()
            val cols = t.shape()[1].toInt()
            val d = t.dataAsFloatArray
            return Array(rows) { r ->
                val row = FloatArray(cols) { d[r * cols + it] }
                val max = row.max()
                val e = row.map { exp((it - max).toDouble()) }
                val s = e.sum()
                FloatArray(cols) { (e[it] / s).toFloat() }
            }
        }

        /** Выход акцентора: (ударение, «ё») по словам; кортеж с None вторым — «ё» пустые. */
        fun accentorOut(out: IValue): Pair<Array<FloatArray>, Array<FloatArray>> {
            val parts = if (out.isTuple) out.toTuple() else arrayOf(out)
            val stress = softmaxRows(parts[0].toTensor())
            val yo = parts.getOrNull(1)?.takeIf { it.isTensor }?.let { softmaxRows(it.toTensor()) }
                ?: Array(stress.size) { FloatArray(0) }
            return stress to yo
        }
    }
}
