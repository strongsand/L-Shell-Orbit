package io.github.strongsand.lshell

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.pow
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class WidgetResourceContractTest {
    private val res = File("src/main/res").takeIf { it.exists() } ?: File("app/src/main/res")
    private val kinds = mapOf("obstruction" to (4 to 2), "now" to (4 to 2), "drops" to (4 to 2),
        "power" to (2 to 2), "summary" to (4 to 1), "beacon" to (4 to 1))
    private val folders = listOf("values", "values-en", "values-es")
    private fun parse(file: File) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
    private fun xml(path: String) = parse(File(res, path))
    private fun Element.android(name: String) = getAttribute("android:$name")
    private fun Element.all(tag: String) = getElementsByTagName(tag).let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }

    @Test fun exactlyTheSixNewWidgetsAreRegistered() {
        val receivers = parse(File(res, "../AndroidManifest.xml")).all("receiver").filter { receiver ->
            receiver.all("meta-data").any { it.android("name") == "android.appwidget.provider" }
        }
        assertEquals(kinds.keys.map { "@xml/widget_$it" }.toSet(),
            receivers.map { it.all("meta-data").single().android("resource") }.toSet())
        assertEquals(kinds.size, receivers.size)
        receivers.forEach { assertEquals("false", it.android("exported")) }
        assertEquals(kinds.keys.map { "widget_$it.xml" }.toSet(),
            File(res, "xml").list()!!.filter { it.startsWith("widget_") }.toSet())
        assertEquals(kinds.size, OrbitWidgetKind.entries.size)
        assertEquals(OrbitWidgetKind.entries, orbitWidgets.map { it.kind })
    }

    @Test fun providersHaveSizePreviewDescriptionAndNoSystemPolling() {
        kinds.forEach { (kind, cells) ->
            val provider = xml("xml/widget_$kind.xml")
            assertEquals("0", provider.android("updatePeriodMillis"))
            assertEquals(cells.first.toString(), provider.android("targetCellWidth"))
            assertEquals(cells.second.toString(), provider.android("targetCellHeight"))
            assertEquals("horizontal|vertical", provider.android("resizeMode"))
            assertEquals("@string/widget_${kind}_description", provider.android("description"))
            assertEquals("@layout/widget_${kind}_preview", provider.android("previewLayout"))
            assertEquals("@drawable/widget_${kind}_preview", provider.android("previewImage"))
            assertEquals("@layout/widget_loading", provider.android("initialLayout"))
            for (folder in listOf("drawable-nodpi", "drawable-night-nodpi"))
                assertTrue("$folder $kind", File(res, "$folder/widget_${kind}_preview.png").length() in 1..100_000)
        }
        // The obstruction widget must reach 2x2 and grow to 4x4.
        val obstruction = xml("xml/widget_obstruction.xml")
        assertEquals("110dp", obstruction.android("minResizeWidth"))
        assertEquals("110dp", obstruction.android("minResizeHeight"))
        assertEquals("", obstruction.android("maxResizeHeight"))
    }

    /** GradientDrawable fills a tinted stroke-only shape with opaque color, which covered the sky map. */
    @Test fun widgetShapesDeclareTheirFillBecauseTintWouldPaintAMissingOne() {
        val shapes = File(res, "drawable").listFiles()!!.filter { it.name.startsWith("widget_") }.map { it.name to parse(it) }
            .filter { it.second.tagName == "shape" }
        assertTrue(shapes.any { it.first == "widget_circle_outline.xml" })
        shapes.forEach { (name, shape) -> assertEquals(name, 1, shape.all("solid").size) }
        val ring = shapes.single { it.first == "widget_circle_outline.xml" }.second
        assertEquals("#00000000", ring.all("solid").single().android("color"))
    }

    @Test fun previewLayoutsUseOnlyRemoteViewsAndExistingResources() {
        val allowed = setOf("LinearLayout", "FrameLayout", "TextView", "ImageView")
        val names = xml("values/widget_strings.xml").all("string").map { it.getAttribute("name") }.toSet()
        kinds.keys.forEach { kind ->
            val root = xml("layout/widget_${kind}_preview.xml")
            (root.all("*") + root).forEach { view ->
                assertTrue(view.tagName, view.tagName in allowed)
                val text = view.android("text").removePrefix("@string/")
                if (text.startsWith("widget_")) assertTrue(text, text in names)
            }
        }
    }

    @Test fun widgetTextsHaveTheSameKeysAndPlaceholdersInThreeLanguages() {
        val placeholder = Regex("%(\\d+\\$)?[a-z]")
        fun entries(folder: String): Map<String, List<String>> {
            val root = xml("$folder/widget_strings.xml")
            val texts = root.all("string").filter { it.getAttribute("translatable") != "false" }
                .associate { "string/" + it.getAttribute("name") to it }
            val groups = (root.all("plurals") + root.all("string-array")).flatMap { group ->
                group.all("item").mapIndexed { index, item ->
                    "${group.tagName}/${group.getAttribute("name")}/${item.getAttribute("quantity").ifEmpty { "$index" }}" to item
                }
            }
            return (texts + groups).mapValues { (key, item) ->
                assertTrue("$folder $key", item.textContent.isNotBlank())
                if (item.getAttribute("formatted") == "false") emptyList()
                else placeholder.findAll(item.textContent).map { it.value }.sorted().toList()
            }
        }
        val portuguese = entries("values")
        assertTrue(portuguese.size > 60)
        assertEquals(portuguese, entries("values-en"))
        assertEquals(portuguese, entries("values-es"))
        folders.forEach { folder ->
            val text = File(res, "$folder/widget_strings.xml").readText()
            listOf("Â", "Ã", "â€").forEach { assertFalse(text.contains(it)) }
            assertEquals(8, xml("$folder/widget_strings.xml").all("string-array").single().all("item").size)
        }
    }

    @Test fun outOfRangeAndOfflineNeverShareTheirWording() {
        folders.forEach { folder ->
            val texts = xml("$folder/widget_strings.xml").all("string").associate { it.getAttribute("name") to it.textContent }
            assertNotEquals(texts["widget_offline"], texts["widget_out_of_range"])
            assertFalse(texts.getValue("widget_out_of_range_detail").contains(texts.getValue("widget_offline"), ignoreCase = true))
        }
    }

    @Test fun cornersComeFromTheSystemAndColorsAreReadableInBothThemes() {
        val radius = xml("values-v31/widget_dimens.xml").all("dimen").single { it.getAttribute("name") == "widget_outer_radius" }
        assertEquals("@android:dimen/system_app_widget_background_radius", radius.textContent)
        fun colors(folder: String) = xml("$folder/widget_colors.xml").all("color")
            .associate { it.getAttribute("name").removePrefix("widget_") to it.textContent.removePrefix("#").toInt(16) }
        assertEquals(colors("values").keys, colors("values-night").keys)
        val texts = listOf("text" to "background", "muted" to "background", "accent" to "background", "on_accent" to "accent",
            "on_blue" to "blue", "on_lavender" to "lavender", "on_purple" to "purple", "text" to "neutral",
            "on_alert" to "alert", "text" to "stale", "stale_text" to "stale")
        val shapes = listOf("free" to "unread", "blocked" to "unread", "partial" to "unread", "free" to "background",
            "blocked" to "background", "blocked" to "alert", "blocked" to "alert_sky", "free" to "alert_sky", "partial" to "alert_sky",
            "stale_text" to "unread")
        for (folder in listOf("values", "values-night")) {
            val palette = colors(folder)
            fun check(pair: Pair<String, String>, minimum: Double) {
                val a = luminance(palette.getValue(pair.first)); val b = luminance(palette.getValue(pair.second))
                val ratio = (maxOf(a, b) + .05) / (minOf(a, b) + .05)
                assertTrue("$folder $pair $ratio", ratio >= minimum)
            }
            texts.forEach { check(it, 4.5) }
            shapes.forEach { check(it, 3.0) }
        }
    }

    private fun luminance(rgb: Int): Double {
        fun linear(c: Int): Double = (c / 255.0).let { if (it <= 0.04045) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return linear(rgb shr 16 and 255) * .2126 + linear(rgb shr 8 and 255) * .7152 + linear(rgb and 255) * .0722
    }
}
