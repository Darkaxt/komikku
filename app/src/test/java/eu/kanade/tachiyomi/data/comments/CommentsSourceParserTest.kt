package eu.kanade.tachiyomi.data.comments

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class CommentsSourceParserTest {

    @Test
    fun `parses relative WEBTOON URLs only when sourceBaseUrl is WEBTOON`() {
        CommentsSourceParser.parse(
            "/en/fantasy/secret-tower/list?title_no=95",
            "/en/fantasy/secret-tower/episode-1/viewer?title_no=95&episode_no=1",
            sourceBaseUrl = "https://www.webtoons.com",
        ) shouldBe CommentSource(site = "webtoon", series = "95", edition = "en", chapter = "1")

        // Stub / uninstalled source (null) or unrelated source must not match relative URL
        CommentsSourceParser.parse(
            "/en/fantasy/secret-tower/list?title_no=95",
            sourceBaseUrl = null,
        ).shouldBeNull()

        CommentsSourceParser.parse(
            "/en/fantasy/secret-tower/list?title_no=95",
            sourceBaseUrl = "https://other.example.test",
        ).shouldBeNull()

        // Full URL matches by its own host even without sourceBaseUrl
        CommentsSourceParser.parse(
            "https://www.webtoons.com/en/canvas/my-comic/list?title_no=12345",
            "https://m.webtoons.com/en/canvas/my-comic/ep-4/viewer?title_no=12345&episode_no=4",
        ) shouldBe CommentSource(site = "webtoon", series = "12345", edition = "en-canvas", chapter = "4")

        CommentsSourceParser.parse(
            "/zh-hant/challenge/old-comic/list?title_no=77",
            sourceBaseUrl = "https://m.webtoons.com",
        ) shouldBe CommentSource(site = "webtoon", series = "77", edition = "zh-hant-canvas", chapter = null)
    }

    @Test
    fun `parses relative Tapas URLs only when sourceBaseUrl is Tapas`() {
        CommentsSourceParser.parse(
            "/series/secret-tower/info",
            "/episode/987654",
            sourceBaseUrl = "https://tapas.io",
        ) shouldBe CommentSource(site = "tapas", series = "secret-tower", edition = "", chapter = "987654")

        // Unrelated source using /series/some-name must NOT be mistaken for Tapas (Item 2)
        CommentsSourceParser.parse(
            "/series/some-name",
            sourceBaseUrl = "https://unrelated-scans.example.test",
        ).shouldBeNull()

        CommentsSourceParser.parse(
            "/series/some-name",
            sourceBaseUrl = null,
        ).shouldBeNull()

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
            sourceBaseUrl = "https://mangadex.org",
        ) shouldBe CommentSource(site = "mangadex", series = mangaUuid, edition = "", chapter = chapterUuid)

        CommentsSourceParser.parse(
            "/manga/$mangaUuid",
            sourceBaseUrl = null,
        ).shouldBeNull()

        CommentsSourceParser.parse(
            "https://mangadex.org/title/$mangaUuid/secret-tower",
            "https://mangadex.org/chapter/$chapterUuid",
        ) shouldBe CommentSource(site = "mangadex", series = mangaUuid, edition = "", chapter = chapterUuid)
    }

    @Test
    fun `returns null for unknown hosts or invalid ids`() {
        CommentsSourceParser.parse("https://unknown.example.test/series/foo").shouldBeNull()
        CommentsSourceParser.parse("/en/fantasy/foo/list?title_no=0", sourceBaseUrl = "https://www.webtoons.com").shouldBeNull()
        CommentsSourceParser.parse("/manga/not-a-uuid", sourceBaseUrl = "https://mangadex.org").shouldBeNull()
        CommentsSourceParser.parse("").shouldBeNull()
    }
}
