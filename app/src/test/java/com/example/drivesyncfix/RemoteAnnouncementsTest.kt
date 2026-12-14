package com.example.drivesyncfix

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RemoteAnnouncementsTest {
    private fun notice() = JSONObject("""{"enabled":true,"id":"notice-1","title":"Update","message":"Verify your backup","minVersionCode":5,"maxVersionCode":6,"updateUrl":"https://github.com/adityakumar027/Sync-Drive/releases/latest"}""")

    @Test fun onlyShowsEnabledNoticesInVersionRange() {
        assertNotNull(RemoteAnnouncements.parse(notice(), 5))
        assertNotNull(RemoteAnnouncements.parse(notice(), 6))
        assertNull(RemoteAnnouncements.parse(notice(), 4))
        assertNull(RemoteAnnouncements.parse(notice(), 7))
        assertNull(RemoteAnnouncements.parse(notice().put("enabled", false), 5))
    }

    @Test fun incompleteNoticeIsIgnored() {
        assertNull(RemoteAnnouncements.parse(notice().put("id", ""), 5))
        assertNull(RemoteAnnouncements.parse(notice().put("message", " "), 5))
    }

    @Test fun updateLinksStayOnThisRepositoryReleasePages() {
        assertTrue(RemoteAnnouncements.isReleaseUrl("https://github.com/adityakumar027/Sync-Drive/releases/latest"))
        for (url in listOf("http://github.com/adityakumar027/Sync-Drive/releases/latest",
            "https://github.com.evil.test/adityakumar027/Sync-Drive/releases/latest",
            "https://github.com/another/repository/releases/latest", "intent://install",
            "https://github.com/adityakumar027/Sync-Drive/releases-evil", "https://evil@github.com/adityakumar027/Sync-Drive/releases")) {
            assertFalse(url, RemoteAnnouncements.isReleaseUrl(url))
        }
        assertNull(RemoteAnnouncements.parse(notice().put("updateUrl", "https://evil.test"), 5)?.updateUrl)
    }
}
