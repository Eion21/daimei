package eu.kanade.tachiyomi.extension.novel

import eu.kanade.tachiyomi.extension.model.Extension
import mihon.domain.extension.model.ContentWarning
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NovelSourceConflictsTest {

    private fun ext(pkg: String) = Extension.Loaded(
        name = pkg, pkgName = pkg, versionName = "1", versionCode = 1, libVersion = 1.3, lang = "es",
        contentWarning = ContentWarning.SAFE, isShared = true, signatures = listOf("sig-$pkg"), pkgFactory = null,
        sources = emptyList(),
    )

    private fun settle(
        ids: Map<String, Set<String>>,
        owners: Map<String, String> = emptyMap(),
        reserved: Set<String> = emptySet(),
    ) = rejectNovelSourceConflicts(ids.keys.map(::ext), owners, reserved) { ids.getValue(it.pkgName) }

    private fun NovelSourceSettlement.refused() =
        rejected.associate { it.pkgName to (it.reason as Extension.NotLoaded.Reason.DuplicateSource).sourceId }

    @Test
    fun `distinct ids all load`() {
        val result = settle(mapOf("a" to setOf("matcha"), "b" to setOf("sky", "jabra")))

        assertEquals(listOf("a", "b"), result.loaded.map { it.pkgName })
        assertEquals(emptyMap<String, String>(), result.refused())
    }

    @Test
    fun `a newcomer cannot take an id its current owner holds`() {
        val result = settle(mapOf("genuine" to setOf("matcha"), "impostor" to setOf("matcha")), owners = mapOf("matcha" to "genuine"))

        assertEquals(listOf("genuine"), result.loaded.map { it.pkgName })
        assertEquals(mapOf("impostor" to "matcha"), result.refused())
    }

    @Test
    fun `with no owner every claimant is refused`() {
        val result = settle(mapOf("a" to setOf("matcha"), "b" to setOf("matcha"), "c" to setOf("sky")))

        assertEquals(listOf("c"), result.loaded.map { it.pkgName })
        assertEquals(mapOf("a" to "matcha", "b" to "matcha"), result.refused())
    }

    @Test
    fun `an id the app registers itself cannot be claimed`() {
        val result = settle(mapOf("a" to setOf("demo")), reserved = setOf("demo"))

        assertEquals(emptyList<String>(), result.loaded.map { it.pkgName })
        assertEquals(mapOf("a" to "demo"), result.refused())
    }

    @Test
    fun `an extension losing one of its ids is refused as a whole`() {
        val result = settle(
            mapOf("genuine" to setOf("matcha"), "bundle" to setOf("sky", "matcha")),
            owners = mapOf("matcha" to "genuine"),
        )

        assertEquals(listOf("genuine"), result.loaded.map { it.pkgName })
        assertEquals(mapOf("bundle" to "matcha"), result.refused())
        assertEquals(listOf("sig-bundle"), result.rejected.single().signatures)
    }

    @Test
    fun `an owner that is no longer installed does not protect anyone`() {
        val result = settle(mapOf("a" to setOf("matcha"), "b" to setOf("matcha")), owners = mapOf("matcha" to "gone"))

        assertEquals(emptyList<String>(), result.loaded.map { it.pkgName })
    }
}
