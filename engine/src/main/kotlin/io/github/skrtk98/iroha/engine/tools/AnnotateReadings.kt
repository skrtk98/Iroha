package io.github.skrtk98.iroha.engine.tools

import io.github.skrtk98.iroha.engine.dict.MozcImporter
import io.github.skrtk98.iroha.engine.dict.WordEntry
import java.io.File
import kotlin.system.exitProcess

/**
 * コーパスの文に読みを付けるコマンド。並べ替えモデルの学習データを作るのに使う。
 * 文を句読点などで句に切り、mozc の辞書の語の並びのうち、語と連接のコストが最小のものの読みを付ける。
 * 辞書の語で表せない文字 (数字、英字、辞書に無いカタカナ語など) を含む句は捨てる。
 *
 * 使い方: AnnotateReadings <mozc キャッシュディレクトリ> <自立語の最大コスト> <出力ファイル> <コーパス>...
 * 出力は 1 行 1 句の「読み<TAB>表記」。
 */
fun main(args: Array<String>) {
    if (args.size < 4) {
        System.err.println("usage: AnnotateReadings <mozc-cache-dir> <max-content-cost> <output> <corpus>...")
        exitProcess(2)
    }
    val importer = MozcImporter(File(args[0], MozcImporter.MOZC_COMMIT))
    val annotator = ReadingAnnotator(importer.readEntries(args[1].toInt()), importer.readMatrix())
    var kept = 0
    var dropped = 0
    File(args[2]).bufferedWriter().use { out ->
        for (path in args.drop(3)) {
            File(path).useLines { lines ->
                for (line in lines) {
                    for (clause in ReadingAnnotator.clauses(line.substringAfterLast('\t'))) {
                        val reading = annotator.reading(clause)
                        if (reading == null) {
                            dropped++
                        } else {
                            out.append(reading).append('\t').append(clause).append('\n')
                            kept++
                        }
                    }
                }
            }
        }
    }
    println("kept $kept clauses, dropped $dropped")
}

internal class ReadingAnnotator(entries: List<WordEntry>, matrix: Pair<IntArray, Int>) {
    private val bySurface: Map<String, List<WordEntry>> = entries.groupBy { it.surface }
    private val maxSurface = minOf(bySurface.keys.maxOf { it.length }, MAX_SURFACE)
    private val connection = matrix.first
    private val dim = matrix.second

    private fun connection(rid: Int, lid: Int) = connection[rid * dim + lid]

    /** [surface] を辞書の語の並びで表したときの、コスト最小の読み。表せなければ null。 */
    fun reading(surface: String): String? {
        // best[pos] は、pos まで読んだときの直前の語の rid ごとの最小コストと、その経路
        val best = Array(surface.length + 1) { HashMap<Int, Pair<Int, Back?>>() }
        best[0][0] = 0 to null
        for (pos in 0 until surface.length) {
            if (best[pos].isEmpty()) continue
            for (length in 1..minOf(maxSurface, surface.length - pos)) {
                val words = bySurface[surface.substring(pos, pos + length)] ?: continue
                for (word in words) {
                    var cost = Int.MAX_VALUE
                    var from: Pair<Int, Back?>? = null
                    for ((rid, entry) in best[pos]) {
                        val c = entry.first + connection(rid, word.lid) + word.cost
                        if (c < cost) {
                            cost = c
                            from = entry
                        }
                    }
                    val next = best[pos + length]
                    val old = next[word.rid]
                    if (old == null || cost < old.first) next[word.rid] = cost to Back(word, from!!.second)
                }
            }
        }
        val end = best[surface.length].minByOrNull { (rid, entry) -> entry.first + connection(rid, 0) } ?: return null
        val words = ArrayList<WordEntry>()
        var back = end.value.second
        while (back != null) {
            words.add(back.word)
            back = back.prev
        }
        return words.asReversed().joinToString("") { it.reading }
    }

    private class Back(val word: WordEntry, val prev: Back?)

    companion object {
        private const val MAX_SURFACE = 16
        private val SEPARATORS = Regex("[、。！？!?「」『』（）()・…\\s,.，．：:；;〜～\"'“”‘’【】\\[\\]]+")
        private val ALLOWED = Regex("[\\u3041-\\u3096\\u30A1-\\u30FA\\u30FC\\u4E00-\\u9FFF々〆ヶ]+")

        /** 句読点などで切った句のうち、かなと漢字だけでできた 2〜32 文字のもの。 */
        fun clauses(sentence: String): List<String> =
            sentence.split(SEPARATORS).filter { it.length in 2..32 && ALLOWED.matches(it) }
    }
}
