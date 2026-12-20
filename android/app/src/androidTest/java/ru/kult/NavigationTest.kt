package ru.kult

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test

class NavigationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun firstRun() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("Пропустить").fetchSemanticsNodes().isNotEmpty() ||
                ui.onAllNodesWithText("Для тебя").fetchSemanticsNodes().isNotEmpty()
        }
        if (ui.onAllNodesWithText("Пропустить").fetchSemanticsNodes().isNotEmpty()) {
            ui.onNodeWithText("Пропустить").performClick()
        }
        ui.waitUntil(10000) { ui.onAllNodesWithText("Для тебя").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Все").performClick()
        ui.onNodeWithText("Настройки").performClick()
        ui.onNodeWithText("Мои интересы").assertIsDisplayed()
    }
}
