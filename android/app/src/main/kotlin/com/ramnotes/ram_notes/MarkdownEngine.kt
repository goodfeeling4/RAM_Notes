package com.ramnotes.ram_notes

import org.commonmark.Extension
import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.footnotes.FootnotesExtension
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.heading.anchor.HeadingAnchorExtension
import org.commonmark.ext.ins.InsExtension
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.ext.front.matter.YamlFrontMatterExtension
import org.commonmark.ext.front.matter.YamlFrontMatterVisitor
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Node
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer

data class MarkdownHeading(
    val level: Int,
    val title: String,
    val slug: String,
    val lineIndex: Int
)

/**
 * Full CommonMark + GFM + Footnotes + Math + YAML Frontmatter + Callouts engine
 * backed by `org.commonmark`. Pure JVM-safe so it is unit-tested directly without Android mocks.
 */
object MarkdownEngine {
    private val extensions: List<Extension> = listOf(
        TablesExtension.create(),
        StrikethroughExtension.create(),
        TaskListItemsExtension.create(),
        AutolinkExtension.create(),
        HeadingAnchorExtension.create(),
        FootnotesExtension.create(),
        InsExtension.create(),
        YamlFrontMatterExtension.create()
    )

    private val headingParser: Parser = Parser.builder()
        .extensions(extensions)
        .includeSourceSpans(IncludeSourceSpans.BLOCKS)
        .build()

    private val previewParser: Parser = Parser.builder()
        .extensions(extensions)
        .build()

    private val renderer: HtmlRenderer = HtmlRenderer.builder()
        .extensions(extensions)
        .escapeHtml(false)
        .sanitizeUrls(true)
        .build()

    private val REGEX_TASK_LINE = Regex("""^(\s*(?:[-*+]|\d+[.)])\s+\[)([ xX])(\]\s+.*)$""")
    private val BLOCKED_CONTAINER_TAGS = setOf(
        "script", "style", "svg", "math", "iframe", "object", "embed",
        "applet", "noscript", "template", "textarea", "title", "xmp"
    )
    private val ALLOWED_HTML_TAGS = setOf(
        "a", "p", "br", "hr", "h1", "h2", "h3", "h4", "h5", "h6",
        "strong", "b", "em", "i", "del", "s", "ins", "u", "mark",
        "code", "pre", "blockquote", "ul", "ol", "li", "input",
        "table", "thead", "tbody", "tr", "th", "td",
        "img", "details", "summary", "kbd", "sup", "sub",
        "span", "div", "section", "dl", "dt", "dd"
    )
    private val GLOBAL_SAFE_ATTRS = setOf("id", "class", "title")
    private val TAG_SAFE_ATTRS: Map<String, Set<String>> = mapOf(
        "a" to setOf("href", "rel"),
        "img" to setOf("src", "alt", "width", "height"),
        "ol" to setOf("start"),
        "input" to setOf("type", "checked", "disabled"),
        "th" to setOf("align", "colspan", "rowspan"),
        "td" to setOf("align", "colspan", "rowspan"),
        "details" to setOf("open")
    )
    private val REGEX_DATA_IMAGE_BASE64 =
        Regex("""^data:image/(?:png|jpeg|gif|webp);base64,[A-Za-z0-9+/=\s]+$""", RegexOption.IGNORE_CASE)
    private val REGEX_NUM_ENTITY = Regex("""&#(\d+);?|&#x([0-9a-fA-F]+);?""")
    private val REGEX_PRE_CODE_SPLIT = Regex("""(?=<pre>|<code>)|(?<=</pre>|</code>)""")
    private val REGEX_HIGHLIGHT = Regex("""==([^=\n]+)==""")
    private val REGEX_CALLOUT =
        Regex("""<blockquote>\s*<p>\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)\](?:<br\s*/?>|\s)*""")
    private val REGEX_CHECKBOX = Regex("""<input\s+type="checkbox"([^>]*)>""")
    private val REGEX_CODE_BLOCK =
        Regex("""<pre><code(?:\s+class="language-([^"]*)")?>([\s\S]*?)</code></pre>""")
    private val REGEX_BOX_DRAWING = Regex("""[\u2500-\u257F]""")
    private val REGEX_DIAGRAM_HINT = Regex("""[\u2500-\u257F▼▲▶◀▽△▷◁]""")

    fun slugify(text: String): String {
        val sb = StringBuilder()
        var lastDash = false
        for (ch in text.trim().lowercase()) {
            if (ch.isLetterOrDigit() && ch.code < 128) {
                sb.append(ch)
                lastDash = false
            } else if ((ch.isWhitespace() || ch == '-' || ch == '_') && !lastDash && sb.isNotEmpty()) {
                sb.append('-')
                lastDash = true
            }
        }
        return sb.toString().trim('-')
    }

