package io.carreader.app.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.carreader.app.R
import io.carreader.app.session.SessionFactory
import io.carreader.app.transport.TransportMessages
import io.carreader.core.brand.DataFit
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.guard.MutationKind
import io.carreader.core.obd2.Dtc
import io.carreader.core.obd2.DtcDescriptions
import io.carreader.core.obd2.DtcState
import io.carreader.core.obd2.StandardPids
import io.carreader.core.text.CoreMessages
import io.carreader.core.text.MessageCatalog
import io.carreader.core.uds.FailureTypes
import java.util.Locale

/**
 * A string resource and its arguments; an argument may itself be a [TextRes]. Plain data, so the mapping from
 * core text to resources is testable on the JVM; [CoreText.resolve] turns it into text in the UI.
 */
data class TextRes(@StringRes val id: Int, val args: List<Any> = emptyList())

/**
 * Localizes what the core, the brand modules and the transports show to people. Every such text is a declared
 * message with a code ([io.carreader.core.text.MessageSet]); the string resource of a message has the code as
 * its name ([MessageResources]). Nothing here knows an English sentence: the text is recognized by the catalog
 * that also produced it, and translated by code. A test fails when a code lacks a string in either language.
 *
 * Not messages, and shown as they are: fault code descriptions (hundreds of texts), the names of measurements
 * from the community tables, and developer details such as frame dumps inside an error.
 */
object CoreText {
    /** Every message this build can show: the core's, each brand module's and the transports'. */
    val catalog: MessageCatalog by lazy { SessionFactory.brandRegistry().messages(TransportMessages) }

    @Composable
    fun resolve(text: TextRes): String {
        val args = text.args.map { if (it is TextRes) resolve(it) else it }
        return if (args.isEmpty()) stringResource(text.id) else stringResource(text.id, *args.toTypedArray())
    }

    /**
     * The resource of [text] when it is a declared message, with its values; a value that is itself a message
     * (the cause after "Connection lost: ") is localized too. Null for any other text.
     */
    fun messageRes(text: String): TextRes? {
        val parsed = catalog.parse(text) ?: return null
        val id = MessageResources.id(parsed.code) ?: return null
        return TextRes(id, parsed.args.map { messageRes(it) ?: it })
    }

    /** [text] localized when it is a declared message; as it is otherwise. */
    @Composable
    fun message(text: String): String = messageRes(text)?.let { resolve(it) } ?: text

    /** The cause inside the session's "Connection lost: ..." message, for a banner that already says it was lost. */
    fun lostCause(reason: String): String = CoreMessages.CONNECTION_LOST.parse(reason)?.first() ?: reason

    // ------------------------------------------------------------ module scan

    fun scanErrorRes(errors: List<String>): List<Any> = errors.map { messageRes(it) ?: it }

    /** The errors attached to one control unit of a module scan. */
    @Composable
    fun scanError(errors: List<String>): String =
        scanErrorRes(errors).map { if (it is TextRes) resolve(it) else it.toString() }.joinToString("; ")

    // ------------------------------------------------------------ control unit names

    /** A control unit's name: every name of the brand catalogs is a declared message. */
    fun ecuNameRes(englishName: String): TextRes? = messageRes(englishName)

    @Composable
    fun ecuName(ecu: EcuDescriptor): String = message(ecu.name)

    /** "01 Motore": code and localized name, as in the module list and screen titles. */
    @Composable
    fun ecuTitle(ecu: EcuDescriptor): String = "${ecu.code} ${ecuName(ecu)}"

    private val ecuLabelPattern = Regex("""(\S+) (.+)""")

    /** An "01 Engine" label the core attaches to DTCs and values read from a control unit. */
    @Composable
    fun ecuLabel(label: String): String {
        val m = ecuLabelPattern.matchEntire(label) ?: return label
        val res = ecuNameRes(m.groupValues[2]) ?: return label
        return "${m.groupValues[1]} ${resolve(res)}"
    }

