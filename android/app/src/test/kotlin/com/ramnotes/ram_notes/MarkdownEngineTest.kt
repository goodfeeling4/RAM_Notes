package com.ramnotes.ram_notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownEngineTest {

    @Test
    fun renderFullHtml_supportsFullGfmCommonMarkMathCalloutsFootnotesAndSanitizesScripts() {
        val md = """
            ---
            title: Spec Doc
            status: active
            ---

            # Overview

            Text with **bold**, *italic*, ~~strike~~, ==highlight==, `inline()`, ++under++, and footnote[^1].

            > [!NOTE]
            > Remember to check the **table** below.

            | Feature | Status | Notes |
            | :--- | :---: | ---: |
            | Tables | Done | `100%` |

            - [ ] Pending item
            - [x] Completed item

            ```kotlin
            fun greet(name: String) = "Hi ${'$'}name"
            ```

            Inline math ${'$'}\alpha + \beta \leq \infty${'$'} and block:

            ${'$'}${'$'}
            \sum x_i \rightarrow y
            ${'$'}${'$'}

            <script>alert('xss')</script>
            <img src=x onerror=alert(1)>
            <svg onload="alert(2)"></svg>
            <iframe src="https://evil.example"></iframe>
            <a href="javascript:alert(3)">bad link</a>

            [^1]: Footnote detail here.
        """.trimIndent()

        val html = MarkdownEngine.renderFullHtml(md, isDark = false, bridgeToken = "tok123")

        assertTrue(html.contains("Frontmatter"))
        assertTrue(html.contains("Spec Doc"))
        assertTrue(html.contains("<h1 id=\"overview\">Overview</h1>"))
        assertTrue(html.contains("<strong>bold</strong>"))
        assertTrue(html.contains("<em>italic</em>"))
        assertTrue(html.contains("<del>strike</del>"))
        assertTrue(html.contains("<mark>highlight</mark>"))
        assertTrue(html.contains("<ins>under</ins>"))
        assertTrue(html.contains("md-callout-note"))
        assertTrue(html.contains("<table>"))
        assertTrue(html.contains("type=\"checkbox\""))
        assertTrue(html.contains("MdBridge.toggleTask(0, this.checked, 'tok123')"))
        assertTrue(html.contains("MdBridge.toggleTask(1, this.checked, 'tok123')"))
        assertTrue(html.contains("md-code-card"))
        assertTrue(html.contains("language-kotlin"))
        assertTrue(html.contains("α + β ≤ ∞"))
        assertTrue(html.contains("∑ x_i → y"))
        assertTrue(html.contains("Footnote detail here."))
        assertFalse(html.contains("<script>alert('xss')</script>"))
        assertFalse(html.contains("onerror="))
        assertFalse(html.contains("<svg"))
        assertFalse(html.contains("<iframe"))
        assertFalse(html.contains("javascript:alert"))
    }

    @Test
    fun toggleTaskCheckbox_togglesExactChecklistItemAndIgnoresCodeBlocks() {
        val md = """
            ```markdown
            - [ ] Not a real checkbox
            ```
            - [ ] First
            - [x] Second
        """.trimIndent()

        val step1 = MarkdownEngine.toggleTaskCheckbox(md, checkboxIndex = 0, checked = true)
        assertTrue(step1.contains("- [x] First"))
        assertTrue(step1.contains("- [ ] Not a real checkbox"))

        val step2 = MarkdownEngine.toggleTaskCheckbox(step1, checkboxIndex = 1, checked = false)
        assertTrue(step2.contains("- [ ] Second"))
    }

    @Test
    fun extractHeadings_returnsOrderedHeadingsWithDedupedSlugs() {
        val md = "# Intro\n## Setup\n### Setup\n```sh\n# ignored\n```"
        val headings = MarkdownEngine.extractHeadings(md)
        assertEquals(3, headings.size)
        assertEquals(MarkdownHeading(1, "Intro", "intro", 0), headings[0])
        assertEquals(MarkdownHeading(2, "Setup", "setup", 1), headings[1])
        assertEquals(MarkdownHeading(3, "Setup", "setup-1", 2), headings[2])
    }
}
