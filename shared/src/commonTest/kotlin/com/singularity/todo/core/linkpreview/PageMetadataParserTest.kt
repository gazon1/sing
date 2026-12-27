package com.singularity.todo.core.linkpreview

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What the metadata reader takes from a page, and what it refuses to invent.
 *
 * The fixtures are the shapes real pages publish: Open Graph alone, a plain HTML head,
 * a page where the two disagree, and a page that says nothing at all.
 */
@Tag("fast")
class PageMetadataParserTest {
    @Test
    fun `cover resolution keeps the reference query and drops the previous URL query`() {
        val html =
            """
            <base href="https://cdn.example/assets/?base=1">
            <meta property="og:image" content="cover.png?size=large">
            """.trimIndent()
        val meta = PageMetadataParser.parse(html, "https://example.com/final/article?view=2#heading")
        assertEquals("https://cdn.example/assets/cover.png?size=large", meta.imageUrl)
    }

    @Test
    fun `an inert or malformed base does not override the first usable base`() {
        val invalidBases =
            listOf(
                """<template><base href="https://unused.example/assets/"></template>""",
                """<base href="https://[bogus]/">""",
                """<base href="https://unused.example^/assets/">""",
            )
        for (invalid in invalidBases) {
            val html = """$invalid<base href="/images/"><meta property="og:image" content="cover.png">"""
            val meta = PageMetadataParser.parse(html, "https://example.com/final/article")
            assertEquals("https://example.com/images/cover.png", meta.imageUrl)
        }
    }

    @Test
    fun `open graph wins over twitter and the plain html head`() {
        val html =
            """
            <html><head>
              <title>Plain title</title>
              <meta name="description" content="Plain description">
              <meta property="og:title" content="Graph title">
              <meta property="og:description" content="Graph description">
              <meta property="og:site_name" content="Example News">
              <meta property="og:image" content="https://cdn.example.com/cover.png">
              <meta name="twitter:title" content="Twitter title">
              <meta name="twitter:description" content="Twitter description">
              <meta name="twitter:image" content="https://cdn.example.com/twitter.png">
            </head></html>
            """.trimIndent()

        val meta = PageMetadataParser.parse(html, "https://example.com/post")
        assertEquals("Graph title", meta.title)
        assertEquals("Graph description", meta.description)
        assertEquals("Example News", meta.siteName)
        assertEquals("https://cdn.example.com/cover.png", meta.imageUrl)
    }

    @Test
    fun `a plain page falls back to the document title and the description meta`() {
        val html =
            """
            <html><head>
              <title>  A   plain page </title>
              <meta name="description" content="What it is about">
            </head></html>
            """.trimIndent()

        val meta = PageMetadataParser.parse(html, "https://example.com/post")
        assertEquals("A plain page", meta.title)
        assertEquals("What it is about", meta.description)
        assertNull(meta.siteName)
        assertNull(meta.imageUrl)
    }

    @Test
    fun `a relative image is resolved against the page that was served`() {
        val html = """<meta property="og:image" content="/img/cover.png">"""
        val meta = PageMetadataParser.parse(html, "https://example.com/post/1")
        assertEquals("https://example.com/img/cover.png", meta.imageUrl)
    }

    @Test
    fun `canonical host and path do not affect image resolution`() {
        val html =
            """
            <link rel="canonical" href="https://canonical.example.org/article/">
            <meta property="og:image" content="cover.png">
            """.trimIndent()

        val meta = PageMetadataParser.parse(html, "https://example.com/redirected/index.html")
        assertEquals("https://example.com/redirected/cover.png", meta.imageUrl)
    }

    @Test
    fun `a relative html base is resolved against the final response url`() {
        val html =
            """
            <base href="../media/">
            <base href="https://ignored.example.org/">
            <link rel="canonical" href="https://canonical.example.org/article/">
            <meta property="og:image" content="./cover.png">
            """.trimIndent()

        val meta = PageMetadataParser.parse(html, "https://example.com/redirected/posts/index.html")
        assertEquals("https://example.com/redirected/media/cover.png", meta.imageUrl)
    }

    @Test
    fun `a blank or malformed html base falls back to the response url`() {
        for (base in listOf("  ", "https:///missing-host/", "javascript:alert(1)", "https://bad host/")) {
            val html = """<base href="$base"><meta property="og:image" content="cover.png">"""
            val meta = PageMetadataParser.parse(html, "https://example.com/posts/")
            assertEquals("https://example.com/posts/cover.png", meta.imageUrl)
        }
    }

    @Test
    fun `root and protocol relative images use the base and absolute images keep their origin`() {
        val references =
            mapOf(
                "/cover.png" to "https://cdn.example.org/cover.png",
                "//images.example.net/cover.png" to "https://images.example.net/cover.png",
                "http://images.example.net/cover.png" to "http://images.example.net/cover.png",
            )
        for ((reference, expected) in references) {
            val html = """<base href="https://cdn.example.org/dir/"><meta property="og:image" content="$reference">"""
            assertEquals(expected, PageMetadataParser.parse(html, "http://example.com/posts/").imageUrl)
        }
    }

    @Test
    fun `entities in a title are decoded`() {
        val html = """<title>Fish &amp; chips &#39;n&#39; peas</title>"""
        assertEquals("Fish & chips 'n' peas", PageMetadataParser.parse(html, "https://e.com/").title)
    }

    @Test
    fun `a page with no metadata yields nothing rather than guesses`() {
        val meta = PageMetadataParser.parse("<html><body>Hello</body></html>", "https://e.com/")
        assertNull(meta.title)
        assertNull(meta.description)
        assertNull(meta.siteName)
        assertNull(meta.imageUrl)
    }