    /** The unit a counter came from: "01 Motore", or "OBD-II standard (7E8)". */
    @Composable
    fun counterModule(module: String): String = messageRes(module)?.let { resolve(it) } ?: ecuLabel(module)

    // ------------------------------------------------------------ standard PIDs

    private val pidNames = mapOf(
        0x01 to R.string.pid_01, 0x03 to R.string.pid_03, 0x04 to R.string.pid_04, 0x05 to R.string.pid_05,
        0x06 to R.string.pid_06, 0x07 to R.string.pid_07, 0x08 to R.string.pid_08, 0x09 to R.string.pid_09,
        0x0A to R.string.pid_0a, 0x0B to R.string.pid_0b, 0x0C to R.string.pid_0c, 0x0D to R.string.pid_0d,
        0x0E to R.string.pid_0e, 0x0F to R.string.pid_0f, 0x10 to R.string.pid_10, 0x11 to R.string.pid_11,
        0x1C to R.string.pid_1c, 0x1F to R.string.pid_1f, 0x21 to R.string.pid_21, 0x22 to R.string.pid_22,
        0x23 to R.string.pid_23, 0x2C to R.string.pid_2c, 0x2D to R.string.pid_2d, 0x2E to R.string.pid_2e,
        0x2F to R.string.pid_2f, 0x30 to R.string.pid_30, 0x31 to R.string.pid_31, 0x33 to R.string.pid_33,
        0x42 to R.string.pid_42, 0x43 to R.string.pid_43, 0x44 to R.string.pid_44, 0x45 to R.string.pid_45,
        0x46 to R.string.pid_46, 0x47 to R.string.pid_47, 0x49 to R.string.pid_49, 0x4A to R.string.pid_4a,
        0x4C to R.string.pid_4c, 0x4D to R.string.pid_4d, 0x4E to R.string.pid_4e, 0x51 to R.string.pid_51,
        0x52 to R.string.pid_52, 0x5C to R.string.pid_5c, 0x5E to R.string.pid_5e, 0x61 to R.string.pid_61,
        0x62 to R.string.pid_62, 0x63 to R.string.pid_63, 0x7F to R.string.pid_7f, 0xA6 to R.string.pid_a6,
    )

    /**
     * Name of a standard service 01 PID by its key ("01.0C"), as used by [io.carreader.core.obd2.LiveValue.key]
     * and [io.carreader.core.obd2.PidDefinition.key]; null for anything that is not one of the core's StandardPids.
     */
    fun pidNameRes(key: String): TextRes? {
        val pid = key.removePrefix("01.").takeIf { it.length == 2 && key.startsWith("01.") }?.toIntOrNull(16) ?: return null
        if (StandardPids.byPid(pid)?.key != key) return null
        return when (pid) {
            // Indexes as text: they are sensor numbers, not quantities to pluralize.
            in 0x24..0x2B -> TextRes(R.string.pid_o2_lambda, listOf("${pid - 0x23}"))
            // 3C bank 1 sensor 1, 3D bank 2 sensor 1, 3E bank 1 sensor 2, 3F bank 2 sensor 2.
            in 0x3C..0x3F -> TextRes(R.string.pid_catalyst_temp, listOf("${1 + (pid - 0x3C) % 2}", "${1 + (pid - 0x3C) / 2}"))
            else -> pidNames[pid]?.let(::TextRes)
        }
    }

    /** Localized PID name for a value or definition with this [key]; [fallback] (the core's name) otherwise. */
    @Composable
    fun pidName(key: String, fallback: String): String = pidNameRes(key)?.let { resolve(it) } ?: fallback

    // ------------------------------------------------------------ fault codes

    /** UDS failure-type byte (third DTC byte), mirroring the core's FailureTypes table; null when unknown. */
    fun failureTypeRes(ftb: Int): TextRes? {
        val v = ftb and 0xFF
        exactFailureType(v)?.let { return TextRes(it) }
        val category = failureCategory(v shr 4) ?: return null
        return TextRes(R.string.ft_subtype, listOf(TextRes(category), "0x%02X".format(Locale.ROOT, v)))
    }

