package ru.kult

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.room.Room
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class OfflineApp : Kult() {
    override val repo by lazy {
        Repository(
            this,
            Room.inMemoryDatabaseBuilder(this, Library::class.java).build(),
            object : FilesApi {
                override suspend fun file(path: String): ResponseBody = throw IOException()
            },
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = OfflineApp::class, qualifiers = "ru-rRU-w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun await(text: String) {
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun screenshot(name: String) {
        val path = System.getProperty("kult.shots") ?: return
        val image =
            ui.runOnIdle {
                val view = ui.activity.window.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
                    view.draw(android.graphics.Canvas(it))
                }
            }
        File(path, name + ".png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun browseSaveVisit() {
        await("Пропустить")
        screenshot("welcome")
        ui.onNodeWithText("Пропустить").performClick()
        await("Для тебя")
        ui.waitForIdle()
        if (System.getProperty("kult.shots") != null) {
            ui.waitUntil(10000) {
                ui.onAllNodesWithContentDescription("В избранное")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            screenshot("feed")
        }
        val repo = (ui.activity.application as Kult).repo
        runBlocking { repo.importCatalog(fixture().toByteArray()) }
        await("Тестовый спектакль")
        ui.onAllNodesWithContentDescription("В избранное")[0].performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithContentDescription("Убрать из избранного")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        ui.onNodeWithText("Избранное").performClick()
        await("Предстоящие")
        ui.onNodeWithText("Тестовый спектакль").performClick()
        await("Отметить посещение")
        ui.onNodeWithText("Отметить посещение").performClick()
        ui.onNodeWithContentDescription("Оценка 5 из 5").performClick()
        ui.onNodeWithText("Сохранить").performClick()
        await("Изменить посещение")
    }
}
