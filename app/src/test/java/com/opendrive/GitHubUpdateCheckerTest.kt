package com.opendrive

import com.opendrive.update.GitHubUpdateChecker
import com.opendrive.update.GitHubUpdateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubUpdateCheckerTest {

    @Test
    fun versionComparisonHandlesPrefixesAndPatchVersions() {
        assertTrue(GitHubUpdateChecker.isNewerVersion("v1.2.0", "1.1.0"))
        assertTrue(GitHubUpdateChecker.isNewerVersion("1.1.1", "v1.1.0"))
        assertTrue(GitHubUpdateChecker.isNewerVersion("2.0", "1.9.9"))
        assertFalse(GitHubUpdateChecker.isNewerVersion("v1.1.0", "1.1.0"))
        assertFalse(GitHubUpdateChecker.isNewerVersion("1.0.9", "1.1.0"))
    }

    @Test
    fun parsesReleaseJsonWithApkAssetAndReleaseNotes() {
        val json = """
            {
              "tag_name": "v1.2.0",
              "name": "OpenDrive 1.2.0",
              "html_url": "https://github.com/aspxcts777/opendrive/releases/tag/v1.2.0",
              "body": "Improved wireless reliability",
              "assets": [
                {
                  "name": "OpenDrive-1.2.0-release.apk",
                  "browser_download_url": "https://github.com/aspxcts777/opendrive/releases/download/v1.2.0/OpenDrive-1.2.0-release.apk"
                }
              ]
            }
        """.trimIndent()

        val state = GitHubUpdateChecker.parseLatestReleaseResponse("1.1.0", json)
        assertTrue(state is GitHubUpdateState.UpdateAvailable)
        val avail = state as GitHubUpdateState.UpdateAvailable
        assertEquals("1.2.0", avail.latestVersion)
        assertEquals(
            "https://github.com/aspxcts777/opendrive/releases/download/v1.2.0/OpenDrive-1.2.0-release.apk",
            avail.apkDownloadUrl
        )
        assertEquals("Improved wireless reliability", avail.releaseNotes)
    }

    @Test
    fun parsesTagsJsonWhenNoReleasePublished() {
        val tagsJson = """[{"name": "v1.1.0"}]"""
        val state = GitHubUpdateChecker.parseTagsResponse("1.1.0", tagsJson)
        assertTrue(state is GitHubUpdateState.UpToDate)
    }
}
