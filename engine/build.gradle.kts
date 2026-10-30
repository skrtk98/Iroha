// Android に依存しない変換エンジン。JVM 上で単体テストできるよう純 Kotlin で保つ。
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    testImplementation(libs.junit)
}

// mozc の辞書から iroha.dic を作る。mozc のファイルはリポジトリ直下の .mozc にキャッシュする。
// 自立語の最大コストを下げると辞書が小さくなるが、珍しい語が出なくなる。
val dictionaryMaxCost = providers.gradleProperty("iroha.dictionary.maxCost").orElse("8500")
val dictionaryFile = layout.buildDirectory.file("dictionary/iroha.dic")
val mozcCacheDir = rootProject.layout.projectDirectory.dir(".mozc").asFile.absolutePath

val buildDictionary = tasks.register<JavaExec>("buildDictionary") {
    description = "Builds iroha.dic from the mozc OSS dictionary."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("io.github.skrtk98.iroha.engine.tools.BuildDictionaryKt")
    maxHeapSize = "3g"
    inputs.property("maxCost", dictionaryMaxCost)
    outputs.file(dictionaryFile)
    args(mozcCacheDir, dictionaryFile.get().asFile.absolutePath, dictionaryMaxCost.get())
}

// 文字の並びの言語モデル。コーパスは固定版を取得できないため、作ったモデルをリポジトリに置く。
// 作り直すときは lm/README.md の手順でコーパスを用意し、-Piroha.corpus=<ファイル,...> を付けて実行する。
// -Piroha.lmPrune=<しきい値> を付けると、エントロピーで 3-gram を刈り込む。-Piroha.lmOutput=<ファイル> で書き出し先を変えられる
val languageModelFile = layout.projectDirectory.file("lm/iroha.lm")

tasks.register<JavaExec>("buildLanguageModel") {
    description = "Builds lm/iroha.lm from the corpus files given by -Piroha.corpus."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("io.github.skrtk98.iroha.engine.tools.BuildLanguageModelKt")
    // ウェブ文書を含むコーパス (約 1 億字) の 3-gram を数えるため
    maxHeapSize = "8g"
    // コーパスを渡さなければ、ツールが使い方を出して失敗する
    val output = providers.gradleProperty("iroha.lmOutput").orElse(languageModelFile.asFile.absolutePath)
    val corpus = providers.gradleProperty("iroha.corpus").map { it.split(',') }.orElse(emptyList())
    val prune = providers.gradleProperty("iroha.lmPrune").map { listOf("--prune=$it") }.orElse(emptyList())
    argumentProviders.add(CommandLineArgumentProvider { listOf(output.get(), "2") + prune.get() + corpus.get() })
}

// ウェブの文から書き言葉に近い文を選ぶ。lm/README.md の手順で、-Piroha.select=<出力>,<文字数>,<書き言葉>,<ウェブ> を付けて実行する
tasks.register<JavaExec>("selectWebSentences") {
    description = "Selects web sentences close to the written corpus, given by -Piroha.select."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("io.github.skrtk98.iroha.engine.tools.SelectWebSentencesKt")
    maxHeapSize = "8g"
    val select = providers.gradleProperty("iroha.select").map { it.split(',') }.orElse(emptyList())
    argumentProviders.add(CommandLineArgumentProvider { select.get() })
}

configurations.consumable("dictionary")
artifacts.add("dictionary", dictionaryFile) { builtBy(buildDictionary) }
artifacts.add("dictionary", languageModelFile)

tasks.test {
    // 実辞書を使う結合テストのため
    dependsOn(buildDictionary)
    systemProperty("iroha.dictionary", dictionaryFile.get().asFile.absolutePath)
    systemProperty("iroha.mozcDir", mozcCacheDir)
    systemProperty("iroha.languageModel", languageModelFile.asFile.absolutePath)
    inputs.file(languageModelFile)
    // 言語モデルの重みを試すとき用 (-Diroha.lmWeight=…)
    providers.systemProperty("iroha.lmWeight").orNull?.let { systemProperty("iroha.lmWeight", it) }
    // 手元の Microsoft Research IME Corpus で測るとき用 (-Diroha.msImeDir=…)。再配布できないのでリポジトリには置かない
    providers.systemProperty("iroha.msImeDir").orNull?.let { dir ->
        systemProperty("iroha.msImeDir", dir)
        // 差し替えたコーパスで測り直せるよう、中身も入力にする
        inputs.files(fileTree(dir) { include("*.read.3000.txt", "*.ref.3000.txt") }).withPropertyName("msImeCorpus")
    }
    providers.systemProperty("iroha.msImeMisses").orNull?.let { systemProperty("iroha.msImeMisses", it) }
    // scripts/eval/prepare_eval.sh で作った評価データで測るとき用 (-Diroha.evalDir=…)
    providers.systemProperty("iroha.evalDir").orNull?.let { dir ->
        systemProperty("iroha.evalDir", dir)
        inputs.files(fileTree(dir) { include("*.tsv") }).withPropertyName("evalSets")
    }
    providers.systemProperty("iroha.evalMisses").orNull?.let { systemProperty("iroha.evalMisses", it) }
    // 並べ替えモデルを試すとき用 (-Diroha.reranker=…)
    for (name in listOf("iroha.reranker", "iroha.rerankerScale", "iroha.rerankBeam")) {
        providers.systemProperty(name).orNull?.let { systemProperty(name, it) }
    }
    maxHeapSize = "1g"
}

// 並べ替えモデルの学習データ用に、コーパスの句に読みを付ける (試作)
tasks.register<JavaExec>("annotateReadings") {
    description = "Annotates corpus clauses with readings from the mozc dictionary."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("io.github.skrtk98.iroha.engine.tools.AnnotateReadingsKt")
    maxHeapSize = "8g"
    val mozc = mozcCacheDir
    val maxCost = dictionaryMaxCost
    val output = providers.gradleProperty("iroha.readingsOutput")
    val corpus = providers.gradleProperty("iroha.corpus").map { it.split(',') }.orElse(emptyList())
    argumentProviders.add(CommandLineArgumentProvider { listOf(mozc, maxCost.get(), output.get()) + corpus.get() })
}

// 読み付きの句から並べ替えモデルを学習する (試作)
tasks.register<JavaExec>("trainReranker") {
    description = "Trains the experimental reranker from annotated clauses."
    dependsOn(buildDictionary)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("io.github.skrtk98.iroha.engine.tools.TrainRerankerKt")
    maxHeapSize = "6g"
    val dictionary = dictionaryFile.get().asFile.absolutePath
    val model = languageModelFile.asFile.absolutePath
    val readings = providers.gradleProperty("iroha.readings")
    val output = providers.gradleProperty("iroha.rerankerOutput")
    val epochs = providers.gradleProperty("iroha.epochs").orElse("5")
    val features = providers.gradleProperty("iroha.rerankFeatures").orElse("1")
    // mozc の評価データと同じ読みの句は学習に使わない
    val mozc = mozcCacheDir
    argumentProviders.add(
        CommandLineArgumentProvider { listOf(dictionary, model, readings.get(), output.get(), epochs.get(), features.get(), mozc) },
    )
}
