package io.github.skrtk98.iroha.engine

import io.github.skrtk98.iroha.engine.dict.SystemDictionary
import io.github.skrtk98.iroha.engine.lm.LanguageModel
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/** engine:test が渡す実辞書を一度だけ mmap する。無ければ null。 */
object TestDictionary {
    val instance: SystemDictionary? by lazy {
        val path = System.getProperty("iroha.dictionary") ?: return@lazy null
        if (!File(path).exists()) return@lazy null
        RandomAccessFile(path, "r").use { file ->
            SystemDictionary(file.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length()))
        }
    }

    /** -Diroha.reranker で渡した並べ替えモデル (試作)。無ければ null。 */
    val reranker: io.github.skrtk98.iroha.engine.rerank.Reranker? by lazy {
        val path = System.getProperty("iroha.reranker") ?: return@lazy null
        File(path).inputStream().use {
            io.github.skrtk98.iroha.engine.rerank.Reranker.read(it, System.getProperty("iroha.rerankerScale")?.toFloatOrNull() ?: 1f)
        }
    }

    /** -Diroha.rerankBeam で渡した、選び直す上位の文の数。 */
    val rerankBeam: Int get() = System.getProperty("iroha.rerankBeam")?.toIntOrNull() ?: 3

    /** engine:test が渡す言語モデル。無ければ null。 */
    val languageModel: LanguageModel? by lazy {
        val path = System.getProperty("iroha.languageModel") ?: return@lazy null
        if (!File(path).exists()) return@lazy null
        RandomAccessFile(path, "r").use { file ->
            LanguageModel(file.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length()))
        }
    }
}
