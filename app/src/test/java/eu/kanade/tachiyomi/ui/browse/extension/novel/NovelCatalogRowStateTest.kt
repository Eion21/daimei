package eu.kanade.tachiyomi.ui.browse.extension.novel

import eu.kanade.tachiyomi.extension.novel.NovelDistributionCatalogCodec
import eu.kanade.tachiyomi.extension.novel.NovelInstalledPackageFacts
import eu.kanade.tachiyomi.extension.novel.NovelInstalledRead
import eu.kanade.tachiyomi.extension.novel.NovelPackageSigners
import eu.kanade.tachiyomi.extension.novel.NovelSignerObservation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NovelCatalogRowStateTest {
    private val pkg = "app.novel.extension.example"
    private val signer = "a".repeat(64)
    private val entry = NovelDistributionCatalogCodec.decode(
        """{"protocol":"daimei-novel-distribution","schemaVersion":2,"repository":"test","extensions":[
           {"packageName":"$pkg","longVersionCode":2,"versionName":"2","novelApi":"1.1",
            "entryClasses":["$pkg.Source"],"minSdk":26,
            "artifact":{"url":"https://catalog.example/extension.apk","size":1,"sha256":"$signer"},
            "currentSigners":["$signer"]}]}""".byteInputStream(),
    ).entries.single()

    @Test
    fun `installed and update require fresh matching shared package facts`() {
        assertEquals(NovelCatalogRowState.AVAILABLE, catalogRowState(entry, NovelInstalledRead.Absent))
        assertEquals(NovelCatalogRowState.INSTALLED, catalogRowState(entry, observed(2)))
        assertEquals(NovelCatalogRowState.INSTALLED, catalogRowState(entry, observed(3)))
        assertEquals(NovelCatalogRowState.UPDATE, catalogRowState(entry, observed(1)))
    }

    @Test
    fun `unknown private or incompatible identities never advertise an action`() {
        listOf(null, NovelInstalledRead.Unavailable, NovelInstalledRead.Private(pkg), observed(1, "b".repeat(64)))
            .forEach { assertEquals(NovelCatalogRowState.BLOCKED, catalogRowState(entry, it)) }
    }

    private fun observed(version: Long, certificate: String = signer) = NovelInstalledRead.Present(
        NovelInstalledPackageFacts(
            pkg, version, "$version", NovelPackageSigners(NovelSignerObservation.MODERN_COMPLETE, setOf(certificate)),
        ),
    )
}
