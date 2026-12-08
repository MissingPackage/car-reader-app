package io.carreader.brands.stellantis

import io.carreader.core.brand.obdb.ObdbTable
import io.carreader.core.brand.platform.DiagnosticPlatform
import io.carreader.core.brand.platform.ObdbBackedPlatform

/** The two electrical architectures inside Stellantis. They differ in addressing, DIDs and tables. */
enum class StellantisPlatformId {
    /** Groupe PSA architecture: Peugeot, Citroën, DS, Opel/Vauxhall since 2017-2019, and PSA-based Fiat/Jeep/Lancia/Alfa models. */
    PSA,

    /** FCA architecture: Fiat, Abarth, Alfa Romeo, Lancia, Jeep, Chrysler, Dodge, Ram. */
    FCA,
}

/**
 * A platform of the Stellantis adapter: the core [DiagnosticPlatform] port, keyed by [id]. The scan algorithm is
 * the shared [io.carreader.core.brand.UdsBrandModule]; tables come through the core [ObdbBackedPlatform].
 */
interface StellantisPlatform : DiagnosticPlatform {
    val id: StellantisPlatformId
    override val name: String get() = id.name
}

/** A Stellantis platform whose measurements come from bundled OBDb tables. */
abstract class ObdbBackedStellantisPlatform(tables: List<ObdbTable>) : ObdbBackedPlatform(tables), StellantisPlatform
