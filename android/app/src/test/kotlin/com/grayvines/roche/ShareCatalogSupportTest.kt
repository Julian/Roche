package com.grayvines.roche

import android.content.Intent
import com.grayvines.roche.core.SCHEME_APPLE_MUSIC
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_GOODREADS
import com.grayvines.roche.core.SCHEME_IMDB
import com.grayvines.roche.core.SCHEME_LETTERBOXD
import com.grayvines.roche.core.SCHEME_OPENLIBRARY
import com.grayvines.roche.core.SCHEME_SPOTIFY
import com.grayvines.roche.core.SCHEME_STEAM
import com.grayvines.roche.core.SCHEME_TMDB_TV
import com.grayvines.roche.core.SCHEME_WIKIPEDIA
import com.grayvines.roche.core.SCHEME_YOUTUBE_MUSIC
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ShareCatalogSupportTest {

    @Test
    fun `wikipedia novel film and wprov urls clean title infer kind year and auto-attach`() {
        val novelDraft =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://en.wikipedia.org/wiki/Piranesi_(novel)?wprov=sfla1",
                extraSubject = "Piranesi (novel) - Wikipedia",
            )
        assertNotNull(novelDraft)
        assertEquals(EntryKind.BOOK, novelDraft?.initialKind)
        assertEquals("Piranesi", novelDraft?.initialTitle)
        assertNull(novelDraft?.initialYear)
        assertTrue(novelDraft?.defaultAttachUrl == true)
        assertTrue(novelDraft?.urlAnalysis?.isEnglishWikipedia == true)

        val filmDraft =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://en.m.wikipedia.org/wiki/Stalker_(1979_film)",
            )
        assertNotNull(filmDraft)
        assertEquals(EntryKind.MOVIE, filmDraft?.initialKind)
        assertEquals("Stalker", filmDraft?.initialTitle)
        assertEquals(1979, filmDraft?.initialYear)
        assertTrue(filmDraft?.defaultAttachUrl == true)
    }

    @Test
    fun `wikipedia rejects non-article namespaces dot segments and false disambiguator keywords`() {
        val specialSearch =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://en.wikipedia.org/wiki/Special:Search?search=Dune",
            )
        assertFalse(specialSearch?.defaultAttachUrl == true)
        assertFalse(specialSearch?.urlAnalysis?.isCatalogOrWikiUrl == true)

        val talkPage =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://en.wikipedia.org/wiki/Talk:Piranesi_(novel)",
            )
        assertFalse(talkPage?.urlAnalysis?.isCatalogOrWikiUrl == true)

        val dotSegment =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://en.wikipedia.org/wiki/%2E%2E",
            )
        assertFalse(dotSegment?.urlAnalysis?.isCatalogOrWikiUrl == true)

        val cpp =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://en.wikipedia.org/wiki/C%2B%2B",
            )
        assertEquals("C++", cpp?.initialTitle)

        val facebookDisambig =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://en.wikipedia.org/wiki/React_(Facebook)",
                extraSubject = "React (Facebook) - Wikipedia",
            )
        assertEquals("React (Facebook)", facebookDisambig?.initialTitle)
        assertNull(facebookDisambig?.urlAnalysis?.inferredKind)
    }

    @Test
    fun `non-english wikipedia url auto-attaches as direct url without english-only slug`() {
        val draft =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://fr.wikipedia.org/wiki/Les_Mis%C3%A9rables",
                extraSubject = "Les Misérables — Wikipedia",
            )
        assertNotNull(draft)
        assertTrue(draft?.defaultAttachUrl == true)
        assertFalse(draft?.urlAnalysis?.isEnglishWikipedia == true)
        assertEquals("Les Misérables", draft?.initialTitle)

        val input =
            buildCatalogShareUpsertInput(
                    ShareCatalogSubmission(
                        kind = EntryKind.BOOK,
                        title = "Les Misérables",
                        attachUrl = true,
                        urlInput = "https://fr.wikipedia.org/wiki/Les_Mis%C3%A9rables",
                    )
                )
                .getOrThrow()
        assertEquals("https://fr.wikipedia.org/wiki/Les_Mis%C3%A9rables", input.url)
        assertTrue(input.identifiers.isEmpty())
    }

    @Test
    fun `blog post url defaults attachUrl off for catalog kinds and on for reader kinds`() {
        val blogDraft =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "Why I Loved Piranesi — https://someblog.example.com/2026/piranesi",
            )
        assertNotNull(blogDraft)
        assertEquals(EntryKind.BOOK, blogDraft?.initialKind)
        assertEquals("Why I Loved Piranesi", blogDraft?.initialTitle)
        assertEquals("https://someblog.example.com/2026/piranesi", blogDraft?.sharedUrl)
        assertFalse(blogDraft?.defaultAttachUrl == true)
        assertEquals("someblog.example.com", blogDraft?.urlAnalysis?.sourceLabel)

        assertFalse(shouldAttachCatalogShareUrlByDefault(EntryKind.BOOK, blogDraft?.urlAnalysis))
        assertFalse(shouldAttachCatalogShareUrlByDefault(EntryKind.MOVIE, blogDraft?.urlAnalysis))
        assertTrue(shouldAttachCatalogShareUrlByDefault(EntryKind.ARTICLE, blogDraft?.urlAnalysis))
        assertTrue(shouldAttachCatalogShareUrlByDefault(EntryKind.PAPER, blogDraft?.urlAnalysis))
        assertTrue(shouldAttachCatalogShareUrlByDefault(EntryKind.VIDEO, blogDraft?.urlAnalysis))
    }

    @Test
    fun `known catalog sites extract canonical identifiers and handle edge paths`() {
        val goodreads =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText =
                    "https://www.goodreads.com/book/show/50202953-piranesi?from_search=true",
                extraSubject = "Piranesi | Goodreads",
            )
        assertEquals(EntryKind.BOOK, goodreads?.initialKind)
        assertEquals("Piranesi", goodreads?.initialTitle)
        assertEquals(SCHEME_GOODREADS, goodreads?.urlAnalysis?.identifier?.scheme)
        assertEquals("50202953-piranesi", goodreads?.urlAnalysis?.identifier?.value)

        val openLib =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://openlibrary.org/works/OL20829400W/Piranesi",
            )
        assertEquals(SCHEME_OPENLIBRARY, openLib?.urlAnalysis?.identifier?.scheme)
        assertEquals("OL20829400W", openLib?.urlAnalysis?.identifier?.value)

        val letterboxd =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://letterboxd.com/film/stalker/reviews/?utm_source=x",
                extraSubject = "Stalker • Letterboxd",
            )
        assertEquals(EntryKind.MOVIE, letterboxd?.initialKind)
        assertEquals("Stalker", letterboxd?.initialTitle)
        assertEquals(SCHEME_LETTERBOXD, letterboxd?.urlAnalysis?.identifier?.scheme)
        assertEquals("stalker", letterboxd?.urlAnalysis?.identifier?.value)

        val imdb =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://www.imdb.com/title/tt0079944/?ref_=fn_al_tt_1",
                extraSubject = "Stalker - IMDb",
            )
        assertEquals(SCHEME_IMDB, imdb?.urlAnalysis?.identifier?.scheme)
        assertEquals("tt0079944", imdb?.urlAnalysis?.identifier?.value)

        val tmdbTv =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://www.themoviedb.org/tv/95396-severance?language=en-US",
                extraSubject = "Severance — The Movie Database (TMDB)",
            )
        assertEquals(EntryKind.TV, tmdbTv?.initialKind)
        assertEquals("Severance", tmdbTv?.initialTitle)
        assertEquals(SCHEME_TMDB_TV, tmdbTv?.urlAnalysis?.identifier?.scheme)
        assertEquals("95396", tmdbTv?.urlAnalysis?.identifier?.value)

        val steam =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://store.steampowered.com/app/1145360/Hades/?snr=1_7",
                extraSubject = "Hades on Steam",
            )
        assertEquals(EntryKind.GAME, steam?.initialKind)
        assertEquals("Hades", steam?.initialTitle)
        assertEquals(SCHEME_STEAM, steam?.urlAnalysis?.identifier?.scheme)
        assertEquals("1145360", steam?.urlAnalysis?.identifier?.value)

        val appleAlbum =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://music.apple.com/us/album/in-rainbows/1109714933",
            )
        assertEquals(EntryKind.ALBUM, appleAlbum?.initialKind)
        assertEquals(SCHEME_APPLE_MUSIC, appleAlbum?.urlAnalysis?.identifier?.scheme)
        assertEquals("1109714933", appleAlbum?.urlAnalysis?.identifier?.value)

        val appleTrack =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://music.apple.com/us/album/in-rainbows/1109714933?i=1109715100",
            )
        assertEquals(EntryKind.SONG, appleTrack?.initialKind)
        assertNull(appleTrack?.urlAnalysis?.identifier)

        val ytmSong =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            )
        assertEquals(EntryKind.SONG, ytmSong?.initialKind)
        assertNull(ytmSong?.urlAnalysis?.identifier)

        val ytmAlbum =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://music.youtube.com/browse/MPREb_xyz789",
            )
        assertEquals(EntryKind.ALBUM, ytmAlbum?.initialKind)
        assertEquals(SCHEME_YOUTUBE_MUSIC, ytmAlbum?.urlAnalysis?.identifier?.scheme)

        val spotifyHttp =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "http://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            )
        assertEquals(EntryKind.SONG, spotifyHttp?.initialKind)
        assertEquals(SCHEME_SPOTIFY, spotifyHttp?.urlAnalysis?.identifier?.scheme)

        // Spotify artist, show, and playlist URLs clamp initialKind to selectable
        // shareCatalogKinds.
        for (url in
            listOf(
                "https://open.spotify.com/artist/4Z8W4fKeB5YxbusRsdQVPb",
                "https://open.spotify.com/show/4rOoJ6Egrf8K2IrywzwOMk",
                "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M",
            )) {
            val draft =
                extractCatalogShareDraft(
                    action = Intent.ACTION_SEND,
                    mimeType = "text/plain",
                    extraText = url,
                )
            assertTrue(
                draft?.initialKind in EntryKind.shareCatalogKinds,
                "Unselectable kind for $url",
            )
        }

        val arxivHtml =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://arxiv.org/html/2401.12345v2",
            )
        assertEquals(EntryKind.PAPER, arxivHtml?.initialKind)
        assertEquals(SCHEME_ARXIV, arxivHtml?.urlAnalysis?.identifier?.scheme)

        val wwwDoi =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "https://www.doi.org/10.1145/359545.359563",
            )
        assertEquals(EntryKind.PAPER, wwwDoi?.initialKind)
        assertEquals(SCHEME_DOI, wwwDoi?.urlAnalysis?.identifier?.scheme)
    }

    @Test
    fun `plain text shares populate bounded title and reject unsafe uris`() {
        val highlighted =
            extractCatalogShareDraft(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "  “The Left Hand of Darkness”  ",
            )
        assertNotNull(highlighted)
        assertEquals(EntryKind.BOOK, highlighted?.initialKind)
        assertEquals("The Left Hand of Darkness", highlighted?.initialTitle)
        assertNull(highlighted?.sharedUrl)
        assertFalse(highlighted?.defaultAttachUrl == true)

        for (unsafe in
            listOf(
                "javascript:alert(1)",
                "vbscript:msgbox(1)",
                "file:///etc/passwd",
                "ftp://example.com/file",
                "intent://scan/#Intent;end",
                "localpdf://doc/a.pdf",
                "blob:https://example.com/123",
                "   \n\t  ",
            )) {
            assertNull(
                extractCatalogShareDraft(
                    action = Intent.ACTION_SEND,
                    mimeType = "text/plain",
                    extraText = unsafe,
                ),
                "Expected rejection for $unsafe",
            )
        }
    }

    @Test
    fun `buildCatalogShareUpsertInput enforces kind-compatible identifiers blank-url errors and scheme normalization`() {
        val wikiBook =
            buildCatalogShareUpsertInput(
                    ShareCatalogSubmission(
                        kind = EntryKind.BOOK,
                        title = "Piranesi",
                        creatorsCsv = "Susanna Clarke",
                        releaseYear = 2020,
                        attachUrl = true,
                        urlInput = "en.wikipedia.org/wiki/Piranesi_(novel)",
                    )
                )
                .getOrThrow()
        assertNull(wikiBook.url)
        assertEquals(SCHEME_WIKIPEDIA, wikiBook.identifiers.single().scheme)
        assertEquals("Piranesi_(novel)", wikiBook.identifiers.single().value)

        val wikiArticle =
            buildCatalogShareUpsertInput(
                    ShareCatalogSubmission(
                        kind = EntryKind.ARTICLE,
                        title = "Piranesi",
                        attachUrl = true,
                        urlInput = "https://en.wikipedia.org/wiki/Piranesi_(novel)",
                    )
                )
                .getOrThrow()
        assertEquals("https://en.wikipedia.org/wiki/Piranesi_(novel)", wikiArticle.url)
        assertTrue(wikiArticle.identifiers.isEmpty())

        // Cross-kind mismatch: album-only Apple Music or Spotify album URL attached to incompatible
        // kind drops identifier.
        val crossKind =
            buildCatalogShareUpsertInput(
                    ShareCatalogSubmission(
                        kind = EntryKind.BOOK,
                        title = "Soundtrack Essay",
                        attachUrl = true,
                        urlInput = "https://open.spotify.com/album/4LH4d3cOWNNsVw41Gqt2kv",
                    )
                )
                .getOrThrow()
        assertEquals("https://open.spotify.com/album/4LH4d3cOWNNsVw41Gqt2kv", crossKind.url)
        assertTrue(crossKind.identifiers.isEmpty())

        val appleAlbumAsSong =
            buildCatalogShareUpsertInput(
                    ShareCatalogSubmission(
                        kind = EntryKind.SONG,
                        title = "15 Step",
                        attachUrl = true,
                        urlInput = "https://music.apple.com/us/album/in-rainbows/1109714933",
                    )
                )
                .getOrThrow()
        assertEquals(
            "https://music.apple.com/us/album/in-rainbows/1109714933",
            appleAlbumAsSong.url,
        )
        assertTrue(appleAlbumAsSong.identifiers.isEmpty())

        // Blank URL when attachUrl == true must fail validation instead of silently dropping.
        assertTrue(
            buildCatalogShareUpsertInput(
                    ShareCatalogSubmission(
                        kind = EntryKind.BOOK,
                        title = "Piranesi",
                        attachUrl = true,
                        urlInput = "   ",
                    )
                )
                .isFailure
        )

        // Credentialed URL and @handle must fail validation.
        assertTrue(
            buildCatalogShareUpsertInput(
                    ShareCatalogSubmission(
                        kind = EntryKind.BOOK,
                        title = "Piranesi",
                        attachUrl = true,
                        urlInput = "https://user:pass@example.com/secret",
                    )
                )
                .isFailure
        )
        assertTrue(
            buildCatalogShareUpsertInput(
                    ShareCatalogSubmission(
                        kind = EntryKind.BOOK,
                        title = "Piranesi",
                        attachUrl = true,
                        urlInput = "@3Blue1Brown",
                    )
                )
                .isFailure
        )

        // Year out of range fails.
        assertTrue(
            buildCatalogShareUpsertInput(
                    ShareCatalogSubmission(
                        kind = EntryKind.MOVIE,
                        title = "Stalker",
                        releaseYear = 99,
                    )
                )
                .isFailure
        )
    }

    @Test
    fun `formatCatalogShareSuccessToast formats queue and diary statuses cleanly`() {
        assertEquals(
            "Added \"Piranesi\" to Want: Books",
            formatCatalogShareSuccessToast(
                savedTitle = "Piranesi",
                kind = EntryKind.BOOK,
                addToWant = true,
                status = ConsumptionStatus.CONSUMED,
            ),
        )
        assertEquals(
            "Started \"Stalker\"",
            formatCatalogShareSuccessToast(
                savedTitle = "Stalker",
                kind = EntryKind.MOVIE,
                addToWant = false,
                status = ConsumptionStatus.STARTED,
            ),
        )
        assertEquals(
            "Logged \"Stalker\" (Skipped)",
            formatCatalogShareSuccessToast(
                savedTitle = "Stalker",
                kind = EntryKind.MOVIE,
                addToWant = false,
                status = ConsumptionStatus.ABANDONED,
            ),
        )
        assertEquals(
            "Logged \"Stalker\" to Diary",
            formatCatalogShareSuccessToast(
                savedTitle = "Stalker",
                kind = EntryKind.MOVIE,
                addToWant = false,
                status = ConsumptionStatus.CONSUMED,
            ),
        )
    }
}