    @Test
    fun `a repeated key keeps the first value, which is what the page stated first`() {
        val html =
            """
            <meta property="og:title" content="First">
            <meta property="og:title" content="Second">
            """.trimIndent()
        assertEquals("First", PageMetadataParser.parse(html, "https://e.com/").title)
    }

    @Test
    fun `an empty content attribute is not a value`() {
        val html = """<meta property="og:description" content="  ">"""
        assertNull(PageMetadataParser.parse(html, "https://e.com/").description)
    }

    @Test
    fun `single-quoted attributes are read like double-quoted ones`() {
        val html = """<meta property='og:title' content='Quoted'>"""
        assertEquals("Quoted", PageMetadataParser.parse(html, "https://e.com/").title)
    }

    @Test
    fun `blank graph text falls through to twitter before html`() {
        val html =
            """
            <title>Plain title</title>
            <meta name=description content="Plain description">
            <meta property=og:title content=" &#9; ">
            <meta property=og:description content="">
            <meta name=twitter:title content="Fish &amp; chips">
            <meta name=twitter:description content="  Hot &#10; food " unexpected=>
            """.trimIndent()
        val meta = PageMetadataParser.parse(html, "https://example.com/")
        assertEquals("Fish & chips", meta.title)
        assertEquals("Hot food", meta.description)
    }

    @Test
    fun `unusable social text falls through to html and all blank text stays absent`() {
        val social =
            """
            <meta property=og:title>
            <meta name=twitter:title content="&nbsp;">
            <meta property=og:description content=" ">
            <meta name=twitter:description>
            """.trimIndent()
        val meta =
            PageMetadataParser.parse(
                """$social<title>Document title</title><meta name=description content="Document description">""",
                "https://example.com/",
            )
        assertEquals("Document title", meta.title)
        assertEquals("Document description", meta.description)
        assertNull(PageMetadataParser.parse(social, "https://example.com/").title)
        assertNull(PageMetadataParser.parse(social, "https://example.com/").description)
    }

    @Test
    fun `secure image belongs to the preceding graph image`() {
        val html =
            """
            <meta property=og:image:secure_url content="https://images.example.com/orphan.jpg">
            <meta property=og:image content="http://images.example.com/first.jpg">
            <meta property=og:image:secure_url content="http://images.example.com/not-secure.jpg">
            <meta property=og:image:secure_url content="//images.example.com/secure.jpg">
            <meta name=twitter:image content="/twitter.jpg">
            <meta property=og:image content="/second.jpg">
            <meta property=og:image:secure_url content="/second-secure.jpg">
            """.trimIndent()
        assertEquals(
            "https://images.example.com/secure.jpg",
            PageMetadataParser.parse(html, "https://example.com/").imageUrl,
        )
        assertEquals(
            "http://images.example.com/first.jpg",
            PageMetadataParser.parse(html, "http://example.com/").imageUrl,
        )
    }

    @Test
    fun `invalid image candidates fall through to twitter image and then image src`() {
        val graph =
            """
            <meta property=og:title content="Publisher title">
            <meta name=description content="Publisher description">
            <meta property=og:image content="https:///missing-host.jpg">
            <meta property=og:image:secure_url content="https://bad host/image.jpg">
            <meta property=og:image content=" ">
            """.trimIndent()
        val twitterSrc = """<meta name=twitter:image:src content="images/cover.jpg?one=1&amp;two=2">"""
        val url = "https://example.com/posts/"
        val twitter = """<meta property=twitter:image content="/preferred.jpg">"""
        val preferred = PageMetadataParser.parse(graph + twitterSrc + twitter, url)
        assertEquals("https://example.com/preferred.jpg", preferred.imageUrl)

        val invalidImages =
            listOf(
                "",
                "data:image/png;base64,xxx",
                "https://",
                "//:443/cover.jpg",
                "/bad%url",
                "https://publisher@images.example.com/cover.jpg",
                "https://[bogus]/cover.jpg",
                "https://images.example.com^/cover.jpg",
                "https://images.example.com:65536/cover.jpg",
            )
        for (invalid in invalidImages) {
            val invalidTwitter = """<meta name=twitter:image content="$invalid">"""
            val metadata = PageMetadataParser.parse(graph + invalidTwitter + twitterSrc, url)
            assertEquals(
                "https://example.com/posts/images/cover.jpg?one=1&two=2",
                metadata.imageUrl,
            )
            assertEquals("Publisher title", metadata.title)
            assertEquals("Publisher description", metadata.description)
        }
    }

    @Test
    fun `fedora project homepage supplies graph text without a preview image`() {
        // GET https://fedoraproject.org/ with SingularityTodoLinkPreview/1.0 on 2026-12-27.
        // HTTP 200, text/html, 263532 bytes under the 512 KiB cap. Only relevant head tags retained.
        val description = "An innovative platform for hardware, clouds, and containers, built with love by you."
        val html =
            """
            <title>Fedora Linux | The Fedora Project</title>
            <meta property="og:title" content="Fedora Linux">
            <meta property="og:description" content="$description">
            <meta name="description" content="$description">
            """.trimIndent()
        val meta = PageMetadataParser.parse(html, "https://fedoraproject.org/")
        assertEquals("Fedora Linux", meta.title)
        assertEquals(description, meta.description)
        assertNull(meta.siteName)
        assertNull(meta.imageUrl)
    }
}
