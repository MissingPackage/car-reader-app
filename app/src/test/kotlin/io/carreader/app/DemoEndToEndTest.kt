package io.carreader.app

import io.carreader.app.logging.AppAuditLog
import io.carreader.app.logging.AppInfo
import io.carreader.app.session.SessionDependencies
import io.carreader.app.session.SessionFactory
import io.carreader.app.settings.InMemorySettings
import io.carreader.app.transport.BluetoothStatus
import io.carreader.app.transport.ConnectTarget
import io.carreader.app.transport.DemoCar
import io.carreader.app.transport.DemoTransports
import io.carreader.app.transport.DeviceDiscovery
import io.carreader.app.transport.DeviceEntry
import io.carreader.app.transport.TransportProvider
import io.carreader.app.ui.MainViewModel
import io.carreader.app.ui.Screen
import io.carreader.app.ui.confirm.DialogConfirmationPort
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.log.RingTrafficLog
import io.carreader.core.mileage.MileageVerdict
import io.carreader.core.obd2.DtcSource
import io.carreader.core.session.ConnectionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The demo path the tester will try first: ViewModel -> DefaultVehicleSession -> ElmLink -> SimTransport. */
@OptIn(ExperimentalCoroutinesApi::class)
class DemoEndToEndTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun kotlinx.coroutines.test.TestScope.viewModel(clock: () -> Long = { 0L }): MainViewModel {
        val settings = InMemorySettings()
        val confirmation = DialogConfirmationPort()
        val audit = AppAuditLog(file = null)
        val traffic = RingTrafficLog(clock = clock)
        val deps = SessionDependencies(ClearOnlyPolicy { settings.mutationsEnabled }, confirmation, audit, traffic, clock)
        return MainViewModel(
            transports = TransportProvider { target -> DemoTransports.create((target as ConnectTarget.Demo).car) },
            sessionFactory = { SessionFactory.create(it, deps) },
            settings = settings,
            confirmation = confirmation,
            discovery = object : DeviceDiscovery {
                override fun status() = BluetoothStatus.UNSUPPORTED
                override fun pairedDevices() = emptyList<DeviceEntry>()
                override fun scanLe() = emptyFlow<DeviceEntry>()
            },
            traffic = traffic,
            audit = audit,
            appInfo = AppInfo("test", 1, "JVM", "0"),
            cleanupScope = this,
            io = dispatcher,
            clock = clock,
        )
    }

    /** Every demo car with the phone's real clock: the units' dates are then trusted and the history has a timeline. */
    @Test
    fun everyDemoCarWithTheRealClock() = runTest(dispatcher) {
        val vm = viewModel(clock = System::currentTimeMillis)
        for (car in DemoCar.entries) {
            vm.connect(ConnectTarget.Demo(car))
            advanceUntilIdle()
            assertTrue("$car connects", vm.state.value.connection is ConnectionState.Connected)
            assertNotNull("$car is identified", vm.state.value.summary.valueOrNull)
            vm.navigate(Screen.Mileage)
            advanceUntilIdle()
            assertEquals("$car mileage check", null, vm.state.value.mileage.error)
            vm.startHistory()
            advanceUntilIdle()
            assertEquals("$car history", null, vm.state.value.mileage.history.error)
            vm.back()
        }
        vm.disconnect()
        advanceUntilIdle()
    }

    @Test
    fun mileageCheckOnDemoCars() = runTest(dispatcher) {
        val vm = viewModel()
        vm.connect(ConnectTarget.Demo(DemoCar.PASSAT))
        advanceUntilIdle()
        vm.navigate(Screen.Mileage)
        advanceUntilIdle()
        val good = vm.state.value.mileage
        assertEquals(null, good.error)
        assertEquals(MileageVerdict.CONSISTENT, good.check?.verdict)
        assertEquals(good.expected, good.readings.size)
        assertTrue(good.check!!.notes.isNotEmpty())

        vm.connect(ConnectTarget.Demo(DemoCar.PASSAT_ROLLED_BACK))
        advanceUntilIdle()
        assertEquals("a new connection starts a fresh check", false, vm.state.value.mileage.started)
        vm.navigate(Screen.Mileage)
        advanceUntilIdle()
        val bad = vm.state.value.mileage.check!!
        assertEquals(MileageVerdict.SUSPICIOUS, bad.verdict)
        assertEquals(87_412.38 - DemoTransports.ROLLBACK_KM, bad.dashboardKm!!, 1e-6)

        // A finished check is kept when coming back; leaving mid-read drops the partial result.
        vm.back()
        vm.navigate(Screen.Mileage)
        assertEquals(MileageVerdict.SUSPICIOUS, vm.state.value.mileage.check?.verdict)
        vm.startMileageCheck()
        assertTrue(vm.state.value.mileage.running)
        vm.back()
        advanceUntilIdle()
        assertEquals(false, vm.state.value.mileage.started)
        vm.disconnect()
        advanceUntilIdle()
    }

    @Test
    fun historyOnTheDemoQ5FindsTheRollback() = runTest(dispatcher) {
        val vm = viewModel()
        vm.connect(ConnectTarget.Demo(DemoCar.Q5_HISTORY))
        advanceUntilIdle()
        vm.navigate(Screen.Mileage)
        advanceUntilIdle()
        val before = vm.state.value.mileage.check!!
        assertTrue("the running totals agree with the dashboard", before.verdict != MileageVerdict.SUSPICIOUS)
        vm.startHistory()
        assertTrue(vm.state.value.mileage.history.running)
        advanceUntilIdle()
        val history = vm.state.value.mileage.history
        assertEquals(null, history.error)
        val found = history.history!!
        assertEquals(3, found.faults.count { f -> f.occurrences.any { it.km != null } })
        assertEquals(1, found.totalCrashes)
        // The session clock of this test is 1970, so no date is trusted and the timeline stays empty.
        assertEquals(null, found.today)
        assertEquals(MileageVerdict.SUSPICIOUS, vm.state.value.mileage.check?.verdict)
        vm.disconnect()
        advanceUntilIdle()
    }

    @Test
    fun stellantisDemoCars() = runTest(dispatcher) {
        val vm = viewModel()
        vm.connect(ConnectTarget.Demo(DemoCar.PEUGEOT_308))
        advanceUntilIdle()
        assertEquals("stellantis", vm.state.value.summary.valueOrNull?.brand?.id)
        vm.navigate(Screen.Modules)
        advanceUntilIdle()
        assertEquals(listOf("6A8", "752", "6A9", "6B5"), vm.state.value.scan.reports.filter { it.present }.map { it.ecu.code })
        assertTrue(vm.state.value.scan.brandNotes.isEmpty())
        vm.back()
        vm.navigate(Screen.Mileage)
        advanceUntilIdle()
        val check = vm.state.value.mileage.check!!
        // Engine and gearbox agree (two rows decoded in different ways, so they bear each other out), but with no
        // dashboard value one of them is the reference and the other is a single witness: too little to say "no
        // differences found".
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, check.verdict)
        assertEquals(1, check.independentUnits)
        assertTrue(check.unconfirmed.isEmpty())
        assertTrue(check.readings.count { it.value != null } >= 2)

        vm.connect(ConnectTarget.Demo(DemoCar.FIAT_500X_GATEWAY))
        advanceUntilIdle()
        vm.navigate(Screen.Modules)
        advanceUntilIdle()
        assertEquals(listOf(io.carreader.brands.stellantis.StellantisBrandModule.GATEWAY_DENIED_NOTE), vm.state.value.scan.brandNotes)
        vm.disconnect()
        advanceUntilIdle()
    }

    @Test
    fun toyotaFordLanciaDemoCars() = runTest(dispatcher) {
        val vm = viewModel()
        vm.connect(ConnectTarget.Demo(DemoCar.TOYOTA_YARIS))
        advanceUntilIdle()
        assertEquals("toyota", vm.state.value.summary.valueOrNull?.brand?.id)
        vm.navigate(Screen.Modules)
        advanceUntilIdle()
        assertEquals(listOf("7E0", "7E2", "7B0", "7C0", "750/2A"), vm.state.value.scan.reports.filter { it.present }.map { it.ecu.code })
        vm.back()

        vm.connect(ConnectTarget.Demo(DemoCar.TOYOTA_COROLLA_UK))
        advanceUntilIdle()
        vm.navigate(Screen.Mileage)
        advanceUntilIdle()
        // Three units return the cluster's total (DID 0103): one value read three times, nothing to compare it with.
        val corolla = vm.state.value.mileage.check!!
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, corolla.verdict)
        assertEquals(2, corolla.copies.size)
        assertTrue(corolla.findings.isEmpty())
        vm.back()

        vm.connect(ConnectTarget.Demo(DemoCar.FORD_FOCUS_ROLLED_BACK))
        advanceUntilIdle()
        assertEquals("ford", vm.state.value.summary.valueOrNull?.brand?.id)
        vm.navigate(Screen.Mileage)
        advanceUntilIdle()
        val ford = vm.state.value.mileage.check!!
        // The other Ford units repeat the cluster's own value (DID DD01) and do not count as witnesses, so one
        // unit above the dashboard is a difference to look at, not yet a suspicion.
        assertEquals(MileageVerdict.DIFFERENCES, ford.verdict)
        assertEquals(97_640.0 - DemoTransports.ROLLBACK_KM, ford.dashboardKm!!, 1e-6)
        vm.back()

        vm.connect(ConnectTarget.Demo(DemoCar.MERCEDES_C_CLASS))
        advanceUntilIdle()
        assertEquals("mercedes", vm.state.value.summary.valueOrNull?.brand?.id)
        vm.navigate(Screen.Modules)
        advanceUntilIdle()
        assertEquals(listOf("7E0", "7E1", "7E2", "60A"), vm.state.value.scan.reports.filter { it.present }.map { it.ecu.code })
        vm.back()
        vm.navigate(Screen.Mileage)
        advanceUntilIdle()
        assertEquals(112_480.0, vm.state.value.mileage.check!!.dashboardKm!!, 1e-6)
        vm.back()

        vm.connect(ConnectTarget.Demo(DemoCar.SMART_FORTWO))
        advanceUntilIdle()
        assertEquals("smart", vm.state.value.summary.valueOrNull?.brand?.id)
        vm.navigate(Screen.Modules)
        advanceUntilIdle()
        assertEquals(listOf("7E0", "743", "745"), vm.state.value.scan.reports.filter { it.present }.map { it.ecu.code })
        assertEquals(listOf(io.carreader.brands.smart.SmartBrandModule.NO_LIVE_DATA_NOTE), vm.state.value.scan.brandNotes)
        vm.back()

        vm.connect(ConnectTarget.Demo(DemoCar.FORD_FIESTA_MS_CAN))
        advanceUntilIdle()
        vm.navigate(Screen.Modules)
        advanceUntilIdle()
        assertEquals(listOf("7E0", "7E1", "720-B2", "726-B2"), vm.state.value.scan.reports.filter { it.present }.map { it.ecu.code })
        vm.back()
        vm.navigate(Screen.Mileage)
        advanceUntilIdle()
        // The powertrain values on this car repeat the cluster's (DID DD01): copies are not witnesses.
        assertEquals(MileageVerdict.NOT_ENOUGH_DATA, vm.state.value.mileage.check?.verdict)
        vm.back()

        vm.connect(ConnectTarget.Demo(DemoCar.LANCIA_YPSILON))
        advanceUntilIdle()
        assertEquals("stellantis", vm.state.value.summary.valueOrNull?.brand?.id)
        vm.navigate(Screen.Modules)
        advanceUntilIdle()
        assertEquals(listOf("10", "40"), vm.state.value.scan.reports.filter { it.present }.map { it.ecu.code })
        vm.disconnect()
        advanceUntilIdle()
    }

    @Test
    fun demoPassatConnectsIdentifiesAndScans() = runTest(dispatcher) {
        val settings = InMemorySettings()
        val confirmation = DialogConfirmationPort()
        val audit = AppAuditLog(file = null)
        val traffic = RingTrafficLog(clock = { 0L })
        val deps = SessionDependencies(ClearOnlyPolicy { settings.mutationsEnabled }, confirmation, audit, traffic, { 0L })
        val vm = MainViewModel(
            transports = TransportProvider { target -> DemoTransports.create((target as ConnectTarget.Demo).car) },
            sessionFactory = { SessionFactory.create(it, deps) },
            settings = settings,
            confirmation = confirmation,
            discovery = object : DeviceDiscovery {
                override fun status() = BluetoothStatus.UNSUPPORTED
                override fun pairedDevices() = emptyList<DeviceEntry>()
                override fun scanLe() = emptyFlow<DeviceEntry>()
            },
            traffic = traffic,
            audit = audit,
            appInfo = AppInfo("test", 1, "JVM", "0"),
            cleanupScope = this,
            io = dispatcher,
            clock = { 0L },
        )
        vm.connect(ConnectTarget.Demo(DemoCar.PASSAT))
        advanceUntilIdle()
        val s = vm.state.value
        assertTrue("connected: ${s.connection}", s.connection is ConnectionState.Connected)
        val summary = s.summary.valueOrNull
        assertNotNull("summary: ${s.summary}", summary)
        assertEquals("WVWZZZ3CZGE512345", summary!!.identification.vin)
        assertNotNull("VAG module detected", summary.brand)

        vm.navigate(Screen.FaultCodes)
        advanceUntilIdle()
        assertTrue(vm.state.value.faults.dtcs[DtcSource.STORED]?.valueOrNull != null)

        vm.back()
        vm.navigate(Screen.Modules)
        advanceUntilIdle()
        val scan = vm.state.value.scan
        assertTrue("some ECU present: ${scan.reports.map { it.ecu.code to it.present }}", scan.reports.any { it.present })
        assertTrue(traffic.snapshot().isNotEmpty())
        vm.disconnect()
        advanceUntilIdle()
    }
}
