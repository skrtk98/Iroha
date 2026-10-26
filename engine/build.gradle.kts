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
// 作り直すときは lm/README.md の手順でコーパスを用意し、-Piroha.corpus=<ファイル,...> を付けて実行する
val languageModelFile = layout.projectDirectory.file("lm/iroha.lm")

tasks.register<JavaExec>("buildLanguageModel") {
    description = "Builds lm/iroha.lm from the corpus files given by -Piroha.corpus."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("io.github.skrtk98.iroha.engine.tools.BuildLanguageModelKt")
    maxHeapSize = "3g"
    // コーパスを渡さなければ、ツールが使い方を出して失敗する
    val output = languageModelFile.asFile.absolutePath
    val corpus = providers.gradleProperty("iroha.corpus").map { it.split(',') }.orElse(emptyList())
    argumentProviders.add(CommandLineArgumentProvider { listOf(output, "2") + corpus.get() })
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
    maxHeapSize = "24g"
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
