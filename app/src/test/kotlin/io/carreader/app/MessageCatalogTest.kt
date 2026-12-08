package io.carreader.app

import io.carreader.app.session.SessionFactory
import io.carreader.app.ui.CoreText
import io.carreader.app.ui.MessageResources
import io.carreader.brands.ford.FordBrandModule
import io.carreader.brands.mercedes.MercedesBrandModule
import io.carreader.brands.smart.SmartBrandModule
import io.carreader.brands.smart.SmartPlatform
import io.carreader.brands.stellantis.FcaPlatform
import io.carreader.brands.stellantis.PsaPlatform
import io.carreader.brands.stellantis.StellantisBrandModule
import io.carreader.brands.stellantis.StellantisCounters
import io.carreader.brands.toyota.ToyotaBrandModule
import io.carreader.brands.vag.VagBrandModule
import io.carreader.brands.vag.VagCounters
import io.carreader.brands.vag.VagEcus
import io.carreader.core.brand.UdsBrandModule
import io.carreader.core.guard.StandardChecks
import io.carreader.core.obd2.Readiness
import io.carreader.core.text.MessageTemplate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * Translation by code (review finding M8): every message the core, a brand module or a transport declares has a
 * string in English and in Italian with the right number of values, and the texts the modules actually show are
 * declared messages. A reworded or new message fails here instead of staying English on an Italian phone.
 */
class MessageCatalogTest {
    private val catalog = CoreText.catalog

    private fun strings(folder: String): Map<String, String> {
        val file = listOf("src/main/res/$folder/strings.xml", "app/src/main/res/$folder/strings.xml").map(::File).first { it.exists() }
        return Regex("""<string name="(\w+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL).findAll(file.readText())
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun places(text: String): Set<Int> = Regex("%(\\d)\\\$s").findAll(text).map { it.groupValues[1].toInt() }.toSet()

    @Test
    fun everyMessageHasAStringInBothLanguagesWithItsValues() {
        val problems = ArrayList<String>()
        for ((language, table) in listOf("English" to strings("values"), "Italian" to strings("values-it"))) {
            for (template in catalog.templates) {
                val text = table[template.code]
                when {
                    text == null -> problems += "$language: no string named ${template.code}"
                    places(text) != (1..template.arity).toSet() ->
                        problems += "$language: ${template.code} takes ${template.arity} value(s) but the string uses ${places(text).sorted()}"
                    Regex("%(?!\\d\\\$s)").containsMatchIn(text.replace("%%", "")) ->
                        problems += "$language: ${template.code} uses a placeholder that is not %N\$s (values arrive as text)"
                }
            }
        }
        assertEquals(emptyList<String>(), problems)
    }

    @Test
    fun everyMessageCodeHasItsResource() {
        val declared = catalog.templates.map(MessageTemplate::code).toSet()
        assertEquals("Run tools/gen_message_resources.py", declared, MessageResources.codes)
        for (template in catalog.templates) {
            val sample = template.text(*Array(template.arity) { "v$it" })
            assertEquals(template.code, catalog.parse(sample)?.code)
            assertTrue(template.code, CoreText.messageRes(sample) != null)
        }
    }

    /** Every `*_NOTE` text of a brand module is a declared message: a new note cannot be forgotten. */
    @Test
    fun everyBrandNoteIsADeclaredMessage() {
        val holders = listOf(
            VagBrandModule.Companion::class.java, VagCounters::class.java, StellantisBrandModule.Companion::class.java,
            StellantisCounters.Companion::class.java, ToyotaBrandModule.Companion::class.java, FordBrandModule.Companion::class.java,
            MercedesBrandModule.Companion::class.java, SmartBrandModule.Companion::class.java,
        )
        val notes = holders.flatMap { holder ->
            // Kotlin puts a companion's constants on the outer class.
            listOfNotNull(holder, holder.enclosingClass).flatMap { it.declaredFields.toList() }
                .filter { it.name.endsWith("_NOTE") && it.type == String::class.java && Modifier.isStatic(it.modifiers) }
                .map { field -> field.isAccessible = true; "${field.declaringClass.simpleName}.${field.name}" to field.get(null) as String }
        }
        assertTrue("only ${notes.size} notes found: the reflection no longer sees them", notes.size >= 35)
        assertEquals(emptyList<String>(), notes.filter { catalog.parse(it.second) == null }.map { it.first })
    }

    @Test
    fun everyControlUnitNameIsADeclaredMessage() {
        val units = VagEcus.all + PsaPlatform.all + FcaPlatform.extended + FcaPlatform.standard + ToyotaBrandModule.ALL_UNITS +
            FordBrandModule.ALL_UNITS + FordBrandModule.MS_CAN_UNITS + MercedesBrandModule.ALL_UNITS + SmartPlatform.entries.flatMap { it.units }
        assertEquals(emptyList<String>(), units.filter { CoreText.ecuNameRes(it.name) == null }.map { "${it.code} ${it.name}" }.distinct())
    }

    @Test
    fun whatTheCoreShowsIsDeclared() {
        val shown = StandardChecks.all().map { it.name } +
            Readiness.decode(byteArrayOf(0x00, 0x07, 0xFF.toByte(), 0x00)).monitors.map { it.name } +
            Readiness.decode(byteArrayOf(0x00, 0x0F, 0xFF.toByte(), 0x00)).monitors.map { it.name } +
            SessionFactory.brandRegistry().all().flatMap { brand -> (brand as UdsBrandModule).identificationLabels }
        assertEquals(emptyList<String>(), shown.distinct().filter { catalog.parse(it) == null })
    }
}
