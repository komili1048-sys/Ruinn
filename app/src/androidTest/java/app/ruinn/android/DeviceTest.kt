package app.ruinn.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun nativeIdentityAndHome() {
        val model = androidx.lifecycle.ViewModelProvider(ui.activity)[Model::class.java]
        ui.waitUntil(10000) { model.qr.isNotEmpty() }
        val parts = model.qr.split("|")
        assertEquals("ruinn/1", parts.first())
        assertEquals(digest(Link(model, "").identity().toByteArray()), parts[2])
        ui.onNodeWithText("Получить").assertIsEnabled()
        ui.onNodeWithText("Отправить").performClick()
        ui.onNodeWithText("Далее", substring = true).assertIsNotEnabled()
    }
}
