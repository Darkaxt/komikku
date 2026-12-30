package eu.kanade.presentation.comments

import androidx.compose.ui.unit.LayoutDirection
import eu.kanade.tachiyomi.data.comments.CommentOrder
import eu.kanade.tachiyomi.data.comments.CommentSiteState.Result
import eu.kanade.tachiyomi.data.comments.CommentSpan
import eu.kanade.tachiyomi.data.comments.CommentsState
import eu.kanade.tachiyomi.data.comments.CommentsState.Phase
import eu.kanade.tachiyomi.data.comments.Episode
import eu.kanade.tachiyomi.data.comments.Translation
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class CommentsRulesTest {
    private val first = CommentSpan.Hidden(1, listOf(words("the king falls")))
    private val second = CommentSpan.Hidden(2, listOf(words("his son rules")))

    @Test
    fun `only the uncovered one of two passages has its words`() {
        partsOf(listOf(words("Once "), first, words(" and "), second), uncovered = setOf(2)) shouldContainExactly
            listOf(
                TextPart.Words(listOf(words("Once "))),
                TextPart.Covered(1),
                TextPart.Words(listOf(words(" and "), words("his son rules"))),
            )
    }

    @Test
    fun `an uncovered passage without translation shows the original`() {
        val translated = listOf(words("Einmal "), CommentSpan.Hidden(1, emptyList()))
        val originals = hiddenPassages(listOf(block(words("Once "), first)))
        partsOf(translated, setOf(1), originals) shouldContainExactly
            listOf(TextPart.Words(listOf(words("Einmal "), words("the king falls"))))
    }

    @Test
    fun `a passage inside an uncovered one stays covered`() {
        val outer = CommentSpan.Hidden(1, listOf(words("outer "), second))
        partsOf(listOf(outer), setOf(1)) shouldContainExactly
            listOf(TextPart.Words(listOf(words("outer "))), TextPart.Covered(2))
    }

    @Test
    fun `a preview has marks instead of passages and pictures`() {
        previewOf(listOf(block(words("Once "), first), block(CommentSpan.Picture)), "[hidden]", "[picture]") shouldBe
            "Once [hidden]\n[picture]"
    }

    @Test
    fun `direction comes from the first letter that has one`() {
        directionOf("123 – שלום abc") shouldBe LayoutDirection.Rtl
        directionOf("… hello שלום") shouldBe LayoutDirection.Ltr
        directionOf("123 !") shouldBe null
    }

    @Test
    fun `the original stays until a translation has text`() {
        val comment = comment("1")
        shownText(comment, Translation.Running) shouldBe comment.text
        shownText(comment, Translation.Done("ko", emptyList())) shouldBe comment.text
        shownText(comment, Translation.Done("ko", listOf(block(words("New"))))) shouldBe listOf(block(words("New")))
    }

    @Test
    fun `each state has its line`() {
        noticesOf(CommentsState()).shouldBeEmpty()
        noticesOf(done()) shouldContainExactly listOf(CommentsNotice.NoComments)
        noticesOf(done(sites = listOf(siteState(Result.EMPTY)))) shouldContainExactly listOf(CommentsNotice.NoComments)
        noticesOf(done(sites = listOf(siteState(Result.FAILED)))) shouldContainExactly
            listOf(CommentsNotice.SiteUnreachable("Toons"))
        noticesOf(done(sites = listOf(siteState(Result.PENDING)))) shouldContainExactly
            listOf(CommentsNotice.NoAnswerYet("Toons"))
        noticesOf(done(sites = listOf(siteState(Result.NO_CHAPTER, pickFrom)))) shouldContainExactly
            listOf(CommentsNotice.NoChapter("Toons", pickFrom))
        noticesOf(CommentsState(phase = Phase.OFFLINE)) shouldContainExactly listOf(CommentsNotice.Offline)
        noticesOf(CommentsState(phase = Phase.UNREACHABLE)) shouldContainExactly
            listOf(CommentsNotice.ServerUnreachable)
        noticesOf(CommentsState(sites = listOf(siteState(Result.PENDING)), phase = Phase.PARTIAL)).shouldBeEmpty()
    }

    @Test
    fun `a choice has a line of its own only where no comments bring it`() {
        val other = pickFrom.copy(edition = "fr")
        val chosen = listOf(CommentsNotice.Chosen("Toons", pickFrom))
        listOf(Result.EMPTY, Result.FAILED, Result.NO_CHAPTER, Result.PENDING, Result.OK).forEach {
            choicesWithoutGroup(done(sites = listOf(siteState(it, picked = pickFrom)))) shouldContainExactly chosen
        }
        val sites = listOf(siteState(Result.OK, picked = pickFrom))
        choicesWithoutGroup(CommentsState(sites = sites, phase = Phase.OFFLINE)) shouldContainExactly chosen
        choicesWithoutGroup(CommentsState(sites = sites, phase = Phase.UNREACHABLE)) shouldContainExactly chosen
        choicesWithoutGroup(done(group("toons:en", emptyList()), sites = sites)) shouldContainExactly chosen
        choicesWithoutGroup(done(group("toons:en", emptyList(), picked = pickFrom), sites = sites)).shouldBeEmpty()

        // Still being asked: the choice may come with comments in a moment
        val pending = CommentsState(sites = listOf(siteState(Result.PENDING, picked = pickFrom)), phase = Phase.PARTIAL)
        choicesWithoutGroup(pending).shouldBeEmpty()

        noticesOf(done(sites = listOf(siteState(Result.NO_CHAPTER, pickFrom, picked = pickFrom)))) shouldContainExactly
            listOf(CommentsNotice.NoChapter("Toons", null))
        noticesOf(done(sites = listOf(siteState(Result.NO_CHAPTER, other, picked = pickFrom)))) shouldContainExactly
            listOf(CommentsNotice.NoChapter("Toons", other))
    }

    @Test
    fun `replies stand below their comment and a circle of replies ends`() {
        val loop = comment("a", replies = 1)
        val list = CommentList(
            order = CommentOrder.BEST,
            items = listOf(loop, comment("b")),
            next = null,
            replies = mapOf("a" to ReplyList(items = listOf(loop), next = "more")),
        )
        rowsOf("g", list).map { it.key to it.depth } shouldContainExactly
            listOf("g/a" to 0, "g/a/a" to 1, "g/a/end" to 1, "g/b" to 0)
    }

    @Test
    fun `an episode's number is added only where its name lacks it`() {
        fun name(number: Double?, name: String) = episodeName(Episode("e", number, name, null))
        name(2.0, "Episode 2") shouldBe "Episode 2"
        name(2.0, "Ep. 002 - The king") shouldBe "Ep. 002 - The king"
        name(2.0, "Episode 12") shouldBe "2 · Episode 12"
        name(1.5, "Side story") shouldBe "1.5 · Side story"
        name(1.0, "Chapter 1.5") shouldBe "1 · Chapter 1.5"
        name(null, "Prologue") shouldBe "Prologue"
        name(3.0, "") shouldBe "3"
    }
}
