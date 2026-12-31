package dev.tether.app

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import dev.tether.app.data.BridgeEvent
import dev.tether.app.data.BridgeJson
import dev.tether.app.data.Item
import dev.tether.app.data.OpenSession
import dev.tether.app.data.Pairing
import dev.tether.app.data.SessionState
import dev.tether.app.data.SessionSummary
import dev.tether.app.data.missedSince
import dev.tether.app.ui.Block
import dev.tether.app.ui.inlineMarkdown
import dev.tether.app.ui.parseMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {
    private val print = "ab".repeat(32)
    private val token = "t".repeat(43)

    @Test
    fun `a pairing link is read in full`() {
        val pairing = Pairing.parse("tether://pair?h=192.168.1.5&h=my-pc.local&p=8765&t=$token&f=$print&n=My+PC")
        assertEquals(Pairing("My PC", listOf("192.168.1.5", "my-pc.local"), 8765, token, print), pairing)
    }

    @Test
    fun `anything without a full fingerprint, token or address is refused`() {
        assertNull(Pairing.parse("https://example.com"))
        assertNull(Pairing.parse("tether://pair?h=1.2.3.4&p=8765&t=$token&f=abcd"))
        assertNull(Pairing.parse("tether://pair?h=1.2.3.4&p=8765&t=short&f=$print"))
        assertNull(Pairing.parse("tether://pair?p=8765&t=$token&f=$print"))
        assertNull(Pairing.parse("tether://pair?h=1.2.3.4&p=99999&t=$token&f=$print"))
        assertNull(Pairing.parse("tether://pair?h=%zz&p=8765&t=$token&f=$print"))
    }

    @Test
    fun `events from the bridge are understood`() {
        val event = BridgeJson.decodeFromString<BridgeEvent>(
            """{"type":"items","sessionId":"s","items":[
               {"id":"1","kind":"user","text":"hi","ts":1,"added":"later"},
               {"id":"2","kind":"tool","ts":2,"name":"Bash","title":"ls","input":"ls","output":"","status":"running"}]}""",
        )
        assertEquals(
            BridgeEvent.Items("s", listOf(Item.User("1", 1, "hi"), Item.Tool("2", 2, "Bash", "ls", "ls", "", "running"))),
            event,
        )
        assertEquals(BridgeEvent.SessionsChanged, BridgeJson.decodeFromString<BridgeEvent>("""{"type":"sessions_changed"}"""))
    }

    @Test
    fun `a finished item replaces its draft and applying it twice changes nothing`() {
        val done = BridgeEvent.Items("s", listOf(Item.Assistant("a", 1, "Hello there")))
        val start = OpenSession("s").apply(BridgeEvent.Partial("s", 0, "Hel")).apply(BridgeEvent.Partial("s", 3, "lo"))
        assertEquals("Hello", start.partial)
        assertEquals("a gap is ignored", "Hello", start.apply(BridgeEvent.Partial("s", 9, "zz")).partial)
        assertEquals("another session is ignored", start, start.apply(done.copy(sessionId = "other")))
        val once = start.apply(done)
        assertEquals("" to 1, once.partial to once.items.size)
        assertEquals(once, once.apply(done))
    }

    @Test
    fun `blocks are told apart`() {
        val blocks = parseMarkdown(
            """
            ## Title
            First line
            second line

            - one
              more of one
              - nested
            2. two

            | A | B |
            |---|:-:|
            | 1 | x \| y |

            > quoted
            ---
            ```kotlin
            val a = "**not bold**"
            ```
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                Block.Heading(2, "Title"),
                Block.Paragraph("First line\nsecond line"),
                Block.ListItem(0, "•", "one\nmore of one"),
                Block.ListItem(1, "•", "nested"),
                Block.ListItem(0, "2.", "two"),
                Block.Table(listOf(listOf("A", "B"), listOf("1", "x | y"))),
                Block.Quote("quoted"),
                Block.Rule,
                Block.Code("val a = \"**not bold**\""),
            ),
            blocks,
        )
    }

    @Test
    fun `an unclosed code block still shows while a reply is arriving`() {
        assertEquals(listOf(Block.Paragraph("Run:"), Block.Code("npm i")), parseMarkdown("Run:\n```sh\nnpm i"))
    }

    @Test
    fun `inline marks are removed and names with underscores or stars are kept`() {
        fun plain(text: String) = inlineMarkdown(text, SpanStyle(), SpanStyle()).text
        assertEquals("bold and italic and code", plain("**bold** and *italic* and `code`"))
        assertEquals("snake_case_name and 2 * 3 * 4", plain("snake_case_name and 2 * 3 * 4"))
        assertEquals("a ** b", plain("a ** b"))
        assertEquals("see main.ts", plain("see [main.ts](src/main.ts#L4)"))
    }

    @Test
    fun `only web links can be opened`() {
        val text = inlineMarkdown("[a](https://a.example/x) [b](javascript:x) [c](file:///etc) https://b.example.", SpanStyle(), SpanStyle())
        val links = text.getLinkAnnotations(0, text.length).map { (it.item as LinkAnnotation.Url).url }
        assertEquals(listOf("https://a.example/x", "https://b.example"), links)
        assertTrue(text.text.endsWith("https://b.example."))
    }

    @Test
    fun `what happened while offline is worked out from the session list`() {
        fun session(id: String, state: SessionState) =
            SessionSummary(id = id, title = id, project = "p", updatedAt = 0, state = state)

        val before = listOf(
            session("asks", SessionState.Running),
            session("done", SessionState.Running),
            session("still waiting", SessionState.NeedsYou),
            session("quiet", SessionState.Idle),
        )
        val now = listOf(
            session("asks", SessionState.NeedsYou),
            session("done", SessionState.Idle),
            session("still waiting", SessionState.NeedsYou),
            session("quiet", SessionState.Idle),
            session("new and waiting", SessionState.NeedsYou),
            session("new and idle", SessionState.Idle),
        )
        assertEquals(
            listOf("asks" to "needs_you", "done" to "finished", "new and waiting" to "needs_you"),
            missedSince(before, now).map { it.sessionId to it.reason },
        )
        // With no earlier list there is no telling what is news, except that something waits.
        assertEquals(
            listOf("asks", "still waiting", "new and waiting"),
            missedSince(null, now).map { it.sessionId },
        )
    }
}
