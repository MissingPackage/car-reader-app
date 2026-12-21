package io.carreader.brands.stellantis

import io.carreader.core.brand.DataSource
import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.GatewayFinding
import io.carreader.core.brand.GenericDtcText
import io.carreader.core.brand.SecureGatewayCheck
import io.carreader.core.brand.VehicleContext
import io.carreader.core.brand.platform.PlatformBrandModule
import io.carreader.core.brand.platform.PlatformChoice
import io.carreader.core.mileage.CounterCatalog
import io.carreader.core.text.MessageSet

/**
 * Stellantis group: Fiat, Abarth, Alfa Romeo, Lancia, Jeep (FCA architecture) and Peugeot, Citroën, DS,
 * Opel/Vauxhall (PSA architecture), read-only over UDS. The platform is chosen per car from the VIN and from what
 * a silent listen on the diagnostic bus showed, never from the VIN's brand alone: a request id of one platform is
 * not sent onto a production bus of the other. See [choosePlatforms].
 *
 * Secure gateway: FCA fitted a Secure Gateway Module to most vehicles from model year 2018 (basic reads
 * pass, clearing DTCs and active tests need an authenticated tool); recent PSA-platform cars have a
 * gateway that may block unauthenticated requests altogether. [scanNotes] reports what the scan saw:
 * explicit access refusals, or only the OBD units answering.
 *
 * Opel/Vauxhall cars of the General Motors era (WMI W0L) are not Stellantis platforms and are not served here.
 */
