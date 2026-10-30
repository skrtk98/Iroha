package io.github.skrtk98.iroha.engine.rerank

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * 変換の上位の文を選び直す小さなモデル (試作)。語の表記の 2-gram と 1-gram をハッシュした特徴に
 * 重みを持ち、変換のコストに足す。重みは平均化パーセプトロンで学習する。
 */
class Reranker(
    private val weights: ShortArray,
    /** 特徴の組。[UNIGRAMS] なら 1-gram も使う。 */
    val features: Int,
    private val scale: Float = 1f,
) {
    init {
        require(weights.size == SIZE)
    }

    /** 語の表記の並び [surfaces] に足すコスト。負なら選ばれやすくなる。 */
    fun cost(surfaces: List<String>): Int {
        var sum = 0
        forEachFeature(surfaces, features) { sum += weights[it] }
        return (sum * SCALE * scale).toInt()
    }

    fun write(out: OutputStream) {
        val data = DataOutputStream(out.buffered())
        data.writeInt(MAGIC)
        data.writeInt(VERSION)
        data.writeInt(features)
        val nonZero = weights.indices.filter { weights[it] != 0.toShort() }
        data.writeInt(nonZero.size)
        for (i in nonZero) {
            data.writeInt(i)
            data.writeShort(weights[i].toInt())
        }
        data.flush()
    }

    companion object {
        private const val MAGIC = 0x4952524B // "IRRK"
        private const val VERSION = 1

        /** 語の 2-gram だけ。 */
        const val BIGRAMS = 2

        /** 語の 2-gram と 1-gram。 */
        const val UNIGRAMS = 1
        const val BITS = 20
        const val SIZE = 1 shl BITS

        /** 重み 1 あたりのコスト。 */
        const val SCALE = 10

        fun read(input: InputStream, scale: Float = 1f): Reranker {
            val data = DataInputStream(input.buffered())
            require(data.readInt() == MAGIC) { "not an iroha reranker" }
            require(data.readInt() == VERSION) { "unsupported reranker version" }
            val features = data.readInt()
            require(features == BIGRAMS || features == UNIGRAMS) { "unknown features $features" }
            val weights = ShortArray(SIZE)
            repeat(data.readInt()) { weights[data.readInt()] = data.readShort() }
            return Reranker(weights, features, scale)
        }

        /** 特徴の番号。文頭・文末を含む語の 2-gram と、[features] が [UNIGRAMS] なら各語の 1-gram。 */
        inline fun forEachFeature(surfaces: List<String>, features: Int, action: (Int) -> Unit) {
            var previous = "\u0002"
            for (surface in surfaces) {
                action(hash(1, previous, surface))
                if (features == UNIGRAMS) action(hash(2, surface, ""))
                previous = surface
            }
            action(hash(1, previous, "\u0003"))
        }

        fun hash(kind: Int, a: String, b: String): Int {
            var h = -0x7ee3623b xor kind
            for (c in a) h = (h xor c.code) * 0x01000193
            h = (h xor 0x1F) * 0x01000193
            for (c in b) h = (h xor c.code) * 0x01000193
            return (h ushr (32 - BITS)) and (SIZE - 1)
        }
    }
}