    fun extractHeadings(markdown: String): List<MarkdownHeading> {
        val doc = headingParser.parse(markdown)
        val out = mutableListOf<MarkdownHeading>()
        val seen = mutableMapOf<String, Int>()

        doc.accept(object : AbstractVisitor() {
            override fun visit(heading: Heading) {
                val textBuf = StringBuilder()
                heading.accept(object : AbstractVisitor() {
                    override fun visit(text: Text) {
                        textBuf.append(text.literal)
                    }

                    override fun visit(code: Code) {
                        textBuf.append(code.literal)
                    }

                    override fun visit(softLineBreak: SoftLineBreak) {
                        textBuf.append(' ')
                    }
                })
                val title = textBuf.toString().trim()
                if (title.isNotEmpty()) {
                    val base = slugify(title).ifEmpty { "section" }
                    val count = seen[base] ?: 0
                    val slug = if (count == 0) base else "$base-$count"
                    seen[base] = count + 1
                    val lineIdx = heading.sourceSpans.firstOrNull()?.lineIndex ?: 0
                    out.add(MarkdownHeading(heading.level, title, slug, lineIdx))
                }
            }
        })
        return out
    }

    /**
     * Toggles the N-th GFM task list checkbox (`- [ ]` / `- [x]`) in raw Markdown source.
     */
    fun toggleTaskCheckbox(markdown: String, checkboxIndex: Int, checked: Boolean): String {
        if (checkboxIndex < 0) return markdown
        val lines = markdown.split("\n").toMutableList()
        var inFence = false
        var fenceMarker = ""
        var currentIdx = 0

        for (i in lines.indices) {
            val trimmed = lines[i].trimStart()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                val marker = trimmed.take(3)
                if (!inFence) {
                    inFence = true
                    fenceMarker = marker
                } else if (marker == fenceMarker) {
                    inFence = false
                    fenceMarker = ""
                }
                continue
            }
            if (inFence) continue

            val match = REGEX_TASK_LINE.matchEntire(lines[i])
            if (match != null) {
                if (currentIdx == checkboxIndex) {
                    val mark = if (checked) "x" else " "
                    lines[i] = "${match.groupValues[1]}$mark${match.groupValues[3]}"
                    return lines.joinToString("\n")
                }
                currentIdx++
            }
        }
        return markdown
    }

    fun renderBodyHtml(markdown: String, bridgeToken: String = ""): String {
        if (markdown.isBlank()) {
            return "<p class=\"md-empty\">Empty Markdown document. Switch to <b>Edit</b> or <b>Split</b> to start writing, or tap <b>Import</b>.</p>"
        }

        val normalizedMd = protectBoxDrawingDiagrams(markdown)
        val (preProcessed, mathPlaceholders) = protectMathBlocks(normalizedMd)
        val doc = previewParser.parse(preProcessed)

        val frontmatterHtml = buildFrontmatterHtml(doc)
        var html = renderer.render(doc)
        html = sanitizeUnsafeTags(html)
        html = applyHighlightSyntax(html)
        html = restoreMathBlocks(html, mathPlaceholders)
        html = transformCallouts(html)
        html = instrumentTaskCheckboxes(html, bridgeToken)
        html = wrapCodeBlocks(html, bridgeToken)

        return frontmatterHtml + html
    }

    fun renderFullHtml(markdown: String, isDark: Boolean, bridgeToken: String = ""): String {
        val body = renderBodyHtml(markdown, bridgeToken)
        val bg = if (isDark) "#0B1220" else "#F5F6F8"
        val card = if (isDark) "#111B2E" else "#FFFFFF"
        val alt = if (isDark) "#1E293B" else "#E9EEF5"
        val border = if (isDark) "#2B3B55" else "#CBD5E1"
        val text = if (isDark) "#F8FAFC" else "#0F172A"
        val muted = if (isDark) "#94A3B8" else "#475569"
        val accent = if (isDark) "#3B82F6" else "#2563EB"
        val codeBg = if (isDark) "#162238" else "#F1F5F9"
        val inlineCodeFg = if (isDark) "#FDBA74" else "#B45309"
        val markBg = if (isDark) "#713F12" else "#FEF08A"
        val kw = if (isDark) "#C084FC" else "#7E22CE"
        val str = if (isDark) "#4ADE80" else "#15803D"
        val com = if (isDark) "#94A3B8" else "#64748B"
        val num = if (isDark) "#FB923C" else "#C2410C"
        val typ = if (isDark) "#38BDF8" else "#0369A1"

        return """
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width, initial-scale=1.0"/>
<style>
  @font-face {
    font-family: "RamNotesMono";
    src: url("https://appassets.androidplatform.net/assets/fonts/DejaVuSansMono.ttf") format("truetype");
    font-weight: normal;
    font-style: normal;
  }
  :root { color-scheme: ${if (isDark) "dark" else "light"}; }
  * { box-sizing: border-box; }
  body {
    margin: 0;
    padding: 16px 16px 40px 16px;
    background: $bg;
    color: $text;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    font-size: 15px;
    line-height: 1.62;
    word-wrap: break-word;
  }
  .md-empty { color: $muted; font-style: italic; }
  h1, h2, h3, h4, h5, h6 {
    margin: 1.15em 0 0.45em 0;
    line-height: 1.28;
    font-weight: 700;
  }
  h1 { font-size: 1.75em; padding-bottom: 6px; border-bottom: 1px solid $border; }
  h2 { font-size: 1.4em; padding-bottom: 4px; border-bottom: 1px solid $border; }
  h3 { font-size: 1.18em; }
  h4 { font-size: 1.05em; }
  p { margin: 0.6em 0; }
  a { color: $accent; text-decoration: underline; }
  code {
    font-family: "RamNotesMono", "Roboto Mono", "Noto Sans Mono", "Droid Sans Mono", ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    font-size: 0.88em;
    background: $codeBg;
    color: $inlineCodeFg;
    padding: 2px 5px;
    border-radius: 5px;
    font-variant-ligatures: none;
    font-feature-settings: "liga" 0, "calt" 0;
  }
  .md-code-card {
    margin: 12px 0;
    border: 1px solid $border;
    border-radius: 10px;
    background: $card;
    overflow: hidden;
  }
  .md-code-hdr {
    display: flex;
    justify-content: space-between;
    align-items: center;
    padding: 5px 12px;
    background: $alt;
    border-bottom: 1px solid $border;
    font-size: 12px;
    font-weight: 700;
    color: $muted;
  }
  .md-copy-btn {
    background: $card;
    color: $text;
    border: 1px solid $border;
    border-radius: 6px;
    padding: 2px 9px;
    font-size: 11px;
    font-weight: 700;
    cursor: pointer;
  }
  .md-code-card pre {
    margin: 0;
    padding: 12px;
    overflow-x: auto;
    -webkit-overflow-scrolling: touch;
    background: $card;
    white-space: pre;
    word-wrap: normal;
    overflow-wrap: normal;
    word-break: normal;
    tab-size: 4;
  }
  .md-code-card pre code {
    display: inline-block;
    min-width: 100%;
    background: transparent;
    color: $text;
    padding: 0;
    font-size: 12.5px;
    line-height: 1.15;
    white-space: pre;
    word-wrap: normal;
    overflow-wrap: normal;
    word-break: normal;
    font-variant-ligatures: none;
    font-feature-settings: "liga" 0, "calt" 0;
  }
  .md-code-card pre code.language-diagram {
    line-height: 1.08;
  }
  .md-mono-cell {
    display: inline-block;
    width: 1ch;
    text-align: center;
    font-size: 0.86em;
    line-height: 1;
    vertical-align: baseline;
    overflow: hidden;
  }
  blockquote {
    margin: 10px 0;
    padding: 8px 14px;
    border-left: 4px solid $accent;
    background: $alt;
    border-radius: 0 8px 8px 0;
    color: $text;
  }
  blockquote > :first-child { margin-top: 0; }
  blockquote > :last-child { margin-bottom: 0; }
  .md-callout-note { border-left-color: #2563EB; }
  .md-callout-tip { border-left-color: #16A34A; }
  .md-callout-important { border-left-color: #9333EA; }
  .md-callout-warning { border-left-color: #D97706; }
  .md-callout-caution { border-left-color: #64748B; }
  .md-callout-badge {
    display: inline-block;
    font-size: 11px;
    font-weight: 800;
    letter-spacing: 0.6px;
    margin-bottom: 4px;
    color: $accent;
  }
  table {
    width: 100%;
    border-collapse: collapse;
    margin: 12px 0;
    display: block;
    overflow-x: auto;
  }
  th, td {
    border: 1px solid $border;
    padding: 7px 11px;
  }
  th {
    background: $alt;
    font-weight: 700;
  }
  tr:nth-child(even) td {
    background: ${if (isDark) "#162238" else "#F8FAFC"};
  }
  ul, ol { padding-left: 22px; margin: 6px 0; }
  li { margin: 3px 0; }
  input[type="checkbox"] {
    width: 16px;
    height: 16px;
    accent-color: $accent;
    vertical-align: middle;
    margin-right: 6px;
  }
  hr {
    border: none;
    border-top: 1px solid $border;
    margin: 16px 0;
  }
  mark {
    background: $markBg;
    color: $text;
    padding: 1px 4px;
    border-radius: 3px;
  }
  kbd {
    font-family: ui-monospace, monospace;
    font-size: 0.85em;
    padding: 2px 6px;
    border: 1px solid $border;
    border-bottom-width: 2px;
    border-radius: 5px;
    background: $alt;
  }
  img {
    max-width: 100%;
    height: auto;
    border-radius: 8px;
  }
  details {
    background: $card;
    border: 1px solid $border;
    border-radius: 8px;
    padding: 8px 12px;
    margin: 8px 0;
  }
  summary {
    font-weight: 700;
    cursor: pointer;
  }
  .md-frontmatter {
    background: $alt;
    border: 1px solid $border;
    border-radius: 10px;
    padding: 8px 12px;
    margin-bottom: 14px;
    font-size: 13px;
  }
  .md-frontmatter-title {
    font-size: 11px;
    font-weight: 800;
    text-transform: uppercase;
    letter-spacing: 0.5px;
    color: $muted;
    margin-bottom: 4px;
  }
  .md-math-inline {
    font-family: "Times New Roman", Georgia, serif;
    background: $codeBg;
    padding: 1px 5px;
    border-radius: 4px;
  }
  .md-math-block {
    margin: 12px 0;
    padding: 12px 16px;
    background: $card;
    border: 1px solid $border;
    border-radius: 10px;
    text-align: center;
    font-family: "Times New Roman", Georgia, serif;
    font-size: 1.08em;
    overflow-x: auto;
  }
  .footnotes {
    margin-top: 22px;
    padding-top: 10px;
    border-top: 1px solid $border;
    font-size: 0.9em;
    color: $muted;
  }
  .syn-kw { color: $kw; font-weight: 700; }
  .syn-str { color: $str; }
  .syn-com { color: $com; font-style: italic; }
  .syn-num { color: $num; }
  .syn-typ { color: $typ; }
</style>
</head>
<body>
$body
<script>
function mdNormalizeMonoCells(block) {
  var walker = document.createTreeWalker(block, NodeFilter.SHOW_TEXT, null);
  var nodes = [];
  var n;
  while ((n = walker.nextNode())) {
    if (/[▼▲▶◀▽△▷◁◆◇●○■□]/.test(n.nodeValue)) nodes.push(n);
  }
  nodes.forEach(function(textNode) {
    var val = textNode.nodeValue;
    var frag = document.createDocumentFragment();
    var last = 0;
    for (var i = 0; i < val.length; i++) {
      var ch = val[i];
      if ('▼▲▶◀▽△▷◁◆◇●○■□'.indexOf(ch) !== -1) {
        if (i > last) frag.appendChild(document.createTextNode(val.slice(last, i)));
        var span = document.createElement('span');
        span.className = 'md-mono-cell';
        span.textContent = ch;
        frag.appendChild(span);
        last = i + 1;
      }
    }
    if (last < val.length) frag.appendChild(document.createTextNode(val.slice(last)));
    textNode.parentNode.replaceChild(frag, textNode);
  });
}
function mdHighlightCodeBlocks() {
  var kws = new Set(["fn","let","mut","pub","struct","enum","impl","trait","for","while","loop","if","else","match","return","use","mod","crate","where","async","await","fun","val","var","class","object","interface","data","sealed","override","def","import","from","as","with","try","except","finally","lambda","yield","function","const","export","default","switch","case","break","continue","new","SELECT","FROM","WHERE","INSERT","INTO","VALUES","UPDATE","SET","DELETE","CREATE","TABLE","ALTER","JOIN","ON","ORDER","BY","GROUP","true","false","null","None","Some","Ok","Err","self","Self","this","super"]);
  var plainLangs = new Set(["", "code", "text", "txt", "plain", "ascii", "diagram", "mermaid"]);
  document.querySelectorAll('.md-code-card pre code').forEach(function(block) {
    var src = block.textContent || '';
    var langMatch = (block.className || '').match(/language-([^\s]+)/);
    var lang = langMatch ? langMatch[1].toLowerCase() : '';
    if (plainLangs.has(lang) || /[\u2500-\u257F]/.test(src)) {
      if (/[\u2500-\u257F]/.test(src)) block.style.lineHeight = '1.08';
      mdNormalizeMonoCells(block);
      return;
    }
    var parts = [];
    var i = 0;
    function esc(s) { return s.replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;'); }
    while (i < src.length) {
      var ch = src[i];
      if ((ch === '/' && src[i+1] === '/') || (ch === '-' && src[i+1] === '-') || ch === '#') {
        var s = i; while (i < src.length && src[i] !== '\n') i++;
        parts.push('<span class="syn-com">' + esc(src.slice(s, i)) + '</span>'); continue;
      }
      if (ch === '/' && src[i+1] === '*') {
        var s = i; i += 2; while (i + 1 < src.length && !(src[i] === '*' && src[i+1] === '/')) i++;
        i = Math.min(i + 2, src.length);
        parts.push('<span class="syn-com">' + esc(src.slice(s, i)) + '</span>'); continue;
      }
      if (ch === '"' || ch === "'") {
        var q = ch, s = i; i++;
        while (i < src.length) {
          if (src[i] === '\\' && i + 1 < src.length) { i += 2; continue; }
          if (src[i] === q) { i++; break; }
          i++;
        }
        parts.push('<span class="syn-str">' + esc(src.slice(s, i)) + '</span>'); continue;
      }
      if (ch >= '0' && ch <= '9' && (i === 0 || !/[A-Za-z0-9_]/.test(src[i-1]))) {
        var s = i; while (i < src.length && /[A-Za-z0-9_.]/.test(src[i])) i++;
        parts.push('<span class="syn-num">' + esc(src.slice(s, i)) + '</span>'); continue;
      }
      if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch === '_') {
        var s = i; while (i < src.length && /[A-Za-z0-9_]/.test(src[i])) i++;
        var w = src.slice(s, i);
        if (kws.has(w)) parts.push('<span class="syn-kw">' + esc(w) + '</span>');
        else if (w[0] >= 'A' && w[0] <= 'Z') parts.push('<span class="syn-typ">' + esc(w) + '</span>');
        else parts.push(esc(w));
        continue;
      }
      var plainStart = i;
      while (i < src.length) {
        var c2 = src[i];
        if ((c2 >= 'A' && c2 <= 'Z') || (c2 >= 'a' && c2 <= 'z') || (c2 >= '0' && c2 <= '9') ||
            c2 === '_' || c2 === '/' || c2 === '-' || c2 === '#' || c2 === '"' || c2 === "'") {
          break;
        }
        i++;
      }
      if (i === plainStart) i++;
      parts.push(esc(src.slice(plainStart, i)));
    }
    block.innerHTML = parts.join('');
    mdNormalizeMonoCells(block);
  });
}
mdHighlightCodeBlocks();
function mdUpdateBody(bodyHtml) {
  var y = window.scrollY;
  document.body.innerHTML = bodyHtml;
  mdHighlightCodeBlocks();
  window.scrollTo(0, y);
}
function mdCopyCode(btn, token) {
  var card = btn.closest('.md-code-card');
  var code = card ? card.querySelector('pre code') : null;
  if (code && window.MdBridge) {
    window.MdBridge.copyCode(code.textContent || '', token || '');
    btn.textContent = 'Copied!';
    setTimeout(function(){ btn.textContent = 'Copy'; }, 1400);
  }
}
function mdScrollToAnchor(slug) {
  var el = document.getElementById(slug);
  if (el) el.scrollIntoView({ behavior: 'smooth', block: 'start' });
}
</script>
</body>
</html>
        """.trimIndent()
    }

    private fun buildFrontmatterHtml(doc: Node): String {
        val visitor = YamlFrontMatterVisitor()
        doc.accept(visitor)
        if (visitor.data.isEmpty()) return ""
        val rows = visitor.data.entries.joinToString("") { (k, vals) ->
            "<div><b>${escapeHtml(k)}:</b> ${escapeHtml(vals.joinToString(", "))}</div>"
        }
        return "<div class=\"md-frontmatter\"><div class=\"md-frontmatter-title\">Frontmatter</div>$rows</div>"
    }

    /**
     * Wraps unfenced contiguous Unicode box-drawing ASCII diagrams in a fenced `diagram`
     * code block for preview rendering so CommonMark does not collapse spaces or wrap lines.
     */
    private fun protectBoxDrawingDiagrams(markdown: String): String {
        val lines = markdown.split("\n")
        val out = ArrayList<String>(lines.size + 8)
        var i = 0
        var inFence = false
        var fenceMarker = ""

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                val markerChar = trimmed[0]
                var len = 0
                while (len < trimmed.length && trimmed[len] == markerChar) len++
                val marker = trimmed.substring(0, len)
                if (!inFence) {
                    inFence = true
                    fenceMarker = marker
                } else if (trimmed.startsWith(fenceMarker) && trimmed.substring(fenceMarker.length).isBlank()) {
                    inFence = false
                    fenceMarker = ""
                }
                out.add(line)
                i++
                continue
            }

            if (inFence) {
                out.add(line)
                i++
                continue
            }

            if (REGEX_DIAGRAM_HINT.containsMatchIn(line)) {
                var j = i
                var boxLineCount = 0
                while (j < lines.size) {
                    val cur = lines[j]
                    val curTrimmed = cur.trimStart()
                    if (cur.isBlank() || curTrimmed.startsWith("```") || curTrimmed.startsWith("~~~")) {
                        break
                    }
                    if (REGEX_BOX_DRAWING.containsMatchIn(cur)) {
                        boxLineCount++
                    }
                    j++
                }
                if (boxLineCount >= 2 && j - i >= 2) {
                    out.add("````diagram")
                    for (k in i until j) {
                        out.add(lines[k])
                    }
                    out.add("````")
                    i = j
                    continue
                }
            }

            out.add(line)
            i++
        }
        return out.joinToString("\n")
    }

    private fun protectMathBlocks(markdown: String): Pair<String, List<Pair<Boolean, String>>> {
        val placeholders = mutableListOf<Pair<Boolean, String>>()
        val out = StringBuilder()
        var i = 0
        var inFence = false
        var fenceChar = ' '
        while (i < markdown.length) {
            if ((i == 0 || markdown[i - 1] == '\n') &&
                (markdown.startsWith("```", i) || markdown.startsWith("~~~", i))
            ) {
                val ch = markdown[i]
                if (!inFence) {
                    inFence = true
                    fenceChar = ch
                } else if (ch == fenceChar) {
                    inFence = false
                }
            }
            if (!inFence && markdown.startsWith("$$", i)) {
                val end = markdown.indexOf("$$", i + 2)
                if (end > i + 2) {
                    val idx = placeholders.size
                    placeholders.add(true to markdown.substring(i + 2, end).trim())
                    out.append("MDMATHBLOCKPLACEHOLDER${idx}END")
                    i = end + 2
                    continue
                }
            }
            if (!inFence && markdown[i] == '$' && (i == 0 || markdown[i - 1] != '\\')) {
                val end = markdown.indexOf('$', i + 1)
                if (end > i + 1 && !markdown.substring(i + 1, end).contains('\n')) {
                    val idx = placeholders.size
                    placeholders.add(false to markdown.substring(i + 1, end).trim())
                    out.append("MDMATHINLINEPLACEHOLDER${idx}END")
                    i = end + 1
                    continue
                }
            }
            out.append(markdown[i])
            i++
        }
        return out.toString() to placeholders
    }

    private fun restoreMathBlocks(html: String, placeholders: List<Pair<Boolean, String>>): String {
        var res = html
        placeholders.forEachIndexed { idx, (isBlock, raw) ->
            val formatted = escapeHtml(formatMathUnicode(raw))
            if (isBlock) {
                res = res.replace(
                    "<p>MDMATHBLOCKPLACEHOLDER${idx}END</p>",
                    "<div class=\"md-math-block\">$formatted</div>"
                )
                res = res.replace(
                    "MDMATHBLOCKPLACEHOLDER${idx}END",
                    "<div class=\"md-math-block\">$formatted</div>"
                )
            } else {
                res = res.replace(
                    "MDMATHINLINEPLACEHOLDER${idx}END",
                    "<span class=\"md-math-inline\">$formatted</span>"
                )
            }
        }
        return res
    }

    fun formatMathUnicode(raw: String): String {
        var s = raw.trim()
        val replacements = listOf(
            "\\alpha" to "α", "\\beta" to "β", "\\gamma" to "γ", "\\delta" to "δ",
            "\\epsilon" to "ε", "\\theta" to "θ", "\\lambda" to "λ", "\\mu" to "μ",
            "\\pi" to "π", "\\sigma" to "σ", "\\phi" to "φ", "\\omega" to "ω",
            "\\Delta" to "Δ", "\\Sigma" to "Σ", "\\Omega" to "Ω", "\\infty" to "∞",
            "\\sum" to "∑", "\\prod" to "∏", "\\int" to "∫", "\\sqrt" to "√",
            "\\partial" to "∂", "\\nabla" to "∇", "\\times" to "×", "\\cdot" to "·",
            "\\div" to "÷", "\\pm" to "±", "\\leq" to "≤", "\\geq" to "≥",
            "\\neq" to "≠", "\\approx" to "≈", "\\equiv" to "≡", "\\in" to "∈",
            "\\notin" to "∉", "\\subset" to "⊂", "\\subseteq" to "⊆",
            "\\cup" to "∪", "\\cap" to "∩", "\\forall" to "∀", "\\exists" to "∃",
            "\\rightarrow" to "→", "\\leftarrow" to "←", "\\Rightarrow" to "⇒",
            "\\Leftrightarrow" to "⇔", "\\to" to "→", "\\land" to "∧",
            "\\lor" to "∨", "\\neg" to "¬", "\\ldots" to "…", "\\cdots" to "⋯"
        )
        for ((pat, rep) in replacements) {
            s = s.replace(pat, rep)
        }
        return s
    }

    /**
     * Stateful allowlist HTML tag/attribute sanitizer.
     * Drops blocked container bodies (`script`, `svg`, `iframe`, etc.), removes all
     * non-allowlisted tags/attributes (including `/`-delimited attributes), and
     * entity-decodes URLs in `href`/`src` before validating safe schemes.
     */
    private fun sanitizeUnsafeTags(html: String): String {
        val out = StringBuilder(html.length)
        val n = html.length
        var i = 0
        while (i < n) {
            val ch = html[i]
            if (ch != '<') {
                out.append(ch)
                i++
                continue
            }
            if (i + 3 < n && html.startsWith("<!--", i)) {
                val endComment = html.indexOf("-->", i + 4)
                i = if (endComment >= 0) endComment + 3 else n
                continue
            }
            var j = i + 1
            while (j < n && html[j].isWhitespace()) j++
            val isClosing = j < n && html[j] == '/'
            if (isClosing) {
                j++
                while (j < n && html[j].isWhitespace()) j++
            }
            val nameStart = j
            while (j < n && (html[j].isLetterOrDigit() || html[j] == '-' || html[j] == ':')) {
                j++
            }
            val tagName = html.substring(nameStart, j).lowercase()
            if (tagName.isEmpty()) {
                out.append("&lt;")
                i++
                continue
            }
            val tagEnd = findTagClose(html, j)
            if (tagEnd < j) {
                if (!isClosing && tagName in BLOCKED_CONTAINER_TAGS) {
                    break
                }
                out.append("&lt;")
                i++
                continue
            }
            if (!isClosing && tagName in BLOCKED_CONTAINER_TAGS) {
                val closeTagIdx = findClosingContainerTag(html, tagEnd + 1, tagName)
                i = if (closeTagIdx >= 0) closeTagIdx else n
                continue
            }
            if (tagName !in ALLOWED_HTML_TAGS) {
                i = (tagEnd + 1).coerceAtMost(n)
                continue
            }
            if (isClosing) {
                out.append("</").append(tagName).append('>')
                i = (tagEnd + 1).coerceAtMost(n)
                continue
            }

            val rawAttrs = html.substring(j, tagEnd)
            val attrsClean = sanitizeAttributes(tagName, rawAttrs)
            val selfClose = (tagName == "br" || tagName == "hr" || tagName == "img" || tagName == "input") &&
                rawAttrs.trimEnd().endsWith('/')
            out.append('<').append(tagName).append(attrsClean)
            if (selfClose && tagName != "input") {
                out.append(" /")
            }
            out.append('>')
            i = (tagEnd + 1).coerceAtMost(n)
        }
        return out.toString()
    }

    private fun findTagClose(html: String, start: Int): Int {
        var i = start
        var quote = '\u0000'
        while (i < html.length) {
            val c = html[i]
            if (quote != '\u0000') {
                if (c == quote) quote = '\u0000'
            } else {
                if (c == '"' || c == '\'') {
                    quote = c
                } else if (c == '>') {
                    return i
                }
            }
            i++
        }
        return -1
    }

    private fun findClosingContainerTag(html: String, start: Int, tagName: String): Int {
        var idx = start
        val len = html.length
        while (idx < len) {
            val lt = html.indexOf('<', idx)
            if (lt < 0) return -1
            var p = lt + 1
            while (p < len && html[p].isWhitespace()) p++
            if (p < len && html[p] == '/') {
                p++
                while (p < len && html[p].isWhitespace()) p++
                val s = p
                while (p < len && (html[p].isLetterOrDigit() || html[p] == '-')) p++
                if (html.substring(s, p).equals(tagName, ignoreCase = true)) {
                    val gt = html.indexOf('>', p)
                    return if (gt >= 0) gt + 1 else len
                }
            }
            idx = lt + 1
        }
        return -1
    }

    private fun sanitizeAttributes(tagName: String, rawAttrs: String): String {
        val allowedForTag = TAG_SAFE_ATTRS[tagName].orEmpty()
        val sb = StringBuilder()
        var i = 0
        val len = rawAttrs.length
        while (i < len) {
            while (i < len && (rawAttrs[i] <= ' ' || rawAttrs[i] == '/')) {
                i++
            }
            if (i >= len) break
            val nameStart = i
            while (i < len && rawAttrs[i] > ' ' && rawAttrs[i] != '=' && rawAttrs[i] != '/' && rawAttrs[i] != '>') {
                i++
            }
            val attrName = rawAttrs.substring(nameStart, i).lowercase()
            while (i < len && rawAttrs[i] <= ' ') i++
            var hasValue = false
            var attrVal = ""
            if (i < len && rawAttrs[i] == '=') {
                hasValue = true
                i++
                while (i < len && rawAttrs[i] <= ' ') i++
                if (i < len && (rawAttrs[i] == '"' || rawAttrs[i] == '\'')) {
                    val q = rawAttrs[i]
                    i++
                    val valStart = i
                    while (i < len && rawAttrs[i] != q) i++
                    attrVal = rawAttrs.substring(valStart, i)
                    if (i < len && rawAttrs[i] == q) i++
                } else {
                    val valStart = i
                    while (i < len && rawAttrs[i] > ' ' && rawAttrs[i] != '>') i++
                    attrVal = rawAttrs.substring(valStart, i)
                }
            }
            if (attrName.isEmpty() || (attrName !in GLOBAL_SAFE_ATTRS && attrName !in allowedForTag)) {
                continue
            }
            if (tagName == "input" && attrName == "type") {
                val decodedType = decodeHtmlEntities(attrVal).trim().lowercase()
                if (decodedType != "checkbox") continue
                sb.append(" type=\"checkbox\"")
                continue
            }
            if (attrName == "href" || attrName == "src") {
                val cleanUrl = sanitizeUrlAttribute(attrVal)
                sb.append(' ').append(attrName).append("=\"").append(escapeHtml(cleanUrl)).append('"')
                continue
            }
            if (hasValue) {
                val decoded = decodeHtmlEntities(attrVal)
                sb.append(' ').append(attrName).append("=\"").append(escapeHtml(decoded)).append('"')
            } else {
                sb.append(' ').append(attrName)
            }
        }
        return sb.toString()
    }

    private fun decodeHtmlEntities(input: String): String {
        var s = input
            .replace("&colon;", ":", ignoreCase = true)
            .replace("&tab;", "\t", ignoreCase = true)
            .replace("&newline;", "\n", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&apos;", "'", ignoreCase = true)
            .replace("&#39;", "'")
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)
        s = REGEX_NUM_ENTITY.replace(s) { m ->
            val dec = m.groupValues[1]
            val hex = m.groupValues[2]
            val cp = if (dec.isNotEmpty()) dec.toIntOrNull(10) else hex.toIntOrNull(16)
            if (cp != null && cp in 1..0x10FFFF) {
                String(Character.toChars(cp))
            } else {
                ""
            }
        }
        return s
    }

    private fun sanitizeUrlAttribute(raw: String): String {
        val decoded = decodeHtmlEntities(raw).trim()
        val normalized = buildString(decoded.length) {
            for (c in decoded) {
                if (c > ' ') append(c)
            }
        }
        val lower = normalized.lowercase()
        if (normalized.isEmpty()) return "#"
        if (normalized.startsWith("#")) return decoded
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")) {
            return decoded
        }
        if (REGEX_DATA_IMAGE_BASE64.matches(normalized)) {
            return normalized
        }
        // Allow relative URLs only if no scheme colon precedes path separators/query/fragment
        val firstSpecial = lower.indexOfAny(charArrayOf(':', '/', '?', '#'))
        if (firstSpecial < 0 || lower[firstSpecial] != ':') {
            return decoded
        }
        return "#blocked"
    }

    private fun applyHighlightSyntax(html: String): String {
        // Apply ==highlight== outside <pre>/<code> tags
        val parts = html.split(REGEX_PRE_CODE_SPLIT)
        return parts.joinToString("") { part ->
            if (part.startsWith("<pre>") || part.startsWith("<code>")) {
                part
            } else {
                part.replace(REGEX_HIGHLIGHT, "<mark>$1</mark>")
            }
        }
    }

    private fun transformCallouts(html: String): String {
        return REGEX_CALLOUT.replace(html) { m ->
            val kind = m.groupValues[1]
            "<blockquote class=\"md-callout-${kind.lowercase()}\"><div class=\"md-callout-badge\">$kind</div><p>"
        }
    }

    private fun instrumentTaskCheckboxes(html: String, bridgeToken: String): String {
        var idx = 0
        val safeToken = escapeHtml(bridgeToken)
        return REGEX_CHECKBOX.replace(html) { m ->
            val attrs = m.groupValues[1].replace("disabled=\"\"", "").replace("disabled", "")
            val cur = idx++
            "<input type=\"checkbox\"$attrs onclick=\"if(window.MdBridge)window.MdBridge.toggleTask($cur, this.checked, '$safeToken')\">"
        }
    }

    private fun wrapCodeBlocks(html: String, bridgeToken: String): String {
        val safeToken = escapeHtml(bridgeToken)
        return REGEX_CODE_BLOCK.replace(html) { m ->
            val lang = m.groupValues[1].ifBlank { "code" }
            val codeHtml = m.groupValues[2]
            "<div class=\"md-code-card\"><div class=\"md-code-hdr\"><span>${escapeHtml(lang)}</span><button class=\"md-copy-btn\" onclick=\"mdCopyCode(this, '$safeToken')\">Copy</button></div><pre><code class=\"language-${escapeHtml(lang)}\">$codeHtml</code></pre></div>"
        }
    }

    private fun escapeHtml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}
