package io.github.skrtk98.iroha.engine.tools

import io.github.skrtk98.iroha.engine.conv.Converter
import io.github.skrtk98.iroha.engine.dict.MozcImporter
import io.github.skrtk98.iroha.engine.dict.SystemDictionary
import io.github.skrtk98.iroha.engine.lm.LanguageModel
import io.github.skrtk98.iroha.engine.rerank.Reranker
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * 読み付きの句 (AnnotateReadings の出力) から並べ替えモデルを学習するコマンド (試作)。
 * 句ごとに変換の上位 [N_BEST] 文を出し、正解の表記が入っていれば、正解より安い文が無くなるよう重みを動かす。
 *
 * 評価を学習から切り離すため、
 * - 同じ句は 1 つにまとめ、表記のハッシュで 1/20 を検証に回す (同じ句が学習と検証の両方に入らない)。
 * - mozc の評価データ (品質回帰テストと evaluation.tsv) の読みと一致する句、
 *   または 6 文字以上のその読みを含む句は学習にも検証にも使わない。
 * - 効きの倍率は検証の句だけで選ぶ。
 *
 * 使い方: TrainReranker <iroha.dic> <iroha.lm> <読み付きの句> <出力ファイル> <周回数> <特徴の組> <mozc キャッシュディレクトリ>
 */
fun main(args: Array<String>) {
    if (args.size != 7) {
        System.err.println("usage: TrainReranker <dictionary> <language-model> <readings> <output> <epochs> <features> <mozc-cache-dir>")
        exitProcess(2)
    }
    val features = args[5].toInt()
    val dictionary = SystemDictionary(map(File(args[0])))
    val converter = Converter(dictionary, languageModel = LanguageModel(map(File(args[1]))))
    val mozc = File(args[6], MozcImporter.MOZC_COMMIT)
    val excluded = listOf("test/quality_regression_test/oss.tsv", "test/quality_regression_test/regression.tsv", "dictionary_oss/evaluation.tsv")
        .flatMap { path -> File(mozc, path).readLines().filter { !it.startsWith("#") }.mapNotNull { it.split('\t').getOrNull(1) } }
        .toHashSet()
    val longExcluded = excluded.filter { it.length >= 6 }
    val pairs = File(args[2]).readLines().asSequence()
        .map { it.split('\t') }
        .filter { it.size == 2 && it[0].length <= MAX_READING }
        .map { it[0] to it[1] }
        .distinct()
        .filter { (reading, _) -> reading !in excluded && longExcluded.none { reading.contains(it) } }
        .toList()
    val (test, train) = pairs.partition { (_, surface) -> Math.floorMod(surface.hashCode(), 20) == 0 }
    println("clauses: ${pairs.size} distinct after exclusion, train ${train.size}, held-out ${test.size}")

    // 文ごとの上位の文は重みによらないので、一度だけ求めておく
    fun prepare(list: List<Pair<String, String>>): List<Example> {
        val done = AtomicInteger()
        return list.parallelStream().map { (reading, surface) ->
            val sentences = converter.nBest(reading, N_BEST)
            if (done.incrementAndGet() % 50000 == 0) println("prepared ${done.get()} / ${list.size}")
            Example(
                sentences.map { s -> s.words.map { it.surface } },
                sentences.map { it.cost }.toIntArray(),
                sentences.indexOfFirst { s -> s.words.joinToString("") { it.surface } == surface },
            )
        }.toList()
    }
    val trainExamples = prepare(train)
    val testExamples = prepare(test)
    println("train: gold in n-best ${trainExamples.count { it.gold >= 0 }}, top correct ${trainExamples.count { it.gold == 0 }}")

    // 平均化パーセプトロン。重みはコスト / SCALE の単位で持つ
    val weights = IntArray(Reranker.SIZE)
    val totals = LongArray(Reranker.SIZE)
    val stamps = IntArray(Reranker.SIZE)
    var step = 0
    fun update(feature: Int, delta: Int) {
        totals[feature] += weights[feature].toLong() * (step - stamps[feature])
        stamps[feature] = step
        weights[feature] += delta
    }
    val learnable = trainExamples.filter { it.gold >= 0 && it.surfaces.size > 1 }
    repeat(args[4].toInt()) { epoch ->
        var errors = 0
        for (example in learnable.shuffled(kotlin.random.Random(epoch))) {
            step++
            val best = example.best { surfaces ->
                var sum = 0
                Reranker.forEachFeature(surfaces, features) { sum += weights[it] }
                sum * Reranker.SCALE
            }
            if (best == example.gold) continue
            errors++
            Reranker.forEachFeature(example.surfaces[example.gold], features) { update(it, -STEP) }
            Reranker.forEachFeature(example.surfaces[best], features) { update(it, STEP) }
        }
        println("epoch $epoch: errors $errors / ${learnable.size}")
    }
    val averaged = ShortArray(Reranker.SIZE) { i ->
        val total = totals[i] + weights[i].toLong() * (step - stamps[i])
        Math.round(total.toDouble() / step).coerceIn(Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong()).toShort()
    }
    val model = Reranker(averaged, features)
    File(args[3]).outputStream().use(model::write)
    println("wrote ${File(args[3]).length()} bytes, ${averaged.count { it != 0.toShort() }} non-zero weights")

    println("held-out: gold in n-best ${testExamples.count { it.gold >= 0 }} / ${testExamples.size}")
    for (beam in listOf(3, N_BEST)) {
        val candidates = testExamples.map { it.take(beam) }
        val line = SCALES.joinToString(" ") { scale ->
            val scaled = Reranker(averaged, features, scale)
            "$scale:${candidates.count { it.gold >= 0 && it.best(scaled::cost) == it.gold }}"
        }
        println("held-out top correct, beam $beam: none:${testExamples.count { it.gold == 0 }} $line")
    }
}

private class Example(val surfaces: List<List<String>>, val costs: IntArray, val gold: Int) {
    fun take(n: Int) = Example(surfaces.take(n), costs.copyOf(minOf(n, costs.size)), if (gold < n) gold else -1)

    fun best(extra: (List<String>) -> Int): Int {
        var best = 0
        var bestCost = Long.MAX_VALUE
        for (i in surfaces.indices) {
            val c = costs[i].toLong() + extra(surfaces[i])
            if (c < bestCost) {
                bestCost = c
                best = i
            }
        }
        return best
    }
}

private fun map(file: File) = RandomAccessFile(file, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }

private const val N_BEST = 10
private const val MAX_READING = 40
private val SCALES = listOf(0.2f, 0.3f, 0.4f, 0.5f, 0.7f, 1f)

/** 1 回の更新で動かす重み。 */
private const val STEP = 10