    @Composable
    fun failureType(ftb: Int?): String? = ftb?.let(::failureTypeRes)?.let { resolve(it) }

    /**
     * The DTC description without the English failure-type suffix the brand module appends (" — circuit open"):
     * the card shows the failure type on its own, localized. The description itself stays English.
     */
    fun dtcDescription(dtc: Dtc): String? {
        val suffix = dtc.failureType?.takeIf { it != 0 }?.let(FailureTypes::describe)
        val own = dtc.description?.let { d ->
            when {
                suffix == null -> d
                d == suffix -> null
                else -> d.removeSuffix(" — $suffix")
            }
        }
        return own?.takeIf { it.isNotBlank() } ?: DtcDescriptions.describe(dtc.code)
    }

    @StringRes
    private fun exactFailureType(v: Int): Int? = when (v) {
        0x00 -> R.string.ft_00
        0x01 -> R.string.ft_01
        0x02 -> R.string.ft_02
        0x03 -> R.string.ft_03
        0x04 -> R.string.ft_04
        0x05 -> R.string.ft_05
        0x06 -> R.string.ft_06
        0x07 -> R.string.ft_07
        0x08 -> R.string.ft_08
        0x09 -> R.string.ft_09
        0x11 -> R.string.ft_11
        0x12 -> R.string.ft_12
        0x13 -> R.string.ft_13
        0x14 -> R.string.ft_14
        0x15 -> R.string.ft_15
        0x16 -> R.string.ft_16
        0x17 -> R.string.ft_17
        0x18 -> R.string.ft_18
        0x19 -> R.string.ft_19
        0x1A -> R.string.ft_1a
        0x1B -> R.string.ft_1b
        0x1C -> R.string.ft_1c
        0x1D -> R.string.ft_1d
        0x1E -> R.string.ft_1e
        0x1F -> R.string.ft_1f
        0x21 -> R.string.ft_21
        0x22 -> R.string.ft_22
        0x23 -> R.string.ft_23
        0x24 -> R.string.ft_24
        0x25 -> R.string.ft_25
        0x26 -> R.string.ft_26
        0x27 -> R.string.ft_27
        0x28 -> R.string.ft_28
        0x29 -> R.string.ft_29
        0x2A -> R.string.ft_2a
        0x2B -> R.string.ft_2b
        0x2F -> R.string.ft_2f
        0x31 -> R.string.ft_31
        0x32 -> R.string.ft_32
        0x33 -> R.string.ft_33
        0x34 -> R.string.ft_34
        0x35 -> R.string.ft_35
        0x36 -> R.string.ft_36
        0x37 -> R.string.ft_37
        0x38 -> R.string.ft_38
        0x39 -> R.string.ft_39
        0x3A -> R.string.ft_3a
        0x41 -> R.string.ft_41
        0x42 -> R.string.ft_42
        0x43 -> R.string.ft_43
        0x44 -> R.string.ft_44
        0x45 -> R.string.ft_45
        0x46 -> R.string.ft_46
        0x47 -> R.string.ft_47
        0x48 -> R.string.ft_48
        0x49 -> R.string.ft_49
        0x4A -> R.string.ft_4a
        0x4B -> R.string.ft_4b
        0x51 -> R.string.ft_51
        0x52 -> R.string.ft_52
        0x53 -> R.string.ft_53
        0x54 -> R.string.ft_54
        0x55 -> R.string.ft_55
        0x56 -> R.string.ft_56
        0x57 -> R.string.ft_57
        0x61 -> R.string.ft_61
        0x62 -> R.string.ft_62
        0x63 -> R.string.ft_63
        0x64 -> R.string.ft_64
        0x65 -> R.string.ft_65
        0x66 -> R.string.ft_66
        0x67 -> R.string.ft_67
        0x68 -> R.string.ft_68
        0x71 -> R.string.ft_71
        0x72 -> R.string.ft_72
        0x73 -> R.string.ft_73
        0x74 -> R.string.ft_74
        0x75 -> R.string.ft_75
        0x76 -> R.string.ft_76
        0x77 -> R.string.ft_77
        0x78 -> R.string.ft_78
        0x79 -> R.string.ft_79
        0x7A -> R.string.ft_7a
        0x7B -> R.string.ft_7b
        0x81 -> R.string.ft_81
        0x82 -> R.string.ft_82
        0x83 -> R.string.ft_83
        0x84 -> R.string.ft_84
        0x85 -> R.string.ft_85
        0x86 -> R.string.ft_86
        0x87 -> R.string.ft_87
        0x88 -> R.string.ft_88
        0x8F -> R.string.ft_8f
        0x91 -> R.string.ft_91
        0x92 -> R.string.ft_92
        0x93 -> R.string.ft_93
        0x94 -> R.string.ft_94
        0x95 -> R.string.ft_95
        0x96 -> R.string.ft_96
        0x97 -> R.string.ft_97
        0x98 -> R.string.ft_98
        else -> null
    }

