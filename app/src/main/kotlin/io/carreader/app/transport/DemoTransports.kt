package io.carreader.app.transport

import io.carreader.core.history.CalendarDate
import io.carreader.core.transport.Transport
import io.carreader.sim.HistoryScenarios
import io.carreader.sim.MercedesSmartScenarios
import io.carreader.sim.Scenarios
import io.carreader.sim.SimAdapterProfile
import io.carreader.sim.SimTransport
import io.carreader.sim.StellantisScenarios
import io.carreader.sim.ToyotaFordScenarios

/** Demo mode: an in-process simulated adapter and car from the `sim` module. */
object DemoTransports {
    /** How much the rolled-back demo Passat's cluster hides. */
    const val ROLLBACK_KM = 60_000

    fun create(car: DemoCar): Transport = when (car) {
        DemoCar.PASSAT -> SimTransport(Scenarios.passatB8())
        DemoCar.Q5 -> SimTransport(Scenarios.audiQ5())
        DemoCar.PASSAT_ROLLED_BACK -> SimTransport(Scenarios.passatB8(clusterRollbackKm = ROLLBACK_KM))
        DemoCar.PEUGEOT_308 -> SimTransport(StellantisScenarios.peugeot308())
        DemoCar.FIAT_500X -> SimTransport(StellantisScenarios.fiat500x())
        DemoCar.FIAT_500X_GATEWAY -> SimTransport(StellantisScenarios.fiat500x(secureGateway = true))
        DemoCar.LANCIA_YPSILON -> SimTransport(StellantisScenarios.lanciaYpsilon())
        DemoCar.TOYOTA_YARIS -> SimTransport(ToyotaFordScenarios.toyotaYarisHybrid())
        DemoCar.TOYOTA_COROLLA_UK -> SimTransport(ToyotaFordScenarios.toyotaCorollaUk())
        DemoCar.FORD_FOCUS -> SimTransport(ToyotaFordScenarios.fordFocus())
        DemoCar.FORD_FOCUS_ROLLED_BACK -> SimTransport(ToyotaFordScenarios.fordFocus(clusterRollbackKm = ROLLBACK_KM))
        DemoCar.MERCEDES_C_CLASS -> SimTransport(MercedesSmartScenarios.mercedesCClass())
        DemoCar.SMART_FORTWO -> SimTransport(MercedesSmartScenarios.smartFortwo453())
        // An older Fiesta behind a simulated OBDLink MX+: the cluster and BCM are read on MS-CAN.
        DemoCar.FORD_FIESTA_MS_CAN -> SimTransport(ToyotaFordScenarios.fordFiestaMsCan(SimAdapterProfile.SIMULATOR_MS_CAN))
        // The units' live date identifier follows the phone's clock, so the history finds it by measurement.
        DemoCar.Q5_HISTORY -> SimTransport(
            HistoryScenarios.rolledBackQ5(today = CalendarDate.ofEpochMillis(System.currentTimeMillis())),
        )
    }
}
