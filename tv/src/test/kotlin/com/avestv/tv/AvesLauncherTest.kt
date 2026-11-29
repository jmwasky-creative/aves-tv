package com.avestv.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AvesLauncherTest {

    @Test
    fun primaryPackageWinsWhenMultipleVariantsExist() {
        val started = mutableListOf<String>()
        val result = AvesLauncher.launch(
            resolveLaunchIntent = { pkg -> if (pkg == "deckers.thibault.aves" || pkg == "deckers.thibault.aves.libre") pkg else null },
            resolveLeanbackIntent = { null },
            start = { started.add(it) },
        )

        assertEquals(AvesLauncher.LaunchResult.Launched("deckers.thibault.aves", usedLeanback = false), result)
        assertEquals(listOf("deckers.thibault.aves"), started)
    }

    @Test
    fun fallsBackToLibreVariantWhenPrimaryMissing() {
        val started = mutableListOf<String>()
        val result = AvesLauncher.launch(
            resolveLaunchIntent = { pkg -> if (pkg == "deckers.thibault.aves.libre") pkg else null },
            resolveLeanbackIntent = { null },
            start = { started.add(it) },
        )

        assertEquals(AvesLauncher.LaunchResult.Launched("deckers.thibault.aves.libre", usedLeanback = false), result)
        assertEquals(listOf("deckers.thibault.aves.libre"), started)
    }

    @Test
    fun usesLeanbackIntentWhenNormalLaunchIntentIsNull() {
        val started = mutableListOf<String>()
        val result = AvesLauncher.launch(
            resolveLaunchIntent = { null },
            resolveLeanbackIntent = { pkg -> if (pkg == "deckers.thibault.aves.libre") "leanback:$pkg" else null },
            start = { started.add(it) },
        )

        assertEquals(AvesLauncher.LaunchResult.Launched("deckers.thibault.aves.libre", usedLeanback = true), result)
        assertEquals(listOf("leanback:deckers.thibault.aves.libre"), started)
    }

    @Test
    fun fallsBackToIzzyHuaweiAndDebugVariants() {
        for (variant in listOf("deckers.thibault.aves.izzy", "deckers.thibault.aves.huawei", "deckers.thibault.aves.debug")) {
            val result = AvesLauncher.launch(
                resolveLaunchIntent = { pkg -> if (pkg == variant) pkg else null },
                resolveLeanbackIntent = { null },
                start = {},
            )
            assertEquals(AvesLauncher.LaunchResult.Launched(variant, usedLeanback = false), result)
        }
    }

    @Test
    fun returnsNotInstalledWhenNoCandidateFound() {
        val result = AvesLauncher.launch<String>(
            resolveLaunchIntent = { null },
            resolveLeanbackIntent = { null },
            start = {},
        )

        assertTrue(result is AvesLauncher.LaunchResult.NotInstalled)
        assertEquals(AvesLauncher.NOT_INSTALLED_MESSAGE, (result as AvesLauncher.LaunchResult.NotInstalled).message)
    }

    @Test
    fun returnsFailedWhenStartThrows() {
        val error = IllegalStateException("ActivityNotFound")
        val result = AvesLauncher.launch(
            resolveLaunchIntent = { pkg -> if (pkg == "deckers.thibault.aves") pkg else null },
            resolveLeanbackIntent = { null },
            start = { throw error },
        )

        assertTrue(result is AvesLauncher.LaunchResult.Failed)
        val failed = result as AvesLauncher.LaunchResult.Failed
        assertEquals("deckers.thibault.aves", failed.packageName)
        assertEquals(error, failed.cause)
        assertTrue(failed.message.contains("ActivityNotFound"))
    }

    @Test
    fun normalizeAlbumPathStripsTrailingSeparators() {
        assertEquals(
            "/storage/emulated/0/Pictures/TVAlbums/家庭相册",
            AvesLauncher.normalizeAlbumPath("  /storage/emulated/0/Pictures/TVAlbums/家庭相册/// "),
        )
    }

    @Test
    fun buildAlbumFilterJsonFormatsAndEscapesProperly() {
        assertEquals(
            """{"type":"album","album":"/storage/emulated/0/Pictures/TVAlbums/家庭相册"}""",
            AvesLauncher.buildAlbumFilterJson("/storage/emulated/0/Pictures/TVAlbums/家庭相册/"),
        )
        assertEquals(
            """{"type":"album","album":"/tmp/a\"b\\c"}""",
            AvesLauncher.buildAlbumFilterJson("""/tmp/a"b\c/"""),
        )
    }

    @Test
    fun launchPropagatesNormalizedTargetAlbumPath() {
        val result = AvesLauncher.launch(
            targetAlbumPath = "/storage/emulated/0/Pictures/TVAlbums/家庭相册/",
            resolveLaunchIntent = { pkg -> if (pkg == "deckers.thibault.aves.libre") pkg else null },
            resolveLeanbackIntent = { null },
            start = {},
        )

        assertEquals(
            AvesLauncher.LaunchResult.Launched(
                packageName = "deckers.thibault.aves.libre",
                usedLeanback = false,
                targetAlbumPath = "/storage/emulated/0/Pictures/TVAlbums/家庭相册",
            ),
            result,
        )
    }
}
