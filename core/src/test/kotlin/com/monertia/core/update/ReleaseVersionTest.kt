package com.monertia.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseVersionTest {

    @Test
    fun parsesStandardAndPrefixedVersions() {
        assertEquals(ReleaseVersion(0, 13, 7), ReleaseVersion.parse("v0.13.7"))
        assertEquals(ReleaseVersion(1, 2, 3), ReleaseVersion.parse("1.2.3"))
        assertEquals(
            ReleaseVersion(0, 13, 7, listOf("m13", "fix")),
            ReleaseVersion.parse("0.13.7-m13-fix")
        )
        assertEquals(ReleaseVersion(2, 0, 0), ReleaseVersion.parse("V2.0.0+build.42"))
        assertNull(ReleaseVersion.parse(""))
        assertNull(ReleaseVersion.parse("release-latest"))
        assertNull(ReleaseVersion.parse("0.13"))
    }

    @Test
    fun comparesFormalReleasesProperly() {
        assertTrue(ReleaseVersion.isNewerFormalRelease("0.13.7-m13-fix", "v0.13.8"))
        assertTrue(ReleaseVersion.isNewerFormalRelease("0.13.7-m13-fix", "v0.14.0"))
        assertTrue(ReleaseVersion.isNewerFormalRelease("0.13.7-m13-fix", "v1.0.0"))
        // Formal 0.13.7 > suffixed 0.13.7-m13-fix per SemVer 2.0
        assertTrue(ReleaseVersion.isNewerFormalRelease("0.13.7-m13-fix", "v0.13.7"))
        assertFalse(ReleaseVersion.isNewerFormalRelease("0.13.7-m13-fix", "v0.13.6"))
        assertFalse(ReleaseVersion.isNewerFormalRelease("0.13.7", "v0.13.7"))
        assertFalse(ReleaseVersion.isNewerFormalRelease("0.13.7", "v0.13.7-beta.1"))
    }

    @Test
    fun ignoresDraftAndPreReleaseCandidates() {
        assertFalse(
            ReleaseVersion.isNewerFormalRelease("0.13.7-m13-fix", "v0.14.0", isDraft = true)
        )
        assertFalse(
            ReleaseVersion.isNewerFormalRelease("0.13.7-m13-fix", "v0.14.0-rc.1", isPreRelease = true)
        )
        assertFalse(ReleaseVersion.isNewerFormalRelease("0.13.7-m13-fix", "invalid-tag"))
    }
}
