package io.carreader.app.screenshots

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import io.carreader.app.transport.ConnectTarget
import io.carreader.app.transport.DemoCar
import io.carreader.app.ui.AppRoot
import io.carreader.app.ui.Screen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The Toyota, Ford and Lancia demo cars through the real session and simulator, in Italian on a Pixel 5: module
 * scans with the localized unit names and the Ford mileage check that catches a rolled-back cluster.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BrandDemoScreenshots {
    private val phone = DeviceConfig.PIXEL_5.copy(locale = "it")

    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = phone, theme = "android:Theme.Material.Light.NoActionBar", maxPercentDifference = 0.5)

    private val h = ScreenshotHarness(demoCars = true)
    private val vm get() = h.viewModel

    @Before fun setUp() = Dispatchers.setMain(h.dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun open(car: DemoCar, screen: Screen, name: String) {
        vm.connect(ConnectTarget.Demo(car))
        h.scheduler.advanceUntilIdle()
        vm.navigate(screen)
        h.scheduler.advanceUntilIdle()
        paparazzi.unsafeUpdateConfig(deviceConfig = phone.copy(screenHeight = phone.screenHeight * 2))
        paparazzi.snapshot(name) { ScreenshotHost { AppRoot(vm, onExit = {}) } }
        vm.disconnect()
        h.scheduler.advanceUntilIdle()
    }

    @Test fun toyotaYarisModules() = open(DemoCar.TOYOTA_YARIS, Screen.Modules, "toyota-yaris-modules")

    @Test fun toyotaCorollaMileage() = open(DemoCar.TOYOTA_COROLLA_UK, Screen.Mileage, "toyota-corolla-mileage")

    @Test fun fordFocusModules() = open(DemoCar.FORD_FOCUS, Screen.Modules, "ford-focus-modules")

    @Test fun fordFocusRolledBackMileage() = open(DemoCar.FORD_FOCUS_ROLLED_BACK, Screen.Mileage, "ford-focus-rolled-back-mileage")
    @Test fun mercedesCClassModules() = open(DemoCar.MERCEDES_C_CLASS, Screen.Modules, "mercedes-c-class-modules")
    @Test fun mercedesCClassMileage() = open(DemoCar.MERCEDES_C_CLASS, Screen.Mileage, "mercedes-c-class-mileage")
    @Test fun smartFortwoModules() = open(DemoCar.SMART_FORTWO, Screen.Modules, "smart-fortwo-modules")
    @Test fun fordFiestaMsCanModules() = open(DemoCar.FORD_FIESTA_MS_CAN, Screen.Modules, "ford-fiesta-ms-can-modules")

    /** A unit whose values come from merged model tables: the rows not verified for this car are kept apart. */
    @Test
    fun fordFocusUnitValues() {
        vm.connect(ConnectTarget.Demo(DemoCar.FORD_FOCUS))
        h.scheduler.advanceUntilIdle()
        vm.navigate(Screen.Modules)
        h.scheduler.advanceUntilIdle()
        vm.navigate(Screen.EcuDetail("7E0"))
        h.scheduler.advanceUntilIdle()
        paparazzi.unsafeUpdateConfig(deviceConfig = phone.copy(screenHeight = phone.screenHeight * 4))
        paparazzi.snapshot("ford-focus-unit-values") { ScreenshotHost { AppRoot(vm, onExit = {}) } }
        vm.disconnect()
        h.scheduler.advanceUntilIdle()
    }

    @Test fun lanciaYpsilonModules() = open(DemoCar.LANCIA_YPSILON, Screen.Modules, "lancia-ypsilon-modules")
}