class StellantisBrandModule(
    genericText: GenericDtcText = GenericDtcText.Sae,
    private val platforms: List<StellantisPlatform> = listOf(FcaPlatform, PsaPlatform),
) : PlatformBrandModule<StellantisPlatform>(genericText) {
    override val id: String = ID
    override val displayName: String = "Stellantis (Fiat, Alfa Romeo, Lancia, Jeep, Abarth, Peugeot, Citroën, DS, Opel/Vauxhall)"
    override val messages: MessageSet = StellantisMessages
    override val dataSources: List<DataSource> get() = PsaPlatform.catalog.sources + FcaPlatform.catalog.sources

    override val counterCatalog: CounterCatalog by lazy { StellantisCounters(this) }

    override fun supports(vehicle: VehicleContext): Boolean {
        val wmi = vehicle.vin?.wmi
        if (wmi in GM_ERA_OPEL_WMIS) return false
        vehicle.manufacturer?.let { return it.groupId == ID }
        return wmi != null && (wmi in PSA_WMIS || wmi in SHARED_PLATFORM_WMIS || wmi in FCA_WMIS)
    }

    /**
     * A car with no readable VIN whose OBD-II answers on 29-bit CAN from the engine at 18DAF110: the FCA scheme
     * (European Fiat, Alfa Romeo, Lancia, Jeep). The 2008 Fiat 500 of the field log of 2026-12-21 is such a car.
     * Address 10 for the engine is common on 29-bit cars, so this is a likelihood, which the session reports as an
     * assumption the user can change; it is safe to act on because every FCA 29-bit request id is in the range
     * ISO 15765 reserves for diagnostics, and an assumed brand gets reads only.
     */
    override fun likelyWithoutVin(vehicle: VehicleContext): Boolean =
        vehicle.vin == null && vehicle.canBus && vehicle.extendedCan &&
            FcaPlatform.ENGINE_29.address.responseId in vehicle.obdResponders

    /**
     * Which platform's request ids are sent to this car. Two kinds of id need different care:
     * - FCA 29-bit ids (18DA..F1) are in the identifier range ISO 15765 reserves for diagnostics: safe on any bus;
     * - PSA ids (6A8, 752...) and the North American FCA 11-bit body ids are ordinary 11-bit identifiers. On a
     *   production bus another unit may use the same identifier for its own messages, so they are sent only where
     *   the car is known to be of that platform, or where the connector was measured to be behind a gateway
     *   ([VehicleContext.obdBusIsolated]: no unasked traffic on pins 6/14), where only the gateway hears them.
     *
     * The rules:
     * - PSA-brand WMI: PSA, unless the listen heard the car's own traffic on the connector. A PSA-architecture
     *   car reaches the connector through the BSI or a gateway, so traffic there means a model built on another
     *   maker's platform under a PSA-brand WMI (city cars and vans made in joint ventures), and no PSA id is sent.
     *   When the adapter cannot listen, the WMI decides;
     * - North American WMI: FCA only; the body units with ordinary 11-bit ids are asked only behind a gateway
     *   ([FcaPlatform.ecus]), the OBD-range engine and transmission always;
     * - 29-bit OBD bus: FCA;
     * - other FCA-brand WMI (European Fiat, Alfa Romeo, Lancia, Jeep): the FCA 29-bit units always, and the PSA
     *   units too when the connector is behind a gateway (the PSA-based Jeep Avenger, Fiat 600, Lancia Ypsilon
     *   all are). On a bus with unasked traffic no PSA id is sent;
     * - Opel/Vauxhall since 2017 (W0V): PSA-platform models and the last General Motors-platform ones share the
     *   WMI, so PSA ids are sent only behind a gateway;
     * - no VIN on 11-bit CAN: none. Without the VIN the platform cannot be told; [scanNotes] says so.
     */
    override fun choosePlatforms(vehicle: VehicleContext): PlatformChoice<StellantisPlatform> {
        if (!vehicle.canBus) return PlatformChoice(emptyList(), true)
        val wmi = vehicle.vin?.wmi
        val psaWhenIsolated = if (vehicle.obdBusIsolated) listOf(StellantisPlatformId.PSA) else emptyList()
        val (wanted, certain) = when {
            wmi != null && wmi in PSA_WMIS ->
                if (carriesTraffic(vehicle)) emptyList<StellantisPlatformId>() to false else listOf(StellantisPlatformId.PSA) to true
            wmi != null && wmi.first() in NORTH_AMERICA -> listOf(StellantisPlatformId.FCA) to true
            vehicle.extendedCan -> listOf(StellantisPlatformId.FCA) to true
            wmi == null -> emptyList<StellantisPlatformId>() to false
            wmi in SHARED_PLATFORM_WMIS -> psaWhenIsolated to false
            else -> (listOf(StellantisPlatformId.FCA) + psaWhenIsolated) to false
        }
        return PlatformChoice(platforms.filter { it.id in wanted && it.ecus(vehicle).isNotEmpty() }, certain)
    }

    /** The listen on pins 6/14 was taken and heard frames nobody asked for: the connector is on a production bus. */
    private fun carriesTraffic(vehicle: VehicleContext): Boolean = vehicle.obdBus?.quiet == false

    /** PSA request ids were held back because pins 6/14 carry unasked traffic (or could not be listened to). */
    fun psaHeldBack(vehicle: VehicleContext): Boolean {
        val wmi = vehicle.vin?.wmi ?: return false
        if (!vehicle.canBus || vehicle.obdBusIsolated) return false
        if (wmi in PSA_WMIS) return carriesTraffic(vehicle)
        return !vehicle.extendedCan && wmi.first() !in NORTH_AMERICA
    }

    /** The North American body units were not asked: their ids are ordinary ones and no gateway was measured. */
    fun bodyUnitsHeldBack(vehicle: VehicleContext): Boolean =
        vehicle.canBus && !vehicle.extendedCan && FcaPlatform.northAmerican(vehicle) && !vehicle.obdBusIsolated &&
            vehicle.vin?.wmi !in PSA_WMIS

    override fun scanNotes(vehicle: VehicleContext, reports: List<EcuReport>): List<String> {
        if (!vehicle.canBus) return listOf(NO_CAN_NOTE)
        // Forced onto a car of another group: silence says nothing about a Stellantis gateway.
        if (vehicle.vin == null) {
            if (!vehicle.extendedCan) return listOf(NO_VIN_NOTE)
            // FCA 29-bit units were asked (see [likelyWithoutVin]).
            val open = FcaPlatform.openUnits
            val brandUnitAnswered = reports.any { it.present && it.ecu.address.requestId !in open }
            return listOf(NO_VIN_FCA_NOTE) + if (brandUnitAnswered) emptyList() else listOf(OLD_FCA_NOTE)
        }
        if (!supports(vehicle)) return emptyList()
        val choice = choosePlatforms(vehicle)
        val open = choice.platforms.flatMap { it.openUnits }.toSet()
        val held = psaHeldBack(vehicle)
        val finding = if (choice.platforms.isEmpty()) GatewayFinding.ONLY_OPEN_UNITS_ANSWERED
        else SecureGatewayCheck.assess(reports, open, obdReachable = vehicle.vin != null)
        val bodyHeld = if (bodyUnitsHeldBack(vehicle)) listOf(BODY_UNITS_HELD_NOTE) else emptyList()
        return bodyHeld + when (finding) {
            GatewayFinding.ACCESS_DENIED -> listOf(GATEWAY_DENIED_NOTE)
            GatewayFinding.ONLY_OPEN_UNITS_ANSWERED -> listOf(
                when {
                    held -> if (vehicle.obdBus == null) NOT_LISTENED_NOTE else PRODUCTION_BUS_NOTE
                    choice.certain -> GATEWAY_SILENT_NOTE
                    else -> UNKNOWN_UNITS_NOTE
                },
            )
            GatewayFinding.NONE -> emptyList()
        }
    }

    companion object {
        const val ID = "stellantis"

        const val GATEWAY_DENIED_NOTE = "Some control units refused to be read (security access denied or " +
            "authentication required). This car probably has the Stellantis Secure Gateway (fitted from " +
            "about 2018): without a registered, authenticated tool it blocks those requests. What is shown was read " +
            "normally; the refused values are missing. This app cannot authenticate to the gateway, and clearing " +
            "fault codes will probably be refused too."

        const val GATEWAY_SILENT_NOTE = "Only the standard OBD-II units answered; every other control unit stayed " +
            "silent. Recent Stellantis cars have a Secure Gateway that can drop unauthenticated requests from the " +
            "OBD port, which looks exactly like this. It can also mean the ignition is not fully on or that this " +
            "model uses addresses the app does not know yet. Standard OBD-II data above is still valid."

        const val UNKNOWN_UNITS_NOTE = "None of the Stellantis control units this app knows answered. Older " +
            "Fiat, Alfa Romeo and Lancia platforms use addresses no public source names, and a Secure Gateway can " +
            "also block these requests. Standard OBD-II data above is still valid."

        const val PRODUCTION_BUS_NOTE = "No control unit beyond the standard OBD-II ones was read. This car's " +
            "diagnostic connector sits directly on a working CAN bus (the app listened first and heard the car's own " +
            "messages), so only identifiers reserved for diagnostics were sent: the other addresses this app knows " +
            "for Stellantis platforms were not tried, because on such a bus they could disturb other units. Models " +
            "built on another maker's platform and older Fiat, Alfa Romeo, Lancia and Opel platforms use addresses " +
            "no public source names. Standard OBD-II data above is still valid."

        const val BODY_UNITS_HELD_NOTE = "The tire pressure, lighting and telematics units were not asked. Their " +
            "addresses are ordinary identifiers known from a few Jeep models only, and the app could not confirm " +
            "that this car's diagnostic connector is behind a gateway (it heard the car's own messages there, or " +
            "the adapter cannot listen), so it asked only the engine and transmission units, whose addresses are " +
            "reserved for diagnostics."

        const val NOT_LISTENED_NOTE = "No control unit beyond the standard OBD-II ones was read. The adapter " +
            "could not listen to the car's bus, so the app could not tell whether the connector is behind a gateway " +
            "and sent only identifiers reserved for diagnostics. Standard OBD-II data above is still valid."

        const val NO_VIN_NOTE = "The VIN could not be read, so the app cannot tell which Stellantis platform this " +
            "car uses and did not probe its control units. Standard OBD-II data is still available."

        const val NO_VIN_FCA_NOTE = "The VIN could not be read. The car answers on 29-bit CAN like Fiat, Alfa " +
            "Romeo, Lancia and Jeep models of the FCA architecture, so their control units were asked; this is an " +
            "assumption, and the brand can be changed on the vehicle screen. Only reads are done."

        const val OLD_FCA_NOTE = "No FCA unit answered beyond the engine. On Fiat, Alfa Romeo and Lancia models " +
            "of the Grande Punto and Fiat 500 generation many units (airbag, instrument cluster, climate control, " +
            "parking sensors...) sit on a second, low-speed bus (B-CAN) on pins 1 and 9 of the connector, which " +
            "ordinary OBD adapters do not reach without an adapter cable, and the units of that generation use an " +
            "older diagnostic protocol. Standard OBD-II data above is still valid."

        const val NO_CAN_NOTE = "This car does not use CAN for diagnostics: Stellantis control units on K-line are " +
            "not supported yet. Standard OBD-II data is still available."

        /** Groupe PSA world manufacturer identifiers (Peugeot, Citroën, DS): always the PSA architecture. */
        val PSA_WMIS: Set<String> = setOf("VF3", "VR3", "VF7", "VR7", "VR1", "VXK")

        /**
         * Opel/Vauxhall since 2017: PSA-platform models (Corsa F, Mokka B, Grandland...) and, by this app's
         * unconfirmed reading of the WMI, the last General Motors-platform ones (Astra K, Insignia B). The VIN
         * alone does not say which, so the bus decides ([choosePlatforms]).
         */
        val SHARED_PLATFORM_WMIS: Set<String> = setOf("W0V")

        /** FCA-brand identifiers (Fiat, Alfa Romeo, Lancia, Maserati, Jeep, Chrysler). */
        val FCA_WMIS: Set<String> = setOf(
            "ZFA", "ZFC", "9BD", "SUF", "NM4", "ZAR", "ZLA", "ZAM", "ZAC", "1C4", "1C6", "1J4", "1J8", "3C3", "3C4",
        )

        /** First VIN character of North American plants (United States, Canada, Mexico). */
        private val NORTH_AMERICA = setOf('1', '2', '3', '4', '5')

        /** Opel/Vauxhall built on General Motors platforms: a different architecture. */
        val GM_ERA_OPEL_WMIS: Set<String> = setOf("W0L")
    }
}
