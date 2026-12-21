package io.carreader.app.device

import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import io.carreader.app.MainActivity
import io.carreader.app.R
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Opens demo cars from the connect screen in the real activity, as a person does on an Italian phone: the app
 * container, the view model, the Compose screens and the Android resources are the shipped ones. Fails on any
 * uncaught exception, on any thread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "it")
class DemoLaunchTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()
    private val errors = CopyOnWriteArrayList<Throwable>()
    private var previous: Thread.UncaughtExceptionHandler? = null

    @Before fun setUp() {
        Locale.setDefault(Locale.ITALY)
        // The phone's clock: the history then trusts the units' dates (Robolectric starts near 1970).
        android.os.SystemClock.setCurrentTimeMillis(1_797_854_400_000L)
        previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> errors += e }
    }

    @After fun tearDown() = Thread.setDefaultUncaughtExceptionHandler(previous)

    @Test
    fun q5HistoryDemoOpens() = open(R.string.connect_demo_q5_history)

    @Test
    fun passatRollbackDemoOpens() = open(R.string.connect_demo_passat_rollback)

    private fun open(label: Int) {
        val text = compose.activity.getString(label)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))
        compose.onNodeWithText(text).performClick()
        val title = compose.activity.getString(R.string.vehicle_title)
        compose.waitUntil(timeoutMillis = 60_000) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
        for (screen in listOf(R.string.mileage_title, R.string.modules_title, R.string.faults_title)) {
            val name = compose.activity.getString(screen)
            compose.onAllNodesWithText(name)[0].performScrollTo().performClick()
            repeat(20) { Thread.sleep(500); compose.waitForIdle() }
            if (screen == R.string.mileage_title) {
                val read = compose.activity.getString(R.string.history_action)
                compose.waitUntil(timeoutMillis = 60_000) { compose.onAllNodesWithText(read).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(read).performScrollTo().performClick()
                repeat(40) { Thread.sleep(500); compose.waitForIdle() }
            }
            assertTrue(errors.joinToString { it.stackTraceToString() }, errors.isEmpty())
            compose.activity.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()
        }
    }
}
