package com.aidx.app

import org.junit.Assert.assertEquals
import org.junit.Test

/** Isolated behavioral tests for Quit, including failed cleanups and repeated taps. */
class AppShutdownCoordinatorTest {
    @Test fun cleanupIsOrderedAndFinishesEvenWhenAnActionFails() {
        val events = mutableListOf<String>()
        val coordinator = AppShutdownCoordinator(
            cleanupActions = listOf(
                { events += "end player" },
                { events += "stop playback service"; error("service already gone") },
                { events += "stop car music service" },
                { events += "close remote server" },
                { events += "cancel updater" },
            ),
            finishActivity = { events += "finish" },
        )

        coordinator.quit()

        assertEquals(
            listOf("end player", "stop playback service", "stop car music service",
                "close remote server", "cancel updater", "finish"),
            events,
        )
    }

    @Test fun aReentrantQuitDoesNotRestartCleanup() {
        val events = mutableListOf<String>()
        lateinit var coordinator: AppShutdownCoordinator
        coordinator = AppShutdownCoordinator(listOf({ events += "stop"; coordinator.quit() }), { events += "finish" })
        coordinator.quit()
        assertEquals(listOf("stop", "finish"), events)
    }

    @Test fun multipleQuitTapsDoNotRepeatCleanup() {
        var stopped = 0
        var finished = 0
        val coordinator = AppShutdownCoordinator(
            cleanupActions = listOf({ stopped++ }),
            finishActivity = { finished++ },
        )
        coordinator.quit()
        coordinator.quit()
        assertEquals(1, stopped)
        assertEquals(1, finished)
    }
}
