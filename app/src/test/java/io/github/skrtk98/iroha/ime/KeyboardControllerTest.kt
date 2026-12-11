package io.github.skrtk98.iroha.ime

import android.net.Uri
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ApplicationProvider
import io.github.skrtk98.iroha.data.ClipboardRepository
import io.github.skrtk98.iroha.data.Settings
import io.github.skrtk98.iroha.engine.session.Preedit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 入力欄の開始・終了とキー操作の順序を、IME サービスと同じ呼び出しで確かめる。
 * 変換エンジンは読み込まない（読み込み中の状態）。日英の面と空白の扱いはエンジンに依らない。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class KeyboardControllerTest {
    private lateinit var scope: CoroutineScope
    private lateinit var settings: Settings
    private lateinit var editor: FakeEditor
    private lateinit var controller: KeyboardController

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        settings = Settings(context)
        editor = FakeEditor()
        controller = KeyboardController(scope, settings, editor, FakeHost(), ClipboardRepository(context, scope, settings), FakeVoice())
    }

    @After
    fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
    }

    private val textFace get() = controller.state.value.textFace

    private fun field(inputType: Int = InputType.TYPE_CLASS_TEXT, id: Int = 1, imeOptions: Int = 0) = EditorInfo().also {
        it.packageName = "test"
        it.fieldId = id
        it.inputType = inputType
        it.imeOptions = imeOptions
    }

    /** IME サービスと同じ順に、欄を閉じる。 */
    private fun close() {
        controller.onFinishInputView()
        controller.onFinishInput()
    }

    @Test
    fun unmarkedFieldStartsInTheLanguageLastClosedWith() {
        controller.onStartInput(field(), restarting = false)
        assertFalse(Faces.isAlphabet(textFace))
        controller.onAction(KeyAction.ToggleKanaAlphabet)
        close()
        assertTrue(settings.startsInAlphabet)

        controller.onStartInput(field(id = 2), restarting = false)
        assertTrue(Faces.isAlphabet(textFace))
        controller.onAction(KeyAction.ToggleKanaAlphabet)
        close()
        controller.onStartInput(field(id = 3), restarting = false)
        assertFalse(Faces.isAlphabet(textFace))
    }

    @Test
    fun hidingTheKeyboardAloneRemembersTheLanguage() {
        controller.onStartInput(field(), restarting = false)
        controller.onAction(KeyAction.ToggleKanaAlphabet)
        // フォーカスは欄に残したまま、キーボードだけ閉じる。次の開始より前に覚えていること
        controller.onFinishInputView()
        assertTrue(settings.startsInAlphabet)
    }

    @Test
    fun finishingTheFieldAloneRemembersTheLanguage() {
        controller.onStartInput(field(), restarting = false)
        controller.onAction(KeyAction.ToggleKanaAlphabet)
        controller.onFinishInput()
        assertTrue(settings.startsInAlphabet)
    }

    @Test
    fun theMemorySurvivesANewController() {
        controller.onStartInput(field(), restarting = false)
        controller.onAction(KeyAction.ToggleKanaAlphabet)
        close()
        // IME の作り直し（端末の再起動など）を、同じ設定を読む新しい controller で模す
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val fresh = KeyboardController(scope, Settings(context), FakeEditor(), FakeHost(), ClipboardRepository(context, scope, settings), FakeVoice())
        fresh.onStartInput(field(id = 2), restarting = false)
        assertTrue(Faces.isAlphabet(fresh.state.value.textFace))
    }

    @Test
    fun restartingTheSameFieldKeepsTheFaceTheUserChose() {
        // パスワード欄は英字で始まる。日本語に切り替えた後、同じ欄の restartInput で英字に戻さない
        val password = field(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        controller.onStartInput(password, restarting = false)
        assertTrue(Faces.isAlphabet(textFace))
        controller.onAction(KeyAction.ToggleKanaAlphabet)
        controller.onStartInput(password, restarting = true)
        assertFalse(Faces.isAlphabet(textFace))
    }

    @Test
    fun restartWithoutFinishKeepsTheLanguageJustChosen() {
        settings.startsInAlphabet = true
        controller.onStartInput(field(), restarting = false)
        controller.onAction(KeyAction.ToggleKanaAlphabet)
        // 画面の回転などで、終了の通知なしにビューが作り直される
        controller.onStartInput(field(), restarting = false)
        assertFalse(Faces.isAlphabet(textFace))
        // 同じ欄が Enter の動作を変えて restartInput した場合も同じ
        controller.onStartInput(field(imeOptions = EditorInfo.IME_ACTION_DONE), restarting = true)
        assertFalse(Faces.isAlphabet(textFace))
    }

    @Test
    fun fieldsThatDecideTheLanguageDoNotChangeTheMemory() {
        for (type in listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_CLASS_NUMBER,
        )) {
            // 覚えている日英と逆の言語で閉じても、覚えた値は変わらない（両方の向きで確かめる）
            for (remembered in listOf(true, false)) {
                settings.startsInAlphabet = remembered
                controller.onStartInput(field(type), restarting = false)
                if (Faces.isAlphabet(textFace) == remembered) controller.onAction(KeyAction.ToggleKanaAlphabet)
                assertEquals(!remembered, Faces.isAlphabet(textFace))
                close()
                assertEquals("$type $remembered", remembered, settings.startsInAlphabet)
            }
        }
    }

    @Test
    fun closingOnTheSymbolFaceRemembersItsLanguage() {
        controller.onStartInput(field(), restarting = false)
        controller.onAction(KeyAction.ToggleKanaAlphabet)
        controller.onAction(KeyAction.ToggleSymbols)
        close()
        assertTrue(settings.startsInAlphabet)
    }

    @Test
    fun spaceIsFullWidthOnTheFullWidthSymbolFace() {
        controller.onStartInput(field(), restarting = false)
        controller.onAction(KeyAction.ToggleSymbols)
        controller.onAction(KeyAction.Space)
        // 英字に切り替えると、記号の面のまま半角に戻る
        controller.onAction(KeyAction.ToggleKanaAlphabet)
        controller.onAction(KeyAction.Space)
        assertEquals(listOf("　", " "), editor.committed)
    }

    @Test
    fun spaceOnTheKanaFaceFollowsItsOwnSetting() {
        controller.onStartInput(field(), restarting = false)
        controller.onAction(KeyAction.Space)
        settings.fullWidthSpace = true
        controller.onAction(KeyAction.Space)
        assertEquals(listOf(" ", "　"), editor.committed)
    }

    @Test
    fun spaceStaysHalfWidthWhereTextIsEnteredAsIs() {
        // パスワード欄では記号を全角にしないので、空白も半角のまま
        controller.onStartInput(field(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD), restarting = false)
        controller.onAction(KeyAction.ToggleKanaAlphabet)
        controller.onAction(KeyAction.ToggleSymbols)
        controller.onAction(KeyAction.Space)
        assertEquals(listOf(" "), editor.committed)
    }

    @Test
    fun fullWidthSymbolsOffKeepsTheSymbolFaceSpaceHalfWidth() {
        settings.fullWidthSymbols = false
        controller.onStartInput(field(), restarting = false)
        controller.onAction(KeyAction.ToggleSymbols)
        controller.onAction(KeyAction.Space)
        assertEquals(listOf(" "), editor.committed)
    }
}

private class FakeEditor : EditorBridge {
    val committed = mutableListOf<String>()
    override fun commitText(text: String) {
        committed += text
    }
    override fun setPreedit(preedit: Preedit) = Unit
    override fun batchEdit(block: () -> Unit) = block()
    override fun finishComposing() = Unit
    override fun textBeforeCursor(length: Int): CharSequence? = ""
    override fun deleteBackward() = Unit
    override fun sendEnter() = Unit
    override fun moveCursor(delta: Int) = Unit
    override fun sendNavigationKey(keyCode: Int, select: Boolean) = Unit
    override fun performContextMenuAction(id: Int) = Unit
    override fun commitImage(uri: Uri, mimeType: String) = false
}

private class FakeHost : ImeHost {
    override fun openSettings() = Unit
    override fun requestMicPermission() = Unit
    override fun switchInputMethod() = Unit
    override fun hideKeyboard() = Unit
    override fun showMessage(message: String) = Unit
}

private class FakeVoice : VoiceRecognizer {
    override val hasPermission = false
    override val isOnDevice = false
    override fun start(listener: VoiceListener) = Unit
    override fun stop() = Unit
    override fun cancel() = Unit
}
