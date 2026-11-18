package eu.kanade.tachiyomi.ui.browse.extension.novel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OfficialCatalogArtifactOriginTest {
    @Test
    fun `direct install accepts the published immutable official artifact origin`() {
        assertEquals("https://raw.githubusercontent.com/", officialCatalogArtifactOrigin(OFFICIAL_ARTIFACT))
    }

    @Test
    fun `catalog cannot authorize download from a different host or repository`() {
        listOf(
            OFFICIAL_ARTIFACT.replace("raw.githubusercontent.com", "other.example"),
            OFFICIAL_ARTIFACT.replace("Daimei-Extensions", "OtherOrg"),
            OFFICIAL_ARTIFACT.replace("extensions-repo", "another-repo"),
            OFFICIAL_ARTIFACT.replace("3522dc91256f8ebf20b87cedf200bcaafffd556d", "main"),
            OFFICIAL_ARTIFACT.replace("https://", "http://"),
            OFFICIAL_ARTIFACT.replace("raw.githubusercontent.com", "raw.githubusercontent.com:444"),
            "$OFFICIAL_ARTIFACT?download=true",
        ).forEach { assertNull(officialCatalogArtifactOrigin(it), it) }
    }

    companion object {
        private const val OFFICIAL_ARTIFACT =
            "https://raw.githubusercontent.com/Daimei-Extensions/extensions-repo/" +
                "3522dc91256f8ebf20b87cedf200bcaafffd556d/distribution/official/s39/beta1/matchanovels-v1.0.2.apk"
    }
}
