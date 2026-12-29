package com.grayvines.roche.baselineprofile

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.TraceSectionMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalMetricApi::class)
@RunWith(AndroidJUnit4::class)
class InboxMacrobenchmark {
    @get:Rule val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun coldStartupToHome() {
        benchmarkRule.measureRepeated(
            packageName = PACKAGE,
            metrics =
                listOf(
                    StartupTimingMetric(),
                    FrameTimingMetric(),
                    TraceSectionMetric(TRACE_HOME_LOAD),
                ),
            compilationMode = CompilationMode.Partial(),
            iterations = ITERATIONS,
            startupMode = StartupMode.COLD,
            setupBlock = { pressHome() },
        ) {
            startActivityAndWait()
            waitForHomeReady(device)
        }
    }

    @Test
    fun openInboxFromHome() {
        benchmarkRule.measureRepeated(
            packageName = PACKAGE,
            metrics =
                listOf(
                    FrameTimingMetric(),
                    TraceSectionMetric(TRACE_INBOX_ASSEMBLE_STATE),
                ),
            compilationMode = CompilationMode.Partial(),
            iterations = ITERATIONS,
            startupMode = StartupMode.WARM,
            setupBlock = {
                pressHome()
                startActivityAndWait()
                waitForHomeReady(device)
            },
        ) {
            openInbox(device)
            waitForInboxLoaded(device)
        }
    }

    @Test
    fun openInboxColdStartup() {
        benchmarkRule.measureRepeated(
            packageName = PACKAGE,
            metrics =
                listOf(
                    StartupTimingMetric(),
                    FrameTimingMetric(),
                    TraceSectionMetric(TRACE_INBOX_LOAD_WINDOW),
                    TraceSectionMetric(TRACE_INBOX_QUERY_IDS),
                    TraceSectionMetric(TRACE_INBOX_FEEDS_AND_TAGS),
                    TraceSectionMetric(TRACE_INBOX_BATCH_DISMISS_SUMMARY),
                    TraceSectionMetric(TRACE_INBOX_ASSEMBLE_STATE),
                ),
            compilationMode = CompilationMode.Partial(),
            iterations = ITERATIONS,
            startupMode = StartupMode.COLD,
            setupBlock = { pressHome() },
        ) {
            startActivityAndWait()
            waitForHomeReady(device)
            openInbox(device)
            waitForInboxLoaded(device)
        }
    }

    @Test
    fun scrollInboxList() {
        benchmarkRule.measureRepeated(
            packageName = PACKAGE,
            metrics = listOf(FrameTimingMetric()),
            compilationMode = CompilationMode.Partial(),
            iterations = ITERATIONS,
            startupMode = StartupMode.WARM,
            setupBlock = {
                pressHome()
                startActivityAndWait()
                waitForHomeReady(device)
                openInbox(device)
                waitForInboxLoaded(device)
            },
        ) {
            val list =
                checkNotNull(
                    device.wait(Until.findObject(By.res(INBOX_LIST_TAG)), SHORT_TIMEOUT_MS)
                ) {
                    "Expected $INBOX_LIST_TAG on screen; seed test data before running scrollInboxList"
                }
            list.setGestureMargin(device.displayWidth / GESTURE_MARGIN_DIVISOR)
            repeat(SCROLL_FLING_COUNT) {
                list.fling(Direction.DOWN)
                device.waitForIdle()
            }
            repeat(SCROLL_FLING_COUNT) {
                list.fling(Direction.UP)
                device.waitForIdle()
            }
        }
    }

    private fun waitForHomeReady(device: UiDevice) {
        check(device.wait(Until.hasObject(By.res(BOTTOM_NAV_TAG)), TIMEOUT_MS)) {
            "Timed out waiting for $BOTTOM_NAV_TAG on Home screen"
        }
        check(device.wait(Until.hasObject(By.res(HOME_SCREEN_TAG)), TIMEOUT_MS)) {
            "Timed out waiting for $HOME_SCREEN_TAG"
        }
        check(device.wait(Until.gone(By.res(HOME_INBOX_LOADING_TAG)), TIMEOUT_MS)) {
            "Timed out waiting for $HOME_INBOX_LOADING_TAG to finish"
        }
        device.waitForIdle()
    }

