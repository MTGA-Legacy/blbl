package blbl.cat3399.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkUpdaterChangelogTest {
    @Test
    fun parseChangelog_should_use_first_version_section() {
        val update =
            ApkUpdater.parseChangelog(
                """
                # CHANGELOG

                ## 0.2.0 - 2026-05-01

                ### 修复

                - 修复启动检查。

                ## 0.1.9

                - 旧版本内容。
                """.trimIndent(),
            )

        assertEquals("0.2.0", update.versionName)
        assertTrue(update.changelog.contains("修复启动检查"))
        assertFalse(update.changelog.contains("旧版本内容"))
    }

    @Test
    fun parseChangelog_should_accept_bracketed_v_prefix() {
        val update =
            ApkUpdater.parseChangelog(
                """
                # CHANGELOG

                ## [v0.3.1]

                - 新版本。
                """.trimIndent(),
            )

        assertEquals("0.3.1", update.versionName)
        assertTrue(update.changelog.contains("新版本"))
    }

    @Test
    fun testUpdate_should_display_commit_and_compare_build_code() {
        val update =
            ApkUpdater.RemoteUpdate(
                versionName = "0.1.29-api19-test.38-2a535ab",
                changelog = "测试构建",
                channel = ApkUpdater.UpdateChannel.TEST,
                versionCode = 1029038,
                testBuildNumber = 38,
                commit = "2a535abab75bcb3440fb29b113b838817074db83",
            )

        assertEquals("0.1.29-api19-test.38-2a535ab", update.versionName)
        assertEquals("2a535abab75bcb3440fb29b113b838817074db83", update.commit)
        assertEquals("0.1.29-api19-test.38-2a535ab（测试构建 #38 · 2a535ab）", update.displayVersionName)
        assertTrue(ApkUpdater.isRemoteNewer(update, "0.1.29-api19-kitkat", 1029037))
        assertFalse(ApkUpdater.isRemoteNewer(update, "0.1.29-api19-kitkat", 1029038))
    }
}
