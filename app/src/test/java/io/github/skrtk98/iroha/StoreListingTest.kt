package io.github.skrtk98.iroha

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** ストアの説明文（fastlane 形式）が、Google Play と F-Droid の文字数の上限に収まるか。 */
class StoreListingTest {
    private val root = File(checkNotNull(System.getProperty("iroha.storeListingDir")))

    @Test
    fun shortDescriptionsFitTheLimit() = assertFits("short_description.txt", 80)

    @Test
    fun fullDescriptionsFitTheLimit() = assertFits("full_description.txt", 4000)

    private fun assertFits(name: String, limit: Int) {
        for (locale in listOf("ja-JP", "en-US")) {
            // 末尾の改行は数えない。絵文字などは UTF-16 の 2 単位ではなく 1 文字と数える
            val text = File(root, "$locale/$name").readText().trimEnd()
            val length = text.codePointCount(0, text.length)
            assertTrue("$locale/$name is empty", length > 0)
            assertTrue("$locale/$name has $length characters (limit $limit)", length <= limit)
        }
    }
}
