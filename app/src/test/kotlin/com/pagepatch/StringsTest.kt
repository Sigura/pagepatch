package com.pagepatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Every translation (values-<lang>/strings.xml) has exactly the English keys, the same format arguments in each
 * string and plural item, and the plural forms its language needs: the Android texts and the shared Compose ones.
 */
class StringsTest {
    private val compose = File("../ui/src/commonMain/composeResources")
    private val roots = listOf(File("src/main/res"), compose)
    private val format = Regex("""%(\d+\$)?[-#+ 0,(]*\d*(\.\d+)?([a-zA-Z%])""")

    /** The format arguments of a text, by position and conversion; `%%` is no argument. */
    private fun args(text: String): List<String> {
        var next = 0
        return format.findAll(text).mapNotNull { m ->
            val conversion = m.groupValues[3]
            if (conversion == "%") return@mapNotNull null
            val index = m.groupValues[1].removeSuffix("$").toIntOrNull() ?: ++next
            "$index$conversion"
        }.sorted().toList()
    }

    /** name → texts: one for a string, one per quantity for a plural (key "name#quantity"). */
    private fun read(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val out = LinkedHashMap<String, String>()
        val children = doc.documentElement.childNodes
        for (i in 0 until children.length) {
            val e = children.item(i) as? Element ?: continue
            val name = e.getAttribute("name")
            when (e.tagName) {
                "string" -> out[name] = e.textContent
                "plurals" -> {
                    val items = e.getElementsByTagName("item")
                    for (k in 0 until items.length) (items.item(k) as Element).let { out["$name#${it.getAttribute("quantity")}"] = it.textContent }
                }
            }
        }
        return out
    }

    private val plurals = mapOf("ru" to setOf("one", "few", "many", "other"))

    @Test
    fun everyTranslationHasTheEnglishKeysAndFormatArguments() {
        val problems = ArrayList<String>()
        for (res in roots) check(res, problems)
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
    }

    private fun check(res: File, problems: MutableList<String>) {
        val english = read(File(res, "values/strings.xml"))
        val translations = res.listFiles { f -> f.name.startsWith("values-") && File(f, "strings.xml").exists() }.orEmpty()
        assertTrue("$res/values-ru is there", translations.any { it.name == "values-ru" })
        for (dir in translations) {
            val lang = dir.name.removePrefix("values-")
            val texts = read(File(dir, "strings.xml"))
            val names = { m: Map<String, String> -> m.keys.map { it.substringBefore('#') }.toSet() }
            (names(english) - names(texts)).forEach { problems.add("$lang: missing $it") }
            (names(texts) - names(english)).forEach { problems.add("$lang: not in English: $it") }
            for ((key, text) in texts) {
                val name = key.substringBefore('#')
                val reference = english[key] ?: english["$name#other"] ?: english[name] ?: continue
                if (args(text) != args(reference)) problems.add("$lang: $key has ${args(text)}, English ${args(reference)}")
            }
            val wanted = plurals[lang] ?: setOf("other")
            for (name in english.keys.filter { '#' in it }.map { it.substringBefore('#') }.toSet()) {
                val have = texts.keys.filter { it.startsWith("$name#") }.map { it.substringAfter('#') }.toSet()
                if (have != wanted) problems.add("$lang: plural $name has $have, needs $wanted")
            }
        }
    }

    /** Compose resources fill in only numbered %1$s and %1$d; any other argument would show as typed. */
    @Test
    fun sharedTextsUseOnlyTheArgumentsComposeFillsIn() {
        val problems = ArrayList<String>()
        for (dir in compose.listFiles { f -> f.name.startsWith("values") }.orEmpty()) {
            for ((key, text) in read(File(dir, "strings.xml"))) {
                val bad = format.findAll(text).map { it.value }.filter { it != "%%" && !Regex("""%\d+\$[sd]""").matches(it) }.toList()
                if (bad.isNotEmpty()) problems.add("${dir.name}: $key has $bad")
            }
        }
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
    }

    @Test
    fun theArgumentCheckSeesMismatches() {
        assertEquals(listOf("1d", "2s"), args("Page %1\$d of %2\$s"))
        assertEquals(listOf("1d"), args("%d scripts, 100%%"))
        assertTrue(args("%1\$.0f mm") != args("%1\$d mm"))
    }
}
