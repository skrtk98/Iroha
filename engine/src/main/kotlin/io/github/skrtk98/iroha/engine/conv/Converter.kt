package io.github.skrtk98.iroha.engine.conv

import io.github.skrtk98.iroha.engine.dict.ExtraKind
import io.github.skrtk98.iroha.engine.dict.PosClass
import io.github.skrtk98.iroha.engine.dict.SystemDictionary
import io.github.skrtk98.iroha.engine.dict.WordEntry
import io.github.skrtk98.iroha.engine.lm.LanguageModel
import io.github.skrtk98.iroha.engine.text.Kana
import java.util.PriorityQueue

/**
 * mozc と同じくラティスを作り、単語コストと連接コストの和が最小の経路をビタビで求める。
 * 状態を持たないので複数スレッドから呼んでよい。
 */
class Converter(
    private val dictionary: SystemDictionary,
    private val sources: List<WordSource> = emptyList(),
    /** 絵文字を候補に出してよいか。端末のフォントで表示できない絵文字を除くのに使う。 */
    private val isDisplayable: (String) -> Boolean = { true },
    /** 表記の文字の並びの自然さ。あれば辞書のコストに足して、文として自然な並びを選ぶ。 */
    private val languageModel: LanguageModel? = null,
    /** 言語モデルの -ln 確率を辞書のコストに直す倍率。 */
    private val languageModelWeight: Float = LANGUAGE_MODEL_WEIGHT,
) {
    init {
        // 言語モデルのコストが 0 以上であることを前提に、負けの決まった経路を打ち切る
        require(languageModelWeight >= 0f && languageModelWeight.isFinite()) { "invalid language model weight $languageModelWeight" }
    }

    private class Node(
        val start: Int,
        val end: Int,
        val word: WordEntry,
    ) {
        /** 言語モデルで、語の 3 文字目以降に掛かるコスト。前の語によらないので一度だけ求める。NaN は未計算。 */
        var innerSequenceCost = Float.NaN
    }

    /**
     * 1 回の変換の間だけ、言語モデルの 3-gram のコストを覚えておく。同じ並びを何度も引くため。
     * 語の境目をまたぐのは先頭の 2 文字だけなので、辺ごとにはその 2 文字分だけ求める。
     */
    private inner class SequenceScorer(private val model: LanguageModel) {
        // 開番地法の表。キーは 3 文字を詰めた値 (0 は空き)、値はコスト
        private var keys = LongArray(1024)
        private var values = FloatArray(1024)
        private var size = 0

        private fun cost(a: Char, b: Char, c: Char): Float {
            val key = (a.code.toLong() shl 32) or (b.code.toLong() shl 16) or c.code.toLong() or (1L shl 48)
            var i = slot(key, keys.size)
            while (true) {
                val k = keys[i]
                if (k == key) return values[i]
                if (k == 0L) break
                i = (i + 1) and (keys.size - 1)
            }
            val value = model.cost(a, b, c)
            if ((size + 1) * 2 > keys.size) grow()
            insert(key, value)
            return value
        }

        private fun slot(key: Long, capacity: Int): Int = ((key * -0x61c8864680b583ebL) ushr 40).toInt() and (capacity - 1)

        private fun insert(key: Long, value: Float) {
            var i = slot(key, keys.size)
            while (keys[i] != 0L) i = (i + 1) and (keys.size - 1)
            keys[i] = key
            values[i] = value
            size++
        }

        private fun grow() {
            val oldKeys = keys
            val oldValues = values
            keys = LongArray(oldKeys.size * 2)
            values = FloatArray(oldKeys.size * 2)
            size = 0
            for (i in oldKeys.indices) if (oldKeys[i] != 0L) insert(oldKeys[i], oldValues[i])
        }

        /**
         * [previous] の後に [node] を置くコスト。[previous] が 1 文字のときに要るその前の文字は分からないので、文頭として近似する。
         * 前の語が無ければ [before] (前の文節の表記など。空なら文頭) を文脈にする。
         */
        fun cost(previous: Node?, node: Node, before: String = ""): Int {
            if (previous == null) return cost(before.getOrNull(before.length - 2), before.lastOrNull(), node)
            val surface = previous.word.surface
            return cost(surface.getOrNull(surface.length - 2), surface.lastOrNull(), node)
        }

        /** 直前の 2 文字が [first] [second] (null は文頭) のときに [node] を置くコスト。 */
        fun cost(first: Char?, second: Char?, node: Node): Int {
            val text = node.word.surface
            if (text.isEmpty()) return 0
            val a = first?.let(LanguageModel::normalize) ?: LanguageModel.BOS
            val b = second?.let(LanguageModel::normalize) ?: LanguageModel.BOS
            val c0 = LanguageModel.normalize(text[0])
            var sum = cost(a, b, c0)
            if (text.length >= 2) sum += cost(b, c0, LanguageModel.normalize(text[1]))
            if (node.innerSequenceCost.isNaN()) {
                var inner = 0f
                for (i in 2 until text.length) {
                    inner += cost(LanguageModel.normalize(text[i - 2]), LanguageModel.normalize(text[i - 1]), LanguageModel.normalize(text[i]))
                }
                node.innerSequenceCost = inner
            }
            return ((sum + node.innerSequenceCost) * languageModelWeight).toInt()
        }
    }

    /**
     * 言語モデルの文脈にする、[text] の最後の文の部分。言語モデルは 1 文ずつ学んでいるので、文の終わりより前は文脈にならない
     * (文の終わりで終わっていれば文頭として扱う)。
     */
    private fun sentenceContext(text: String): String = text.substring(text.indexOfLast { it in SENTENCE_ENDS } + 1)

    private fun sequenceScorer(): SequenceScorer? = languageModel?.let { SequenceScorer(it) }

    /**
     * [reading] 全体を変換して文節に分ける。各文節の候補は先頭の 1 件だけを持つ。
     * 候補一覧は [candidates] で別に求める。[leftContext] は確定済みの左の文で、言語モデルの文脈に使う。
     */
    fun convert(reading: String, leftRid: Int = BOS_EOS, leftContext: String = ""): List<Segment> {
        if (reading.isEmpty()) return emptyList()
        val path = bestPath(reading, 0, reading.length, leftRid, BOS_EOS, sentenceContext(leftContext))
        return joinSpecialWord(reading, applyCollocations(reading, splitSegments(reading, path), leftRid).map(::preferKanjiNumber))
    }

    /**
     * 英字の固有名詞 ([ExtraKind.Special]) が読み全体に一致するのに文節が分かれたら、1 つの文節にまとめる。
     * 候補は文節ごとに求めるので、分かれたままでは読み全体の語を選べない (たいぷ｜すくりぷと → TypeScript)。
     * 文節の先頭の候補がどれもカタカナか英数字のときだけまとめる。漢字やひらがなに分かれたなら日本語として打った見込みが高く、
     * まとめると文節ごとに選べなくなる (せんとり → 千｜鳥 を Sentry のためにまとめると「栓取り」を選べない)。
     * まとめなくても、予測の候補には英字の語が出る。
     */
    private fun joinSpecialWord(reading: String, segments: List<Segment>): List<Segment> {
        if (segments.size < 2) return segments
        if (dictionary.extras(ExtraKind.Special, reading).none { word -> word.surface.any(Char::isLetterOrDigit) }) return segments
        val tops = segments.map { it.candidates.first() }
        if (!tops.all { top -> top.surface.all(::isLoanwordChar) }) return segments
        val joined = Candidate(tops.joinToString("") { it.surface }, reading, tops.sumOf { it.cost }, tops.first().lid, tops.last().rid)
        return listOf(Segment(reading, listOf(joined)))
    }

    private fun isLoanwordChar(c: Char) = c in 'ァ'..'ヺ' || c == 'ー' || c.isLetterOrDigit() && c.code < 0x80

    /**
     * mozc と同じく、かなで打った数は漢数字を先に出す (いちおく → 一億、にせんえんさつ → 二千円札)。
     * 辞書では「いち」の「1」のほうが「一」より安いので、そのままでは算用数字が先になる。算用数字は候補に残る。
     */
    private fun preferKanjiNumber(segment: Segment): Segment {
        val top = segment.candidates.first()
        if (dictionary.posClass(top.lid) != PosClass.Number || segment.reading.any { it.isDigit() }) return segment
        val kanji = NumberVariants.toKanjiNumbers(top.surface) ?: return segment
        return Segment(segment.reading, listOf(top.copy(surface = kanji)) + segment.candidates.drop(1))
    }

    /**
     * 文節 [start]..[end] の候補を良い順に返す。[leftRid] は前の文節の右端品詞、
     * [rightLid] は次の文節の左端品詞（末尾なら文末）。[leftSurface] は左の確定済みの文や前の文節の表記で、言語モデルの文脈に使う
     * ([convert] の leftContext と同じく、文の終わりより後だけを使う)。
     */
    fun candidates(
        reading: String,
        start: Int,
        end: Int,
        leftRid: Int = BOS_EOS,
        rightLid: Int = BOS_EOS,
        limit: Int = 200,
        leftSurface: String = "",
    ): List<Candidate> {
        val costs = remainingCosts(reading, start, end, rightLid)
        val nodesAt = costs.nodesAt
        val scorer = costs.scorer
        val best = costs.best
        val next = costs.next
        val segmentReading = reading.substring(start, end)
        val scored = ArrayList<Candidate>()
        for (node in nodesAt[0]) {
            val c = best[node] ?: continue
            val surface = StringBuilder()
            var cur: Node? = node
            var last = node
            while (cur != null) {
                surface.append(cur.word.surface)
                last = cur
                cur = next[cur]
            }
            val cost = dictionary.connectionCost(leftRid, node.word.lid) + dictionary.prefixPenalty(node.word.lid) + c +
                (scorer?.cost(null, node, sentenceContext(leftSurface)) ?: 0)
            scored.add(Candidate(surface.toString(), segmentReading, cost, node.word.lid, last.word.rid))
        }
        scored.sortBy { it.cost }
        val fallbackId = dictionary.unknownNounId
        // 全角の記号を打ったときに半角も選べるよう、半角にした読みも残す (：→ :)
        val fallbacks = listOf(segmentReading, Kana.toKatakana(segmentReading), Kana.toHalfWidth(segmentReading)).distinct()
            .map { Candidate(it, segmentReading, UNKNOWN_COST, fallbackId, fallbackId) }
        // ひらがな・カタカナを必ず残せるよう、その分の枠を空けておく
        val dictionaryLimit = (limit - fallbacks.size).coerceAtLeast(0)
        val ranked = LinkedHashMap<String, Candidate>()
        for (candidate in scored) {
            if (ranked.size >= DICTIONARY_CANDIDATES) break
            ranked.putIfAbsent(candidate.surface, candidate)
        }
        // Iroha の独自候補は先頭の候補のすぐ後に、辞書の上位の後に記号と絵文字を挟み、顔文字と単漢字は辞書の候補の後ろに付ける
        val dictionaryCandidates = withNumberVariants(ranked.values, segmentReading)
        val ordered = dictionaryCandidates.take(1) +
            extraCandidates(ExtraKind.Special, segmentReading) +
            dictionaryCandidates.subList(minOf(1, dictionaryCandidates.size), minOf(CANDIDATES_BEFORE_SYMBOLS, dictionaryCandidates.size)) +
            extraCandidates(ExtraKind.Symbol, segmentReading) +
            extraCandidates(ExtraKind.Emoji, segmentReading) +
            dictionaryCandidates.drop(CANDIDATES_BEFORE_SYMBOLS) +
            extraCandidates(ExtraKind.Emoticon, segmentReading) +
            extraCandidates(ExtraKind.SingleKanji, segmentReading)
        val result = LinkedHashMap<String, Candidate>()
        for (candidate in ordered) {
            if (result.size >= dictionaryLimit) break
            result.putIfAbsent(candidate.surface, candidate)
        }
        for (fallback in fallbacks) {
            if (result.size >= limit) break
            result.putIfAbsent(fallback.surface, fallback)
        }
        return result.values.toList()
    }

    /** ラティスと、各ノードから区間の末尾までの最小コスト。[best] はノード自身のコストを含む。 */
    private class RemainingCosts(
        val nodesAt: Array<ArrayList<Node>>,
        val scorer: SequenceScorer?,
        val best: HashMap<Node, Int>,
        val next: HashMap<Node, Node?>,
    )

    /** 区間 [start]..[end] を後ろから解く。後ろから求めるので、1 文字の語の前の語は分からない。その分の文脈は文頭として近似する。 */
    private fun remainingCosts(reading: String, start: Int, end: Int, rightLid: Int): RemainingCosts {
        val nodesAt = buildLattice(reading, start, end)
        val scorer = sequenceScorer()
        val best = HashMap<Node, Int>()
        val next = HashMap<Node, Node?>()
        for (pos in end - 1 downTo start) {
            for (node in nodesAt[pos - start]) {
                var bestCost: Int
                var bestNext: Node? = null
                if (node.end == end) {
                    bestCost = dictionary.connectionCost(node.word.rid, rightLid) + dictionary.suffixPenalty(node.word.rid)
                } else {
                    bestCost = Int.MAX_VALUE
                    for (m in nodesAt[node.end - start]) {
                        val c = best[m] ?: continue
                        val base = dictionary.connectionCost(node.word.rid, m.word.lid) + c
                        // 言語モデルのコストは 0 以上なので、足す前に負けていれば引かずに済む
                        if (base >= bestCost) continue
                        val total = base + (scorer?.cost(node, m) ?: 0)
                        if (total < bestCost) {
                            bestCost = total
                            bestNext = m
                        }
                    }
                    if (bestCost == Int.MAX_VALUE) continue
                }
                best[node] = bestCost + node.word.cost
                next[node] = bestNext
            }
        }
        return RemainingCosts(nodesAt, scorer, best, next)
    }

    /** 全文の変換の途中までの経路。[cost] はここまで (語 [node] を含む)、[total] は末尾までの見積もりを足した値。 */
    private class PartialPath(val node: Node, val prev: PartialPath?, val cost: Int, val total: Int)

    /**
     * [reading] 全体の変換を良い順に最大 [limit] 件返す。後ろから解いた最小コストを見積もりにして前から探す (A*)。
     * 最良とのコストの差が [PATH_MARGIN] 以上の経路は出さない。探す経路の数は [PATH_SEARCH_LIMIT] までに抑える。
     * 読みが [PATH_READING_LIMIT] より長ければ探さない。
     */
    private fun wholeAlternatives(reading: String, limit: Int): List<Candidate> {
        if (reading.length > PATH_READING_LIMIT) return emptyList()
        val costs = remainingCosts(reading, 0, reading.length, BOS_EOS)
        val queue = PriorityQueue<PartialPath>(compareBy { it.total })
        for (node in costs.nodesAt[0]) {
            val remaining = costs.best[node] ?: continue
            val cost = dictionary.connectionCost(BOS_EOS, node.word.lid) + dictionary.prefixPenalty(node.word.lid) +
                node.word.cost + (costs.scorer?.cost(null, node) ?: 0)
            queue.add(PartialPath(node, null, cost, cost + remaining - node.word.cost))
        }
        val result = LinkedHashMap<String, Candidate>()
        val bestTotal = queue.peek()?.total ?: return emptyList()
        // 学習した語は辞書の語と同じ表記の別のノードになる。同じ表記の経路を数えると、探す枠を使い切ってしまう
        val seen = HashSet<String>()
        var searched = 0
        while (result.size < limit && searched < PATH_SEARCH_LIMIT) {
            val path = queue.poll() ?: break
            if (path.total - bestTotal >= PATH_MARGIN) break
            val surface = pathSurface(path)
            if (!seen.add("${path.node.end}/${path.node.word.rid}/$surface")) continue
            searched++
            if (path.node.end == reading.length) {
                result.getOrPut(surface) { Candidate(surface, reading, path.total, firstNode(path).word.lid, path.node.word.rid) }
                continue
            }
            for (next in costs.nodesAt[path.node.end]) {
                val remaining = costs.best[next] ?: continue
                val cost = path.cost + dictionary.connectionCost(path.node.word.rid, next.word.lid) +
                    (costs.scorer?.cost(path.node, next) ?: 0) + next.word.cost
                queue.add(PartialPath(next, path, cost, cost + remaining - next.word.cost))
            }
        }
        return result.values.toList()
    }

    private fun firstNode(path: PartialPath): Node {
        var cur = path
        while (true) cur = cur.prev ?: return cur.node
    }

    private fun pathSurface(path: PartialPath): String {
        val words = ArrayList<String>()
        var cur: PartialPath? = path
        while (cur != null) {
            words.add(cur.node.word.surface)
            cur = cur.prev
        }
        return words.asReversed().joinToString("")
    }

    /**
     * 数で始まる候補のすぐ後に、その数の別の書き方 (3千円 → 三千円, 3000円, 3,000円 …) を置く。
     * かなで打った数は、mozc と同じく漢数字の書き方を先に置く ([preferKanjiNumber] と同じ順)。
     */
    private fun withNumberVariants(candidates: Collection<Candidate>, reading: String): List<Candidate> = buildList {
        // 品詞が数の語だけを書き換える。一人・一階のように、数の品詞でも辞書にある語も含める
        val numberWords by lazy {
            dictionary.exactSearch(reading).filter { dictionary.posClass(it.lid) == PosClass.Number }.mapTo(HashSet()) { it.surface }
        }
        val kana = reading.none { it.isDigit() }
        for (candidate in candidates) {
            if (NumberVariants.of(candidate.surface).isEmpty() ||
                dictionary.posClass(candidate.lid) != PosClass.Number &&
                candidate.surface !in numberWords &&
                !NumberVariants.isKanjiNumber(candidate.surface)
            ) {
                add(candidate)
                continue
            }
            val kanji = if (kana) NumberVariants.toKanjiNumbers(candidate.surface) else null
            val surfaces = listOfNotNull(kanji, candidate.surface) + NumberVariants.of(candidate.surface)
            // 重複を残すと、記号より前に置く候補の枠を同じ表記が食う
            surfaces.distinct().forEach { add(candidate.copy(surface = it)) }
        }
    }

    /** [kind] のデータのうち読みが [reading] の語を候補にする。 */
    private fun extraCandidates(kind: ExtraKind, reading: String): List<Candidate> =
        dictionary.extras(kind, reading)
            .filter { kind != ExtraKind.Emoji || isDisplayable(it.surface) }
            .map { it.toCandidate() }

    /**
     * 確定した [committed] の次に出す候補 (mozc のゼロクエリ)。末尾が数字なら助数詞などを、
     * そうでなければ末尾に一致するいちばん長いきっかけの語に続く言葉を返す。
     */
    fun zeroQuery(committed: String, limit: Int = 30): List<Candidate> {
        val digits = committed.takeLastWhile { it in '0'..'9' || it in '０'..'９' }
            .map { if (it in '０'..'９') '0' + (it - '０') else it }
            .joinToString("")
        val words = if (digits.isNotEmpty()) {
            dictionary.extras(ExtraKind.ZeroQueryNumber, digits)
                .ifEmpty { dictionary.extras(ExtraKind.ZeroQueryNumber, ZERO_QUERY_DEFAULT) }
        } else {
            (minOf(committed.length, SystemDictionary.MAX_READING_CHARS) downTo 1).asSequence()
                .map { dictionary.extras(ExtraKind.ZeroQuery, committed.takeLast(it)) }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
        }
        return words.asSequence()
            .filter { isDisplayable(it.surface) }
            .map { Candidate(it.surface, "", it.cost, it.lid, it.rid) }
            .distinctBy { it.surface }
            .take(limit)
            .toList()
    }

    /** collocation.txt の並び。数が少ないのですべて持っておく。 */
    private val collocations: List<String> by lazy {
        val all = ArrayList<String>()
        dictionary.predictExtras(ExtraKind.Collocation, "", Int.MAX_VALUE) { all.add(it.surface) }
        all
    }

    /**
     * mozc の collocation.txt に載っている並び (こっちに来い など) になるよう、隣の文節と合わせて
     * 候補を選び直す。並びの片側がもう選ばれていて、もう片側が候補にあるときだけ入れ替える。
     */
    private fun applyCollocations(reading: String, segments: List<Segment>, leftRid: Int): List<Segment> {
        if (segments.size < 2 || collocations.isEmpty()) return segments
        val result = segments.toMutableList()
        var start = 0
        for (i in 0 until result.size - 1) {
            val end = start + result[i].reading.length
            val nextEnd = end + result[i + 1].reading.length
            val current = result[i].candidates.first()
            val next = result[i + 1].candidates.first()
            val left = result.getOrNull(i - 1)?.candidates?.first()?.rid ?: leftRid
            val right = result.getOrNull(i + 2)?.candidates?.first()?.lid ?: BOS_EOS
            for (collocation in collocations) {
                if (collocation == current.surface + next.surface) break
                val nextCandidate = if (collocation.startsWith(current.surface)) {
                    val wanted = collocation.substring(current.surface.length)
                    candidates(reading, end, nextEnd, current.rid, right).firstOrNull { it.surface == wanted }
                } else {
                    null
                }
                if (nextCandidate != null) {
                    result[i + 1] = Segment(result[i + 1].reading, listOf(nextCandidate))
                    break
                }
                val currentCandidate = if (collocation.endsWith(next.surface)) {
                    val wanted = collocation.removeSuffix(next.surface)
                    candidates(reading, start, end, left, next.lid).firstOrNull { it.surface == wanted }
                } else {
                    null
                }
                if (currentCandidate != null) {
                    result[i] = Segment(result[i].reading, listOf(currentCandidate))
                    break
                }
            }
            start = end
        }
        return result
    }

    /**
     * 入力中の読みに対する予測候補。先頭は全体の変換結果。
     * 読みの先頭の一部だけの候補も含む。その候補の reading は [reading] より短く、選ぶと残りの読みが未確定のまま残る。
     */
    fun suggest(reading: String, limit: Int = SUGGESTION_LIMIT): List<Candidate> {
        if (reading.isEmpty()) return emptyList()
        val result = LinkedHashMap<String, Candidate>()
        val segments = convert(reading)
        val prefixes = prefixCandidates(reading, segments).distinctBy { it.surface }.take(PREFIX_SLOTS)
        // 予測が多くても、ひらがな・カタカナと読みの一部の候補を残せるよう、その分の枠を空けておく
        var room = (limit - KANA_SLOTS - prefixes.size).coerceAtLeast(1)
        fun add(c: Candidate) {
            if (result.size >= room || c.surface in result) return
            if (dictionary.extras(ExtraKind.SuggestionFilter, c.surface).isNotEmpty()) return
            result[c.surface] = c
        }

        // 学習・ユーザー辞書の完全一致を最優先
        for (source in sources) {
            for (w in source.exact(reading)) add(w.toCandidate())
        }
        if (segments.isNotEmpty()) {
            val first = segments.first().candidates.first()
            val last = segments.last().candidates.first()
            add(
                Candidate(
                    surface = segments.joinToString("") { it.candidates.first().surface },
                    reading = reading,
                    cost = 0,
                    lid = first.lid,
                    rid = last.rid,
                ),
            )
        }
        // 記号や英字の固有名詞は、ふつうの変換結果の次に出す (かっこ →（）、ぱいそん → Python)。
        // 多い読み (かっこ) が予測の枠を使い切らないよう、残りは記号と一緒に後ろに出す
        val specials = extraCandidates(ExtraKind.Special, reading)
        specials.take(SPECIAL_SLOTS).forEach(::add)
        wholeAlternatives(reading, WHOLE_ALTERNATIVES).forEach(::add)
        // 読み全体の語が多い読み (こう、かん) でも、長い語の予測が出るように枠を残す
        val allRoom = room
        room = (allRoom - PREDICTION_SLOTS).coerceAtLeast(1)
        val exactWords = dictionary.exactSearch(reading).filter { dictionary.posClass(it.lid) != PosClass.Functional }
        exactWords.forEach { add(it.toCandidate()) }
        // よくある読み間違いには正しい表記を出す (おどさん → お土産)
        dictionary.extras(ExtraKind.ReadingCorrection, reading).forEach { add(it.toCandidate()) }

        val predicted = ArrayList<WordEntry>()
        for (source in sources) predicted += source.predict(reading, PREDICT_SOURCE_LIMIT)
        predicted += systemPredictions(reading).take(limit)
        room = allRoom
        predicted.forEach { add(it.toCandidate()) }
        exactWords.forEach { add(it.toCandidate()) }
        // 語に続く言い回し (しなきゃいけない など)
        val suffixes = ArrayList<WordEntry>()
        dictionary.predictExtras(ExtraKind.Suffix, reading, PREDICT_SCAN_SHORT) { suffixes.add(it) }
        suffixes.sortedBy { it.cost }.take(SUFFIX_LIMIT).forEach { add(it.toCandidate()) }
        specials.forEach(::add)
        extraCandidates(ExtraKind.Symbol, reading).forEach(::add)
        extraCandidates(ExtraKind.Emoji, reading).forEach(::add)

        room = limit
        add(Candidate(reading, reading, UNKNOWN_COST, dictionary.unknownNounId, dictionary.unknownNounId))
        add(
            Candidate(
                Kana.toKatakana(reading), reading, UNKNOWN_COST,
                dictionary.unknownNounId, dictionary.unknownNounId,
            ),
        )
        add(Candidate(Kana.toHalfWidth(reading), reading, UNKNOWN_COST, dictionary.unknownNounId, dictionary.unknownNounId))
        prefixes.forEach(::add)
        return result.values.toList()
    }

    /** 読みが [reading] で始まる語のコスト順。読みの数が多い接頭辞は、辞書に用意した上位の語を使う。 */
    private fun systemPredictions(reading: String): List<WordEntry> {
        val prepared = dictionary.extras(ExtraKind.Prediction, reading)
        if (prepared.isNotEmpty()) {
            return prepared.map {
                val tab = it.surface.indexOf('\t')
                it.copy(reading = it.surface.substring(0, tab), surface = it.surface.substring(tab + 1))
            }
        }
        val words = ArrayList<WordEntry>()
        dictionary.predictiveSearch(reading, PREDICT_SCAN) { w ->
            if (w.reading.length > reading.length && dictionary.posClass(w.lid).let { it == PosClass.Content || it == PosClass.Number } &&
                dictionary.posClass(w.rid) != PosClass.Inflected
            ) {
                words.add(w)
            }
        }
        words.sortBy { it.cost }
        return words
    }

    /** 読みの先頭の一部を変換した候補。最初の文節を先に置き、続けて読みの長い語から順に置く。 */
    private fun prefixCandidates(reading: String, segments: List<Segment>): List<Candidate> = buildList {
        if (segments.size > 1) add(segments.first().candidates.first())
        val words = HashMap<Int, ArrayList<WordEntry>>()
        for (word in dictionary.commonPrefixSearch(reading, 0)) {
            if (word.reading.length < reading.length && !dictionary.posClass(word.lid).attachesToPrevious) {
                words.getOrPut(word.reading.length) { ArrayList() }.add(word)
            }
        }
        for (source in sources) {
            for (length in 1..minOf(source.maxReadingLength, reading.length - 1)) {
                source.exact(reading.substring(0, length)).forEach { add(it.toCandidate()) }
            }
        }
        for (length in words.keys.sortedDescending()) {
            words.getValue(length).sortedBy { it.cost }.take(PREFIX_WORDS_PER_LENGTH).forEach { add(it.toCandidate()) }
        }
    }

    private fun WordEntry.toCandidate() = Candidate(surface, reading, cost, lid, rid)

    /**
     * ビタビの途中の経路。[node] で終わり、[total] はそこまでのコスト。
     * [before] は先頭の語の前の文字 (左の文脈の最後の文字。無ければ文頭)。
     */
    private class PathEnd(val node: Node, val total: Int, val prev: PathEnd?, val before: Char? = null) {
        /** 次の語から見た直前の 2 文字のうち前のほう。語が 1 文字なら、その前の語 (先頭なら左の文脈) から借りる。 */
        val beforeLast: Char?
            get() = node.word.surface.let {
                when {
                    it.length >= 2 -> it[it.length - 2]
                    prev != null -> prev.node.word.surface.lastOrNull()
                    else -> before
                }
            }
    }

    private fun bestPath(reading: String, start: Int, end: Int, leftRid: Int, rightLid: Int, leftContext: String = ""): List<Node> {
        val nodesAt = buildLattice(reading, start, end)
        val scorer = sequenceScorer()
        val endingAt = Array(end - start + 1) { ArrayList<PathEnd>() }
        val kept = ArrayList<PathEnd>(CONTEXT_PATHS)
        for (pos in start until end) {
            for (node in nodesAt[pos - start]) {
                if (pos == start) {
                    // mozc と同じく、変換する範囲の先頭と末尾の語には boundary.def のコストを足す
                    val total = dictionary.connectionCost(leftRid, node.word.lid) + node.word.cost +
                        dictionary.prefixPenalty(node.word.lid) + (scorer?.cost(null, node, leftContext) ?: 0)
                    endingAt[node.end - start].add(PathEnd(node, total, null, leftContext.lastOrNull()))
                    continue
                }
                // 次の語の言語モデルのコストは、この語が 1 文字ならその前の文字にもよる (字を|書く と 地を|書く)。
                // 1 文字の助詞などでは、前の文字の違う経路を CONTEXT_PATHS 本まで残す。全ての 1 文字の語に広げると遅すぎる。
                val limit = if (scorer != null && node.word.surface.length == 1 &&
                    dictionary.posClass(node.word.lid).attachesToPrevious
                ) {
                    CONTEXT_PATHS
                } else {
                    1
                }
                kept.clear()
                for (p in endingAt[pos - start]) {
                    val base = p.total + dictionary.connectionCost(p.node.word.rid, node.word.lid) + node.word.cost
                    // 言語モデルのコストは 0 以上なので、足す前に負けていれば引かずに済む
                    if (kept.size == limit && base >= kept.last().total) continue
                    val t = base + (scorer?.cost(p.beforeLast, p.node.word.surface.lastOrNull(), node) ?: 0)
                    // 言語モデルは全角英数字を半角として引くので、文脈もそろえて比べる
                    val context = p.node.word.surface.lastOrNull()?.let(LanguageModel::normalize)
                    val same = if (limit == 1) {
                        kept.firstOrNull()
                    } else {
                        kept.firstOrNull { it.prev?.node?.word?.surface?.lastOrNull()?.let(LanguageModel::normalize) == context }
                    }
                    if (same != null) {
                        if (t >= same.total) continue
                        kept.remove(same)
                    } else if (kept.size == limit) {
                        if (t >= kept.last().total) continue
                        kept.removeAt(kept.size - 1)
                    }
                    val index = kept.indexOfFirst { it.total > t }.let { if (it < 0) kept.size else it }
                    kept.add(index, PathEnd(node, t, p))
                }
                // 次の語の言語モデルで逆転しうる差の経路だけを残す
                for (path in kept) {
                    if (path.total - kept[0].total < CONTEXT_MARGIN) endingAt[node.end - start].add(path)
                }
            }
        }
        var bestLast: PathEnd? = null
        var bestTotal = Int.MAX_VALUE
        for (p in endingAt[end - start]) {
            val t = p.total + dictionary.connectionCost(p.node.word.rid, rightLid) + dictionary.suffixPenalty(p.node.word.rid)
            if (t < bestTotal) {
                bestTotal = t
                bestLast = p
            }
        }
        val path = ArrayList<Node>()
        var cur = bestLast
        while (cur != null) {
            path.add(cur.node)
            cur = cur.prev
        }
        path.reverse()
        return path
    }

    /** [start]..[end] の各位置から始まり、[end] を越えない語のノード。 */
    private fun buildLattice(reading: String, start: Int, end: Int): Array<ArrayList<Node>> {
        val nodesAt = Array(end - start) { ArrayList<Node>() }
        val sub = reading.substring(0, end)
        for (pos in start until end) {
            val list = nodesAt[pos - start]
            for (w in dictionary.commonPrefixSearch(sub, pos)) {
                list.add(Node(pos, pos + w.reading.length, w))
            }
            for (source in sources) {
                val maxLen = minOf(source.maxReadingLength, end - pos)
                for (len in 1..maxLen) {
                    for (w in source.exact(sub.substring(pos, pos + len))) {
                        list.add(Node(pos, pos + len, w))
                    }
                }
            }
            addUnknownNodes(sub, pos, list)
        }
        return nodesAt
    }

    /** 辞書に無い文字列でも経路が切れないよう、1 文字の未知語と英数字・カタカナの連続を足す。 */
    private fun addUnknownNodes(text: String, pos: Int, list: MutableList<Node>) {
        val id = dictionary.unknownNounId
        val c = text[pos]
        list.add(Node(pos, pos + 1, WordEntry(c.toString(), c.toString(), id, id, UNKNOWN_COST)))
        if (!Kana.isHiragana(c)) {
            var runEnd = pos + 1
            val runType = charType(c)
            while (runEnd < text.length && charType(text[runEnd]) == runType) runEnd++
            if (runEnd > pos + 1) {
                val s = text.substring(pos, runEnd)
                list.add(Node(pos, runEnd, WordEntry(s, s, id, id, RUN_COST)))
            }
        }
    }

    private fun charType(c: Char): Int = when {
        Kana.isHiragana(c) -> 0
        Kana.isKatakana(c) -> 1
        c.isDigit() -> 2
        c.isLetter() && c.code < 0x3000 -> 3
        else -> 4
    }

    /** mozc の segmenter.def に従い、隣り合う語の品詞から文節を切る。 */
    private fun splitSegments(reading: String, path: List<Node>): List<Segment> {
        val segments = ArrayList<Segment>()
        var segStart = 0
        var surface = StringBuilder()
        var firstLid = 0
        var lastRid = 0
        var cost = 0
        for ((index, node) in path.withIndex()) {
            if (index > 0 && dictionary.isBoundary(path[index - 1].word.rid, node.word.lid)) {
                segments.add(
                    Segment(
                        reading.substring(segStart, node.start),
                        listOf(Candidate(surface.toString(), reading.substring(segStart, node.start), cost, firstLid, lastRid)),
                    ),
                )
                surface = StringBuilder()
                segStart = node.start
                cost = 0
            }
            if (surface.isEmpty()) firstLid = node.word.lid
            surface.append(node.word.surface)
            lastRid = node.word.rid
            cost += node.word.cost
        }
        if (path.isNotEmpty()) {
            val r = reading.substring(segStart)
            segments.add(Segment(r, listOf(Candidate(surface.toString(), r, cost, firstLid, lastRid))))
        }
        return segments
    }

    companion object {
        const val BOS_EOS = 0
        private const val UNKNOWN_COST = 12000

        /**
         * 言語モデルの重み。300〜450 を試すと mozc の品質回帰テストは 300 が最も多く当たるが、350 以下では「蚊に噛まれる」を外す。
         * 400 は 350 と同じ件数で「蚊に噛まれる」が当たり、新聞記事 (MS IME) の精度も高い。代わりに mozc の評価セットを 1 件外す。
         */
        const val LANGUAGE_MODEL_WEIGHT = 400f

        /** 1 文字の助詞などで、前の文字の違いとして残す経路の数。 */
        private const val CONTEXT_PATHS = 4

        /** 最良の経路とのコストの差がこれ未満の経路だけを残す。品質回帰テストで 1000 では足りず、3000 では変わらなかった。 */
        private const val CONTEXT_MARGIN = 2000

        /**
         * 文の終わりの文字。左の文脈は、これより後だけを使う。「.」「．」は小数点にも使い、コーパスを文に分けるときも区切りにしていないので入れない。
         */
        private const val SENTENCE_ENDS = "。！？!?\n"
        private const val RUN_COST = 4000
        private const val PREDICT_SCAN = 3000
        private const val PREDICT_SCAN_SHORT = 800
        private const val PREDICT_SOURCE_LIMIT = 10

        /** 文節の候補のうち、辞書から出す数の上限。 */
        private const val DICTIONARY_CANDIDATES = 60

        /** 文節の候補で、記号・絵文字より前に置く辞書の候補の数。 */
        private const val CANDIDATES_BEFORE_SYMBOLS = 3
        private const val SUFFIX_LIMIT = 5

        /** 予測で、先頭の候補のすぐ後に出す Iroha の独自候補の数。 */
        private const val SPECIAL_SLOTS = 3

        /** 予測候補に出す、全文の変換の案の数。 */
        private const val WHOLE_ALTERNATIVES = 4

        /** 全文の変換の案として出す、最良の経路とのコストの差の上限。 */
        private const val PATH_MARGIN = 3000

        /** 全文の変換の案を探すときに調べる経路の数の上限。読みが長くても打鍵ごとの時間を抑える。 */
        private const val PATH_SEARCH_LIMIT = 300

        /** 全文の変換の案を探す読みの長さの上限。文全体は 1 案あれば足り、打鍵ごとの時間を増やさない。 */
        private const val PATH_READING_LIMIT = 40

        /** 予測候補の数の上限。読み全体の語が多い読み (こう、かん) でも、よく使う語が切れないようにする。 */
        private const val SUGGESTION_LIMIT = 50

        /** 読み全体の語が多いときに、長い語の予測のために残す数。 */
        private const val PREDICTION_SLOTS = 12

        /** 予測候補のうち、ひらがな・カタカナのために空けておく数。 */
        private const val KANA_SLOTS = 2

        /** 予測候補のうち、読みの一部の候補に使える数。 */
        private const val PREFIX_SLOTS = 12

        /** 読みの一部の候補で、読みの長さごとに出す語の数。 */
        private const val PREFIX_WORDS_PER_LENGTH = 5
        private const val ZERO_QUERY_DEFAULT = "default"
    }
}