    private fun openInbox(device: UiDevice) {
        val targetTag =
            if (device.hasObject(By.res(OPEN_INBOX_BTN_TAG))) {
                OPEN_INBOX_BTN_TAG
            } else {
                BOTTOM_TAB_INBOX_TAG
            }
        clickWithRetry(device, targetTag)
    }

    private fun waitForInboxLoaded(device: UiDevice) {
        check(device.wait(Until.hasObject(By.res(INBOX_PULL_TO_REFRESH_TAG)), TIMEOUT_MS)) {
            "Timed out waiting for $INBOX_PULL_TO_REFRESH_TAG"
        }
        check(device.wait(Until.gone(By.res(INBOX_LOADING_STATE_TAG)), TIMEOUT_MS)) {
            "Timed out waiting for $INBOX_LOADING_STATE_TAG to finish"
        }
        if (!device.hasObject(By.res(INBOX_LIST_TAG))) {
            check(
                device.wait(Until.hasObject(By.text(INBOX_EMPTY_ACTION_TEXT)), SHORT_TIMEOUT_MS)
            ) {
                "Expected either $INBOX_LIST_TAG or '$INBOX_EMPTY_ACTION_TEXT' after Inbox loaded"
            }
        }
        device.waitForIdle()
    }

    private fun clickWithRetry(device: UiDevice, resId: String) {
        repeat(MAX_CLICK_ATTEMPTS) { attempt ->
            try {
                val target =
                    checkNotNull(device.wait(Until.findObject(By.res(resId)), TIMEOUT_MS)) {
                        "Timed out waiting to click $resId"
                    }
                target.click()
                device.waitForIdle()
                return
            } catch (err: StaleObjectException) {
                if (attempt == MAX_CLICK_ATTEMPTS - 1) throw err
                device.waitForIdle()
            }
        }
    }

    private companion object {
        const val PACKAGE = "com.grayvines.roche"
        const val BOTTOM_NAV_TAG = "bottom_nav_bar"
        const val HOME_SCREEN_TAG = "home_screen"
        const val HOME_INBOX_LOADING_TAG = "home_inbox_loading_state"
        const val OPEN_INBOX_BTN_TAG = "home_open_inbox_btn"
        const val BOTTOM_TAB_INBOX_TAG = "bottom_tab_inbox"
        const val INBOX_PULL_TO_REFRESH_TAG = "inbox_pull_to_refresh"
        const val INBOX_LOADING_STATE_TAG = "inbox_loading_state"
        const val INBOX_LIST_TAG = "inbox_list"
        const val INBOX_EMPTY_ACTION_TEXT = "Manage Feeds"

        const val TRACE_HOME_LOAD = "roche.home.load"
        const val TRACE_INBOX_LOAD_WINDOW = "roche.inbox.loadWindow"
        const val TRACE_INBOX_QUERY_IDS = "roche.inbox.queryIds"
        const val TRACE_INBOX_FEEDS_AND_TAGS = "roche.inbox.feedsAndTags"
        const val TRACE_INBOX_BATCH_DISMISS_SUMMARY = "roche.inbox.batchDismissSummary"
        const val TRACE_INBOX_ASSEMBLE_STATE = "roche.inbox.assembleState"

        const val ITERATIONS = 5
        const val TIMEOUT_MS = 10_000L
        const val SHORT_TIMEOUT_MS = 1_000L
        const val MAX_CLICK_ATTEMPTS = 3
        const val GESTURE_MARGIN_DIVISOR = 5
        const val SCROLL_FLING_COUNT = 2
    }
}
