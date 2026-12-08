package io.carreader.core.text

/**
 * One message a person can be shown: a stable [code] and its [english] wording, with `{0}`, `{1}`... where values
 * go. The code is what a user interface translates by; the English text is what logs, tests and an untranslated
 * interface show. Both live here, once, so a reworded message cannot lose its translation: the text a module
 * produces ([text]) and the way it is recognized again ([parse]) come from the same definition.
 */
class MessageTemplate internal constructor(val code: String, val english: String) {
    /** Number of values the message carries. */
    val arity: Int

    private val regex: Regex

    init {
        require(CODE.matches(code)) { "Message code '$code' must be lower_snake_case" }
        val places = PLACE.findAll(english).map { it.groupValues[1].toInt() }.toList()
        arity = (places.maxOrNull() ?: -1) + 1
        require(places.sorted() == (0 until arity).toList()) { "Message '$code' must use each of {0}..{${arity - 1}} once, in any order" }
        val literal = PLACE.replace(english, "")
        require(literal.count { it.isLetter() } >= MIN_LETTERS) { "Message '$code' has too little fixed text to be recognized" }
        val parts = PLACE.split(english)
        val pattern = buildString {
            parts.forEachIndexed { i, part ->
                append(Regex.escape(part))
                if (i < parts.lastIndex) append("(.*?)")
            }
        }
        regex = Regex(pattern, RegexOption.DOT_MATCHES_ALL)
    }

    /** The values in the order they appear in the English text, which is the order [parse] finds them in. */
    private val order: List<Int> = PLACE.findAll(english).map { it.groupValues[1].toInt() }.toList()

    /** The English text with [args] in place. */
    fun text(vararg args: Any?): String {
        require(args.size == arity) { "Message '$code' takes $arity value(s), got ${args.size}" }
        return if (arity == 0) english else PLACE.replace(english) { args[it.groupValues[1].toInt()].toString() }
    }

    /**
     * The values of [text] when it is this message, indexed as in the template; null when it is another text.
     *
     * Known limit: the values are found by the fixed text between them, shortest first. A value that is not the
     * last one and itself contains the fixed text that follows it is cut there, and the rest goes to the next
     * value. The message is still recognized (the code is right) and nothing is lost from the text as a whole, but
     * the split is wrong. Messages therefore put free text (an error cause, a name) last, and numbers, ids and
     * other short values before it.
     */
    fun parse(text: String): List<String>? {
        if (arity == 0) return if (text == english) emptyList() else null
        val groups = regex.matchEntire(text)?.groupValues ?: return null
        val out = arrayOfNulls<String>(arity)
        order.forEachIndexed { position, index -> out[index] = groups[position + 1] }
        return out.map { it!! }
    }

    override fun toString(): String = code

    private companion object {
        val CODE = Regex("[a-z][a-z0-9_]*")
        val PLACE = Regex("""\{(\d)}""")
        const val MIN_LETTERS = 2
    }
}

/** A message recognized in a text: which one, and the values it carries (as text). */
data class ParsedMessage(val template: MessageTemplate, val args: List<String>) {
    val code: String get() = template.code
}

/**
 * The messages one module can produce. Every module that shows text to people declares its own set: the core, each
 * brand adapter, the transports of an app. A set is the only place a [MessageTemplate] is made.
 */
open class MessageSet {
    private val declared = ArrayList<MessageTemplate>()

    val templates: List<MessageTemplate> get() = declared

    protected fun message(code: String, english: String): MessageTemplate =
        MessageTemplate(code, english).also { declared += it }

    companion object {
        /** For a module that shows no text of its own. */
        val None = MessageSet()
    }
}

/**
 * All messages of an application: its sets together, checked for clashes. Two sets may declare the same message
 * (same code, same English text: "Engine" is a unit name in every brand); a code with two texts, or a fixed text
 * with two codes, is refused, and so are two messages with values that would recognize each other's text.
 */
class MessageCatalog(sets: List<MessageSet>) {
    val templates: List<MessageTemplate>

    private val fixed: Map<String, MessageTemplate>
    private val withValues: List<MessageTemplate>

    init {
        val byCode = LinkedHashMap<String, MessageTemplate>()
        val byText = HashMap<String, MessageTemplate>()
        for (template in sets.flatMap { it.templates }) {
            val sameCode = byCode[template.code]
            require(sameCode == null || sameCode.english == template.english) {
                "Message code '${template.code}' has two texts: '${sameCode?.english}' and '${template.english}'"
            }
            val sameText = byText[template.english]
            require(sameText == null || sameText.code == template.code) {
                "The text '${template.english}' has two codes: '${sameText?.code}' and '${template.code}'"
            }
            byCode.getOrPut(template.code) { template }
            byText.getOrPut(template.english) { template }
        }
        templates = byCode.values.toList()
        fixed = templates.filter { it.arity == 0 }.associateBy { it.english }
        withValues = templates.filter { it.arity > 0 }
        for (template in withValues) {
            val sample = template.text(*Array(template.arity) { "v$it" })
            val rival = withValues.firstOrNull { it !== template && it.parse(sample) != null && template.parse(it.text(*Array(it.arity) { n -> "v$n" })) != null }
            require(rival == null) { "Messages '${template.code}' and '${rival?.code}' cannot be told apart" }
        }
    }

    fun byCode(code: String): MessageTemplate? = templates.firstOrNull { it.code == code }

    /**
     * The message [text] is. A fixed text is found exactly. Among messages with values the most specific wins:
     * the one whose fixed part is longest, so "Connection lost: {0}" is not taken for a looser pattern.
     */
    fun parse(text: String): ParsedMessage? {
        fixed[text]?.let { return ParsedMessage(it, emptyList()) }
        var best: ParsedMessage? = null
        var bestFixed = -1
        for (template in withValues) {
            val args = template.parse(text) ?: continue
            val fixedLength = text.length - args.sumOf { it.length }
            if (fixedLength > bestFixed) {
                best = ParsedMessage(template, args)
                bestFixed = fixedLength
            }
        }
        return best
    }
}
