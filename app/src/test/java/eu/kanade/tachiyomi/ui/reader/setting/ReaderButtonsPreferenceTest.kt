package eu.kanade.tachiyomi.ui.reader.setting

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference

class ReaderButtonsPreferenceTest {

    private val stored = StoredButtons(ReaderBottomButton.BUTTONS_DEFAULTS)
    private val buttons = ReaderButtonsPreference(stored)
    private val comments = ReaderBottomButton.Comments.value

    @Test
    fun `the button is there without a choice and in a choice from before it existed`() = runTest {
        (comments in buttons.get()) shouldBe true
        stored.set(setOf("vc", "wb"))
        buttons.get() shouldBe setOf("vc", "wb", comments)
        buttons.changes().first() shouldBe setOf("vc", "wb", comments)
        // Reading it writes nothing
        stored.get() shouldBe setOf("vc", "wb")
    }

    @Test
    fun `a removed button stays away until it is chosen again`() = runTest {
        buttons.set(setOf("vc"))
        buttons.get() shouldBe setOf("vc")
        buttons.changes().first() shouldBe setOf("vc")
        // Another device or a restored backup has what was stored
        ReaderButtonsPreference(StoredButtons(stored.get())).get() shouldBe setOf("vc")

        buttons.set(setOf("vc", comments))
        buttons.get() shouldBe setOf("vc", comments)
    }

    @Test
    fun `a choice made while the button is not listed changes nothing about it`() {
        buttons.withoutListedComments().set(setOf("vc"))
        buttons.get() shouldBe setOf("vc", comments)

        buttons.set(setOf("vc"))
        buttons.withoutListedComments().set(setOf("wb"))
        buttons.get() shouldBe setOf("wb")
    }

    private class StoredButtons(private val default: Set<String>) : Preference<Set<String>> {
        private val value = MutableStateFlow(default)
        override fun key() = "buttons"
        override fun get() = value.value
        override fun set(value: Set<String>) {
            this.value.value = value
        }
        override fun isSet() = value.value != default
        override fun delete() = set(default)
        override fun defaultValue() = default
        override fun changes() = value
        override fun stateIn(scope: CoroutineScope) = value
    }
}
