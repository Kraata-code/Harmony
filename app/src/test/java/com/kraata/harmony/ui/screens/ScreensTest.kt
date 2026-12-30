package com.kraata.harmony.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreensTest {
    @Test
    fun migratesRemovedTabsWithoutCreatingHome() {
        assertEquals(Screens.Home, Screens.getScreens("H").single())
        assertEquals(
            listOf(
                Screens.Home,
                Screens.Songs,
                Screens.Library,
                Screens.More,
                Screens.Folders,
            ),
            Screens.getScreens("HSMIF"),
        )
    }
}
