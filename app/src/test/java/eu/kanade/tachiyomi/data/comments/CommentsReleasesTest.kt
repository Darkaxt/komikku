package eu.kanade.tachiyomi.data.comments

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.io.File

class CommentsReleasesTest {

    @Test
    fun `those in the target language come first, then by number of chapters`() {
        val example = File("src/test/resources/comments/episodes_with_releases.json").readText()
        val answer = Json.parseToJsonElement(example).jsonObject.getValue("answer")
        val releases = CommentsDecoder.decodeEpisodes(answer).releases

        namesOf(releases, "fr") shouldBe listOf("fr · Equipe", "en · Tower Scans")
        namesOf(releases, "en") shouldBe listOf("en · Tower Scans", "fr · Equipe")
        namesOf(releases, "de") shouldBe listOf("en · Tower Scans", "fr · Equipe")

        val many = listOf(Release("en · A", 90), Release("fr · B", 3), Release("en · C", 99), Release("fr · D", 40))
        namesOf(many, "fr") shouldBe listOf("fr · D", "fr · B", "en · C", "en · A")
    }

    @Test
    fun `a region is the same language, the two ways to write Chinese are not`() {
        val releases = listOf(
            Release("en · A", 9),
            Release("zh · B", 5),
            Release("zh-hk · C", 4),
            Release("pt-br · D", 3),
        )
        namesOf(releases, "zh-Hans").first() shouldBe "zh · B"
        namesOf(releases, "zh-Hant").first() shouldBe "zh-hk · C"
        namesOf(releases, "zh-TW").first() shouldBe "zh-hk · C"
        namesOf(releases, "pt").first() shouldBe "pt-br · D"
        namesOf(releases, "pt-PT").first() shouldBe "pt-br · D"
    }

    private fun namesOf(releases: List<Release>, target: String) = CommentsReleases.sorted(releases, target).map { it.name }
}
