package uk.yurin.kons.apps

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Element

/**
 * Rewrites icon SVG features Skia's SVG module does not understand into
 * equivalents it does, before rasterizing:
 *
 * - `<style>` rules with plain class selectors (`.st0{fill:#fff}`, Breeze's
 *   `.ColorScheme-Text{color:#232629}`) are inlined into each element's
 *   `style`. Skia ignores stylesheets, which otherwise turns such shapes black.
 *   Inline styles keep precedence over class rules, as in CSS.
 * - Transform number lists written without separators (`matrix(1 0 0 1-51 0)`,
 *   `matrix(.7.7-.7.7 0 0)`) get explicit spaces; Skia rejects them and drops
 *   the gradient or shape that uses them.
 *
 * Anything else is passed through. External entities and DTDs are never loaded.
 */
internal object SvgCompat {
    private val ClassRule = Regex("""([^{}]+)\{([^}]*)\}""")
    private val SimpleClass = Regex("""^\.([A-Za-z_][\w-]*)$""")
    private val Comment = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
    private val Number = Regex("""[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?""")
    private val TransformCall = Regex("""([A-Za-z]+)\s*\(([^)]*)\)""")
    private val TransformAttributes = listOf("transform", "gradientTransform", "patternTransform")

    fun normalize(svg: ByteArray): ByteArray {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }
        val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(svg))
        val classes = classRules(document.getElementsByTagNameNS("*", "style").let { list ->
            (0 until list.length).joinToString("\n") { list.item(it).textContent }
        })
        val all = document.getElementsByTagNameNS("*", "*")
        for (index in 0 until all.length) {
            val element = all.item(index) as Element
            if (classes.isNotEmpty() && element.hasAttribute("class")) {
                val fromClasses = element.getAttribute("class").split(Regex("\\s+"))
                    .mapNotNull { classes[it] }
                    .joinToString(";")
                if (fromClasses.isNotEmpty()) {
                    val inline = element.getAttribute("style")
                    element.setAttribute("style", if (inline.isBlank()) fromClasses else "$fromClasses;$inline")
                }
            }
            for (attribute in TransformAttributes) {
                if (element.hasAttribute(attribute)) {
                    element.setAttribute(attribute, normalizeTransform(element.getAttribute(attribute)))
                }
            }
        }
        val out = ByteArrayOutputStream(svg.size)
        TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
        }.transform(DOMSource(document), StreamResult(out))
        return out.toByteArray()
    }

    /** `.a, .b { decls }` → class → declarations, for plain class selectors only. */
    internal fun classRules(css: String): Map<String, String> {
        val rules = LinkedHashMap<String, String>()
        for (match in ClassRule.findAll(Comment.replace(css, ""))) {
            val declarations = match.groupValues[2].trim().trimEnd(';')
            if (declarations.isEmpty()) continue
            for (selector in match.groupValues[1].split(',')) {
                val name = SimpleClass.matchEntire(selector.trim())?.groupValues?.get(1) ?: continue
                rules[name] = rules[name]?.let { "$it;$declarations" } ?: declarations
            }
        }
        return rules
    }

    /** Re-emits every transform function's arguments as space-separated numbers. */
    internal fun normalizeTransform(value: String): String =
        TransformCall.replace(value) { call ->
            val numbers = Number.findAll(call.groupValues[2]).joinToString(" ") { it.value }
            "${call.groupValues[1]}($numbers)"
        }
}
