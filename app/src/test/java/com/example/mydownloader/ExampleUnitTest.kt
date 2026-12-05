package com.example.mydownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {

    @Test
    fun formatUtils_formatsBytesSpeedAndDuration() {
        assertEquals("512 B", FormatUtils.formatBytes(512))
        assertEquals("1.50 MB", FormatUtils.formatBytes(1572864))
        assertEquals("2.00 MB/s", FormatUtils.formatSpeed(2 * 1024 * 1024))
        assertEquals("01:35", FormatUtils.formatDuration(95))
        assertEquals("1:01:05", FormatUtils.formatDuration(3665))
    }

    @Test
    fun formatUtils_infersCategoriesGroupsAndBadges() {
        assertEquals(FileCategory.APK, FormatUtils.inferCategory("app-release.apk", null))
        assertEquals(FileCategory.VIDEO, FormatUtils.inferCategory("clip.mp4", "video/mp4"))
        assertEquals(FileCategory.AUDIO, FormatUtils.inferCategory("song.m4a", "audio/mp4"))
        assertEquals(FileCategory.DOCS, FormatUtils.inferCategory("manual.pdf", "application/pdf"))
        assertEquals(MediaGroup.MUSIC, FormatUtils.inferMediaGroup("track.mp3", "audio/mpeg"))
        assertEquals(MediaGroup.VIDEO, FormatUtils.inferMediaGroup("stream.m3u8", "application/vnd.apple.mpegurl"))
        assertEquals(MediaGroup.FILE, FormatUtils.inferMediaGroup("installer.apk", null))
        assertEquals("PDF", FormatUtils.badgeLabel(FileCategory.DOCS, "manual.pdf"))
        assertEquals("APK", FormatUtils.badgeLabel(FileCategory.APK, "app.apk"))
    }

    @Test
    fun linkAnalyzer_extractsYouTubeAndVimeoIds() {
        assertEquals("QWngKmoRrMY", LinkAnalyzer.extractYouTubeVideoId("https://youtu.be/QWngKmoRrMY?si=J3SmXdhfoNuvcKm9"))
        assertEquals("QWngKmoRrMY", LinkAnalyzer.extractYouTubeVideoId("Watch this video\n\u200Bhttps://youtu.be/QWngKmoRrMY?si=J3SmXdhfoNuvcKm9\uFEFF"))
        assertEquals("https://www.youtube.com/watch?v=QWngKmoRrMY", LinkAnalyzer.stripYouTubeTrackingParams("https://youtu.be/QWngKmoRrMY?si=J3SmXdhfoNuvcKm9"))
        assertFalse(LinkAnalyzer.isIncompleteYouTubeFragment("https://youtu.be/QWngKmoRrMY?si=J3SmXdhfoNuvcKm9"))
        assertEquals("dQw4w9WgXcQ", LinkAnalyzer.extractYouTubeVideoId("https://youtu.be/dQw4w9WgXcQ?si=J3SmXdhfoNuvcKm9"))
        assertEquals("dQw4w9WgXcQ", LinkAnalyzer.extractYouTubeVideoId("Watch this https://youtu.be/dQw4w9WgXcQ?si=abc"))
        assertEquals("dQw4w9WgXcQ", LinkAnalyzer.extractYouTubeVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&si=xyz"))
        assertEquals("dQw4w9WgXcQ", LinkAnalyzer.extractYouTubeVideoId("https://youtube.com/shorts/dQw4w9WgXcQ?feature=share"))
        assertEquals("dQw4w9WgXcQ", LinkAnalyzer.extractYouTubeVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=10s"))
        assertEquals("dQw4w9WgXcQ", LinkAnalyzer.extractYouTubeVideoId("https://www.youtube.com/watch?feature=share&v=dQw4w9WgXcQ&si=R8omJZyl9JwCiaoZ"))
        assertEquals("abcDEF12345", LinkAnalyzer.extractYouTubeVideoId("https://youtube.com/shorts/abcDEF12345?feature=share"))
        assertEquals("liveID_1234", LinkAnalyzer.extractYouTubeVideoId("https://www.youtube.com/live/liveID_1234?si=abc"))
        assertEquals("embedID1234", LinkAnalyzer.extractYouTubeVideoId("https://www.youtube.com/embed/embedID1234"))
        assertNull(LinkAnalyzer.extractYouTubeVideoId("https://youtu.be/g?si=J3SmXdhfoNuvcKm9"))
        assertTrue(LinkAnalyzer.isIncompleteYouTubeFragment("/g?si=J3SmXdhfoNuvcKm9"))
        assertFalse(LinkAnalyzer.isIncompleteYouTubeFragment("https://youtu.be/dQw4w9WgXcQ?si=J3SmXdhfoNuvcKm9"))
        assertNull(LinkAnalyzer.extractYouTubeVideoId("https://example.com/watch?v=dQw4w9WgXcQ"))

        assertEquals("76979871", LinkAnalyzer.extractVimeoVideoId("https://vimeo.com/76979871"))
        assertEquals("123456789", LinkAnalyzer.extractVimeoVideoId("https://player.vimeo.com/video/123456789?h=abc"))
        assertNull(LinkAnalyzer.extractVimeoVideoId("https://vimeo.com/channels/staffpicks"))

        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", LinkAnalyzer.stripYouTubeTrackingParams("https://youtu.be/dQw4w9WgXcQ?si=R8omJZyl9JwCiaoZ"))
        assertEquals("https://www.youtube.com/watch?v=abcDEF12345", LinkAnalyzer.stripYouTubeTrackingParams("https://youtube.com/shorts/abcDEF12345?feature=share"))
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", LinkAnalyzer.stripYouTubeTrackingParams("https://m.youtube.com/watch?v=dQw4w9WgXcQ&feature=youtu.be"))
        assertTrue(LinkAnalyzer.isYouTubeUrl("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(LinkAnalyzer.isYouTubeUrl("https://youtu.be/dQw4w9WgXcQ"))
        assertTrue(LinkAnalyzer.isYouTubeThumbnailUrl("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"))
        assertFalse(LinkAnalyzer.isYouTubeThumbnailUrl("https://rr1---sn.googlevideo.com/videoplayback"))
    }

    @Test
    fun linkAnalyzer_checksContentTypesAndRejectsBlob() {
        assertTrue(LinkAnalyzer.isDisallowedScheme("blob:https://example.com/1234-5678"))
        assertTrue(LinkAnalyzer.isDisallowedScheme("data:video/mp4;base64,AAAA"))
        assertFalse(LinkAnalyzer.isDisallowedScheme("https://cdn.example.com/stream?id=9"))

        assertTrue(LinkAnalyzer.isDownloadableContentType("video/mp4"))
        assertTrue(LinkAnalyzer.isDownloadableContentType("audio/mp4; codecs=\"mp4a.40.2\""))
        assertTrue(LinkAnalyzer.isDownloadableContentType("application/vnd.apple.mpegurl"))
        assertTrue(LinkAnalyzer.isDownloadableContentType("application/x-mpegURL"))
        assertTrue(LinkAnalyzer.isDownloadableContentType("application/pdf"))
        assertTrue(LinkAnalyzer.isDownloadableContentType("application/vnd.android.package-archive"))
        assertTrue(LinkAnalyzer.isDownloadableContentType("application/zip"))
        assertFalse(LinkAnalyzer.isDownloadableContentType("text/html; charset=utf-8"))
    }

    @Test
    fun linkAnalyzer_unwrapsGoogleRedirectUrls() {
        val wrapped = "https://www.google.com/url?sa=t&url=https%3A%2F%2Fexample.com%2Fvideo.mp4%3Ftoken%3D123&usg=AOvVaw"
        assertEquals("https://example.com/video.mp4?token=123", LinkAnalyzer.unwrapUrl(wrapped))

        val qWrapped = "https://google.co.in/url?q=https%3A%2F%2Fcdn.test.org%2Fapp.apk"
        assertEquals("https://cdn.test.org/app.apk", LinkAnalyzer.unwrapUrl(qWrapped))

        val imgRes = "https://www.google.com/imgres?imgurl=https%3A%2F%2Fimages.example.com%2Fphoto.jpg%3Fw%3D1200&tbnid=abc"
        assertEquals("https://images.example.com/photo.jpg?w=1200", LinkAnalyzer.unwrapUrl(imgRes))
        assertEquals("image/webp", FormatUtils.guessMimeType("pic.webp"))
        assertEquals("image/gif", FormatUtils.guessMimeType("anim.gif"))

        val normal = "https://example.com/files/doc.pdf"
        assertEquals(normal, LinkAnalyzer.unwrapUrl(normal))
    }

    @Test
    fun linkAnalyzer_mapsHlsResolutions() {
        assertEquals("4K60 HD", LinkAnalyzer.qualityLabelFromResolution(3840, 2160, 60.0))
        assertEquals("2K60 HD", LinkAnalyzer.qualityLabelFromResolution(2560, 1440, 60.0))
        assertEquals("1080P HD", LinkAnalyzer.qualityLabelFromResolution(1920, 1080, 30.0))
        assertEquals("720P HD", LinkAnalyzer.qualityLabelFromResolution(1280, 720, 30.0))
        assertEquals("480P", LinkAnalyzer.qualityLabelFromResolution(854, 480, 30.0))
        assertEquals("360P", LinkAnalyzer.qualityLabelFromResolution(640, 360, 30.0))
        assertEquals("240P", LinkAnalyzer.qualityLabelFromResolution(426, 240, 30.0))
        assertEquals("144P", LinkAnalyzer.qualityLabelFromResolution(256, 144, 30.0))
    }

    @Test
    fun linkAnalyzer_extractsFilenameFromHeaders() {
        val fromDisp = LinkAnalyzer.extractFileNameFromHeaders(
            "https://example.com/download?id=12",
            "attachment; filename=\"test_video.mp4\"",
            "video/mp4"
        )
        assertEquals("test_video.mp4", fromDisp)

        val fromUtf8Disp = LinkAnalyzer.extractFileNameFromHeaders(
            "https://example.com/dl",
            "attachment; filename*=UTF-8''my%20document.pdf",
            "application/pdf"
        )
        assertEquals("my document.pdf", fromUtf8Disp)

        val fromUrl = LinkAnalyzer.extractFileNameFromHeaders(
            "https://cdn.example.com/files/archive.zip?token=abc",
            null,
            "application/zip"
        )
        assertEquals("archive.zip", fromUrl)
    }

    @Test
    fun linkAnalyzer_synthesizesDualAudioOptionForVideosOnly() {
        val directVideo = DownloadCandidate(
            url = "https://cdn.example.com/movie.mp4",
            fileName = "movie.mp4",
            mimeType = "video/mp4",
            sizeBytes = 10_000_000L,
            qualityLabel = "720P HD",
            mediaGroup = MediaGroup.VIDEO
        )
        val dualResult = LinkAnalyzer.ensureDualAudioOption(listOf(directVideo), durationSeconds = 100L)
        assertEquals(4, dualResult.size)
        val musicOpts = dualResult.filter { it.mediaGroup == MediaGroup.MUSIC }
        assertEquals(3, musicOpts.size)
        assertEquals("MP3 128K", musicOpts[0].qualityLabel)
        assertTrue(musicOpts[0].convertToMp3)
        assertEquals(128, musicOpts[0].mp3Bitrate)
        assertEquals("audio/mpeg", musicOpts[0].mimeType)
        assertTrue(musicOpts[0].fileName.endsWith(".mp3"))
        assertEquals(1_600_000L, musicOpts[0].sizeBytes)

        assertEquals("MP3 256K", musicOpts[1].qualityLabel)
        assertTrue(musicOpts[1].convertToMp3)
        assertEquals(256, musicOpts[1].mp3Bitrate)
        assertEquals(3_200_000L, musicOpts[1].sizeBytes)

        val audioOpt = musicOpts[2]
        assertEquals("movie.m4a", audioOpt.fileName)
        assertEquals(1_500_000L, audioOpt.sizeBytes)
        assertTrue(audioOpt.extractAudioFromVideo)
        assertTrue(audioOpt.isSizeEstimated)

        val directM4a = DownloadCandidate(
            url = "https://cdn.example.com/track.m4a",
            fileName = "track_128K.m4a",
            mimeType = "audio/mp4",
            sizeBytes = 3_000_000L,
            qualityLabel = "M4A 128K",
            mediaGroup = MediaGroup.MUSIC,
            bitrateBps = 128_000L
        )
        val m4aWithMp3 = LinkAnalyzer.ensureDualAudioOption(listOf(directM4a), durationSeconds = 120L)
        assertEquals(3, m4aWithMp3.size)
        assertEquals("MP3 128K", m4aWithMp3[0].qualityLabel)
        assertEquals("MP3 256K", m4aWithMp3[1].qualityLabel)
        assertEquals("M4A 128K", m4aWithMp3[2].qualityLabel)

        val apkFile = DownloadCandidate(
            url = "https://cdn.example.com/app.apk",
            fileName = "app.apk",
            mimeType = "application/vnd.android.package-archive",
            sizeBytes = 5_000_000L,
            qualityLabel = "APK",
            mediaGroup = MediaGroup.FILE
        )
        assertEquals(1, LinkAnalyzer.ensureDualAudioOption(listOf(apkFile)).size)
    }

    @Test
    fun adBlocker_blocksAdDomainsAndAllowsTrustedCdns() {
        assertTrue(AdBlocker.isAdHost("ads.adsterra.com"))
        assertTrue(AdBlocker.isAdHost("serve.popads.net"))
        assertTrue(AdBlocker.isAdHost("www.highperformanceformat.com"))
        assertTrue(AdBlocker.isAdHost("ouo.io"))
        assertTrue(AdBlocker.isAdHost("shorte.st"))
        assertFalse(AdBlocker.isAdHost("github.com"))

        assertTrue(AdBlocker.isTrustedFileOrCdnHost("abc.r2.cloudflarestorage.com"))
        assertTrue(AdBlocker.isTrustedFileOrCdnHost("release-assets.githubusercontent.com"))
        assertTrue(AdBlocker.isTrustedFileOrCdnHost("www.mediafire.com"))
        assertTrue(AdBlocker.isSameSite("m.youtube.com", "www.youtube.com"))
        assertFalse(AdBlocker.isSameSite("example.com", "random-popup.net"))
        assertTrue(AdBlocker.isDirectMediaOrArchiveUrl("https://cdn.example.com/archive.7z?dl=1"))
    }

    @Test
    fun browserHistoryManager_recordsDeduplicatesAndDeletesCleanly() {
        BrowserHistoryManager.clearAll()
        BrowserHistoryManager.addVisit("Blank", "about:blank")
        BrowserHistoryManager.addVisit("JS", "javascript:void(0)")
        BrowserHistoryManager.addVisit("Ad", "https://ads.adsterra.com/pop")
        assertEquals(0, BrowserHistoryManager.getAllHistory().size)

        BrowserHistoryManager.addVisit("https://example.com", "https://example.com")
        BrowserHistoryManager.addVisit("Example Domain", "https://example.com")
        BrowserHistoryManager.addVisit("Docs", "https://developer.android.com/guide")

        val all = BrowserHistoryManager.getAllHistory()
        assertEquals(2, all.size)
        assertEquals("Docs", all[0].title)
        assertEquals("Example Domain", all[1].title)

        BrowserHistoryManager.deleteById(all[0].id)
        assertEquals(1, BrowserHistoryManager.getAllHistory().size)

        BrowserHistoryManager.addVisit("Page B", "https://github.com")
        val idsToRemove = BrowserHistoryManager.getAllHistory().map { it.id }.toSet()
        BrowserHistoryManager.deleteByIds(idsToRemove)
        assertEquals(0, BrowserHistoryManager.getAllHistory().size)
    }

    @Test
    fun adBlocker_blocksFloatingPromoHostsAndWhitelistsGoogleCosmetic() {
        assertTrue(AdBlocker.isAdHost("bonuscaf.com"))
        assertTrue(AdBlocker.isAdHost("cdn.bonuscasf.com"))
        assertTrue(AdBlocker.isAdHost("1xbet.com"))
        assertTrue(AdBlocker.isAdHost("promo.1xbet.mobi"))
        assertTrue(AdBlocker.isAdHost("pushame.com"))

        assertTrue(AdBlocker.isCosmeticWhitelistedHost("www.google.com"))
        assertTrue(AdBlocker.isCosmeticWhitelistedHost("google.co.in"))
        assertTrue(AdBlocker.isCosmeticWhitelistedHost("encrypted-tbn0.gstatic.com"))
        assertTrue(AdBlocker.isCosmeticWhitelistedHost("youtube.com"))
        assertTrue(AdBlocker.isCosmeticWhitelistedHost("github.com"))
        assertFalse(AdBlocker.isCosmeticWhitelistedHost("bonuscaf.com"))
        assertFalse(AdBlocker.isCosmeticWhitelistedHost("example-streaming.net"))

        assertFalse(AdBlocker.isAdHost("www.google.com"))
        assertFalse(AdBlocker.isAdHost("google.co.in"))
        assertFalse(AdBlocker.isAdHost("www.gstatic.com"))
    }

    @Test
    fun bookmarkManager_addsTogglesAndDeletesPersistently() {
        BookmarkManager.getAllBookmarks().forEach { BookmarkManager.removeBookmarkById(it.id) }

        assertFalse(BookmarkManager.addBookmark("JS", "javascript:void(0)"))
        assertFalse(BookmarkManager.addBookmark("Blank", "about:blank"))

        assertTrue(BookmarkManager.toggleBookmark("GitHub", "https://github.com/"))
        assertTrue(BookmarkManager.isBookmarked("https://github.com"))
        assertTrue(BookmarkManager.addBookmark("Android Developers", "https://developer.android.com"))

        val saved = BookmarkManager.getAllBookmarks()
        assertEquals(2, saved.size)
        assertTrue(saved.any { it.title == "GitHub" })
        assertTrue(saved.any { it.title == "Android Developers" })

        assertFalse(BookmarkManager.toggleBookmark("GitHub", "https://github.com"))
        assertFalse(BookmarkManager.isBookmarked("https://github.com"))
        assertEquals(1, BookmarkManager.getAllBookmarks().size)

        BookmarkManager.getAllBookmarks().forEach { BookmarkManager.removeBookmarkById(it.id) }
        assertEquals(0, BookmarkManager.getAllBookmarks().size)
    }

    @Test
    fun googleSafeSearch_exemptsDomainsDetectsPrefsAndRewritesSearchUrl() {
        assertTrue(BrowserActivity.isGoogleDomain("google.com"))
        assertTrue(BrowserActivity.isGoogleDomain("www.google.com"))
        assertTrue(BrowserActivity.isGoogleDomain("google.co.in"))
        assertTrue(BrowserActivity.isGoogleDomain("www.google.co.in"))
        assertTrue(BrowserActivity.isGoogleDomain("accounts.google.com"))
        assertTrue(BrowserActivity.isGoogleDomain("gstatic.com"))
        assertTrue(BrowserActivity.isGoogleDomain("encrypted-tbn0.gstatic.com"))
        assertTrue(BrowserActivity.isGoogleDomain("googleapis.com"))
        assertTrue(BrowserActivity.isGoogleDomain("www.googleapis.com"))

        assertFalse(BrowserActivity.isGoogleDomain("googlesyndication.com"))
        assertFalse(BrowserActivity.isGoogleDomain("googleadservices.com"))
        assertFalse(BrowserActivity.isGoogleDomain("google.evil.com"))
        assertFalse(BrowserActivity.isGoogleDomain("google.com.evil.com"))

        assertEquals(
            "off",
            BrowserActivity.detectSafeSearchModeFromUrl("https://www.google.com/setprefs?hl=en&safeui=off&sig=abc")
        )
        assertEquals(
            "blur",
            BrowserActivity.detectSafeSearchModeFromUrl("https://www.google.co.in/safesearch?safeui=images")
        )
        assertEquals(
            "filter",
            BrowserActivity.detectSafeSearchModeFromUrl("https://www.google.com/safesearch?safe=active")
        )
        assertNull(
            BrowserActivity.detectSafeSearchModeFromUrl("https://www.google.com/search?q=nature&safe=images")
        )

        assertEquals(
            "https://www.google.com/search?q=cats&safe=off",
            BrowserActivity.withGoogleSafeSearchParam("https://www.google.com/search?q=cats", "off")
        )
        assertEquals(
            "https://www.google.co.in/search?q=c%2B%2B&udm=2&safe=active#res",
            BrowserActivity.withGoogleSafeSearchParam(
                "https://www.google.co.in/search?q=c%2B%2B&safe=images&udm=2#res",
                "filter"
            )
        )
        assertEquals(
            "https://www.google.com/search?q=dogs&safe=images",
            BrowserActivity.withGoogleSafeSearchParam("https://www.google.com/search?q=dogs", "blur")
        )
        assertEquals(
            "https://www.google.com/search?q=cats&safe=off",
            BrowserActivity.withGoogleSafeSearchParam("https://www.google.com/search?q=cats&safe=off", "off")
        )
        assertEquals(
            "https://www.google.com/search?q=cats",
            BrowserActivity.withGoogleSafeSearchParam("https://www.google.com/search?q=cats", null)
        )
        assertEquals(
            "https://www.google.com/safesearch",
            BrowserActivity.withGoogleSafeSearchParam("https://www.google.com/safesearch", "off")
        )

        assertEquals(
            "PREF=f2=8000000; path=/; Secure",
            BrowserActivity.buildSetPrefCookieHeader(null, "off")
        )
        assertEquals(
            "PREF=tz=Asia.Kolkata&f4=4000000&f2=8000000; path=/; Secure",
            BrowserActivity.buildSetPrefCookieHeader(
                "NID=511=xyz; PREF=tz=Asia.Kolkata&f2=4000000&f4=4000000; SOCS=CAI",
                "off"
            )
        )
        assertEquals(
            "f2=4000000",
            BrowserActivity.buildUpdatedGooglePrefCookieValue("", "blur")
        )
        assertEquals(
            "f2=1000000",
            BrowserActivity.buildUpdatedGooglePrefCookieValue("", "filter")
        )

        assertEquals(
            "Mozilla/5.0 (Linux; Android 8.1.0; Redmi 6 Pro Build/OPM1.171019.019) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/74.0.3729.157 Mobile Safari/537.36",
            BrowserActivity.stripWebViewTokensFromUa(
                "Mozilla/5.0 (Linux; Android 8.1.0; Redmi 6 Pro Build/OPM1.171019.019; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/74.0.3729.157 Mobile Safari/537.36"
            )
        )
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.200 Mobile Safari/537.36",
            BrowserActivity.stripWebViewTokensFromUa(
                "Mozilla/5.0 (Linux; Android 14; K; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.200 Mobile Safari/537.36"
            )
        )
    }

    @Test
    fun searchEngineManager_buildsHomeSearchUrlsAndCookiesForAllSixEngines() {
        val q = "open source video"
        assertEquals(6, SearchEngineManager.allEngines().size)

        // Google
        assertEquals("https://www.google.com", SearchEngineManager.buildHomeUrl(SearchEngine.GOOGLE, UniversalSafeSearch.OFF))
        assertEquals("https://www.google.com/search?q=open%20source%20video&safe=off", SearchEngineManager.buildSearchUrl(SearchEngine.GOOGLE, q, UniversalSafeSearch.OFF))
        assertEquals("https://www.google.com/search?q=open%20source%20video&safe=images", SearchEngineManager.buildSearchUrl(SearchEngine.GOOGLE, q, UniversalSafeSearch.MODERATE))
        assertEquals("https://www.google.com/search?q=open%20source%20video&safe=active", SearchEngineManager.buildSearchUrl(SearchEngine.GOOGLE, q, UniversalSafeSearch.STRICT))
        assertEquals("PREF=tz=UTC&f2=8000000; path=/; Secure", SearchEngineManager.buildGooglePrefCookieHeader("PREF=tz=UTC&f2=4000000", UniversalSafeSearch.OFF))

        // Brave Search
        assertEquals("https://search.brave.com/?safesearch=off", SearchEngineManager.buildHomeUrl(SearchEngine.BRAVE, UniversalSafeSearch.OFF))
        assertEquals("https://search.brave.com/search?q=open%20source%20video&safesearch=off", SearchEngineManager.buildSearchUrl(SearchEngine.BRAVE, q, UniversalSafeSearch.OFF))
        assertEquals("https://search.brave.com/search?q=open%20source%20video&safesearch=moderate", SearchEngineManager.buildSearchUrl(SearchEngine.BRAVE, q, UniversalSafeSearch.MODERATE))
        assertEquals("https://search.brave.com/search?q=open%20source%20video&safesearch=strict", SearchEngineManager.buildSearchUrl(SearchEngine.BRAVE, q, UniversalSafeSearch.STRICT))
        assertEquals("safesearch=off; path=/; Secure", SearchEngineManager.buildBraveCookieHeader(UniversalSafeSearch.OFF))

        // DuckDuckGo
        assertEquals("https://duckduckgo.com/?kp=-2", SearchEngineManager.buildHomeUrl(SearchEngine.DUCKDUCKGO, UniversalSafeSearch.OFF))
        assertEquals("https://duckduckgo.com/?q=open%20source%20video&kp=-2", SearchEngineManager.buildSearchUrl(SearchEngine.DUCKDUCKGO, q, UniversalSafeSearch.OFF))
        assertEquals("https://duckduckgo.com/?q=open%20source%20video&kp=-1", SearchEngineManager.buildSearchUrl(SearchEngine.DUCKDUCKGO, q, UniversalSafeSearch.MODERATE))
        assertEquals("https://duckduckgo.com/?q=open%20source%20video&kp=1", SearchEngineManager.buildSearchUrl(SearchEngine.DUCKDUCKGO, q, UniversalSafeSearch.STRICT))
        assertEquals("p=-2; path=/; Secure", SearchEngineManager.buildDuckDuckGoCookieHeader(UniversalSafeSearch.OFF))
        assertEquals("p=-1; path=/; Secure", SearchEngineManager.buildDuckDuckGoCookieHeader(UniversalSafeSearch.MODERATE))
        assertEquals("p=1; path=/; Secure", SearchEngineManager.buildDuckDuckGoCookieHeader(UniversalSafeSearch.STRICT))

        // Bing
        assertEquals("https://www.bing.com/?adlt=off", SearchEngineManager.buildHomeUrl(SearchEngine.BING, UniversalSafeSearch.OFF))
        assertEquals("https://www.bing.com/search?q=open%20source%20video&adlt=off", SearchEngineManager.buildSearchUrl(SearchEngine.BING, q, UniversalSafeSearch.OFF))
        assertEquals("https://www.bing.com/search?q=open%20source%20video&adlt=demote", SearchEngineManager.buildSearchUrl(SearchEngine.BING, q, UniversalSafeSearch.MODERATE))
        assertEquals("https://www.bing.com/search?q=open%20source%20video&adlt=strict", SearchEngineManager.buildSearchUrl(SearchEngine.BING, q, UniversalSafeSearch.STRICT))
        assertEquals("SRCHHPGUSR=CW=360&ADLT=OFF; path=/; Secure", SearchEngineManager.buildBingAdltCookieHeader("SRCHHPGUSR=CW=360&ADLT=DEMOTE", UniversalSafeSearch.OFF))
        assertEquals("SRCHHPGUSR=ADLT=STRICT; path=/; Secure", SearchEngineManager.buildBingAdltCookieHeader(null, UniversalSafeSearch.STRICT))

        // Ecosia
        assertEquals("https://www.ecosia.org/?safesearch=0", SearchEngineManager.buildHomeUrl(SearchEngine.ECOSIA, UniversalSafeSearch.OFF))
        assertEquals("https://www.ecosia.org/search?q=open%20source%20video&safesearch=0", SearchEngineManager.buildSearchUrl(SearchEngine.ECOSIA, q, UniversalSafeSearch.OFF))
        assertEquals("https://www.ecosia.org/search?q=open%20source%20video&safesearch=1", SearchEngineManager.buildSearchUrl(SearchEngine.ECOSIA, q, UniversalSafeSearch.MODERATE))
        assertEquals("https://www.ecosia.org/search?q=open%20source%20video&safesearch=2", SearchEngineManager.buildSearchUrl(SearchEngine.ECOSIA, q, UniversalSafeSearch.STRICT))

        // Yahoo
        assertEquals("https://search.yahoo.com/?vm=p", SearchEngineManager.buildHomeUrl(SearchEngine.YAHOO, UniversalSafeSearch.OFF))
        assertEquals("https://search.yahoo.com/search?p=open%20source%20video&vm=p", SearchEngineManager.buildSearchUrl(SearchEngine.YAHOO, q, UniversalSafeSearch.OFF))
        assertEquals("https://search.yahoo.com/search?p=open%20source%20video&vm=i", SearchEngineManager.buildSearchUrl(SearchEngine.YAHOO, q, UniversalSafeSearch.MODERATE))
        assertEquals("https://search.yahoo.com/search?p=open%20source%20video&vm=r", SearchEngineManager.buildSearchUrl(SearchEngine.YAHOO, q, UniversalSafeSearch.STRICT))

        // Rewriting existing URLs cleanly
        assertEquals("https://www.bing.com/search?q=test&adlt=off", SearchEngineManager.enforceSafeSearchOnUrl("https://www.bing.com/search?q=test&adlt=demote", UniversalSafeSearch.OFF))
        assertEquals("https://duckduckgo.com/?q=test&ia=web&kp=-2", SearchEngineManager.enforceSafeSearchOnUrl("https://duckduckgo.com/?q=test&kp=1&ia=web", UniversalSafeSearch.OFF))
        assertEquals("https://search.yahoo.com/search?p=test&vm=r", SearchEngineManager.enforceSafeSearchOnUrl("https://search.yahoo.com/search?p=test", UniversalSafeSearch.STRICT))
    }
}
