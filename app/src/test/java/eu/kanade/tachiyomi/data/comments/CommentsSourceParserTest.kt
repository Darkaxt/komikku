package eu.kanade.tachiyomi.data.comments

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class CommentsSourceParserTest {

    @Test
    fun `parses relative and full WEBTOON URLs for originals and canvas`() {
        CommentsSourceParser.parse(
            "/en/fantasy/secret-tower/list?title_no=95",
            "/en/fantasy/secret-tower/episode-1/viewer?title_no=95&episode_no=1",
        ) shouldBe CommentSource(site = "webtoon", series = "95", edition = "en", chapter = "1")

        CommentsSourceParser.parse(
            "https://www.webtoons.com/en/canvas/my-comic/list?title_no=12345",
            "https://m.webtoons.com/en/canvas/my-comic/ep-4/viewer?title_no=12345&episode_no=4",
        ) shouldBe CommentSource(site = "webtoon", series = "12345", edition = "en-canvas", chapter = "4")

        CommentsSourceParser.parse(
            "/zh-hant/challenge/old-comic/list?title_no=77",
        ) shouldBe CommentSource(site = "webtoon", series = "77", edition = "zh-hant-canvas", chapter = null)
    }

    @Test
    fun `parses relative and full Tapas URLs`() {
        CommentsSourceParser.parse(
            "/series/secret-tower/info",
            "/episode/987654",
        ) shouldBe CommentSource(site = "tapas", series = "secret-tower", edition = "", chapter = "987654")

        CommentsSourceParser.parse(
            "https://tapas.io/series/another_title",
            "https://www.tapas.io/series/another_title/episode/12345",
        ) shouldBe CommentSource(site = "tapas", series = "another_title", edition = "", chapter = "12345")
    }

    @Test
    fun `parses relative and full MangaDex URLs`() {
        val mangaUuid = "12345678-1234-1234-1234-123456789abc"
        val chapterUuid = "abcdef12-3456-7890-abcd-ef1234567890"

        CommentsSourceParser.parse(
            "/manga/$mangaUuid",
            "/chapter/$chapterUuid",
        ) shouldBe CommentSource(site = "mangadex", series = mangaUuid, edition = "", chapter = chapterUuid)

        CommentsSourceParser.parse(
            "https://mangadex.org/title/$mangaUuid/secret-tower",
            "https://mangadex.org/chapter/$chapterUuid",
        ) shouldBe CommentSource(site = "mangadex", series = mangaUuid, edition = "", chapter = chapterUuid)
    }

    @Test
    fun `returns null for unknown hosts or invalid ids`() {
        CommentsSourceParser.parse("https://unknown.example.test/series/foo").shouldBeNull()
        CommentsSourceParser.parse("/en/fantasy/foo/list?title_no=0").shouldBeNull()
        CommentsSourceParser.parse("/manga/not-a-uuid").shouldBeNull()
        CommentsSourceParser.parse("").shouldBeNull()
    }
}