    @StringRes
    private fun failureCategory(high: Int): Int? = when (high) {
        0x1 -> R.string.ft_cat_1
        0x2 -> R.string.ft_cat_2
        0x3 -> R.string.ft_cat_3
        0x4 -> R.string.ft_cat_4
        0x5 -> R.string.ft_cat_5
        0x6 -> R.string.ft_cat_6
        0x7 -> R.string.ft_cat_7
        0x8 -> R.string.ft_cat_8
        0x9 -> R.string.ft_cat_9
        0xF -> R.string.ft_cat_f
        else -> null
    }

    // ------------------------------------------------------------ guard

    @Composable
    fun kind(kind: MutationKind): String = when (kind) {
        MutationKind.CLEAR_EMISSION_DTC -> stringResource(R.string.kind_clear_emission)
        MutationKind.CLEAR_ECU_DTC -> stringResource(R.string.kind_clear_ecu)
        MutationKind.WRITE_DATA -> stringResource(R.string.kind_write)
        MutationKind.WRITE_CODING -> stringResource(R.string.kind_write_coding)
        MutationKind.ROUTINE -> stringResource(R.string.kind_routine)
        MutationKind.SESSION_CHANGE -> stringResource(R.string.kind_session_change)
    }

    private val ecuTarget = Regex("""(\S+) (.+) \(([0-9A-F]+)\)""")

    /** Target label of a mutation request, as shown in the confirmation dialog. */
    @Composable
    fun target(label: String): String {
        messageRes(label)?.let { return resolve(it) }
        // "01 Engine (7E0)": the control unit of a module clear.
        val m = ecuTarget.matchEntire(label) ?: return label
        val res = ecuNameRes(m.groupValues[2]) ?: return label
        return "${m.groupValues[1]} ${resolve(res)} (${m.groupValues[3]})"
    }

    // ------------------------------------------------------------ states the core gives as values

    @StringRes
    fun dtcStateRes(state: DtcState): Int = when (state) {
        DtcState.ACTIVE -> R.string.dtc_state_active
        DtcState.CONFIRMED -> R.string.dtc_state_confirmed
        DtcState.PENDING -> R.string.dtc_state_pending
        DtcState.HISTORIC -> R.string.dtc_state_historic
        DtcState.NOT_FAILED -> R.string.dtc_state_not_failed
    }

    /** Why a table row may not describe this car; null for a row that does ([DataFit.verified]). */
    @StringRes
    fun fitRes(fit: DataFit): Int? = when (fit) {
        DataFit.MATCHED, DataFit.COMMON, DataFit.MEASURED -> null
        DataFit.SINGLE_MODEL -> R.string.fit_single_model
        DataFit.MODEL_CONFLICT -> R.string.fit_model_conflict
        DataFit.YEAR_UNVERIFIED -> R.string.fit_year_unverified
        DataFit.YEAR_UNKNOWN -> R.string.fit_year_unknown
    }
}
