package app.ruinn.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class LimitsTest {
    @Test
    fun sizes() {
        listOf(0L, 1L, 4294967297L, 5999999999L, 6000000000L).forEach {
            Assert.assertTrue(validSize(it))
        }
        Assert.assertFalse(validSize(-1))
        Assert.assertFalse(validSize(6000000001L))
    }

    @Test
    fun names() {
        Assert.assertEquals("Файл", clean(".."))
        Assert.assertEquals("a_b_c", clean("a/b\tc"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun selection() {
        ui.onNodeWithText("Отправить").performClick()
        ui.onNodeWithText("Далее", substring = true).assertIsNotEnabled()
        ui.onNodeWithText("Фото").assertExists()
    }

    @Test
    fun settings() {
        ui.onNodeWithContentDescription("Настройки").performClick()
        ui.onNodeWithText("Выбрать папку").assertExists()
    }

    private fun model() = androidx.lifecycle.ViewModelProvider(ui.activity)[Model::class.java]

    @Test
    fun noAutoAccept() {
        val m = model()
        val link = Link(m, "Телефон")
        val offer =
            java.util.concurrent.CompletableFuture.supplyAsync { link.event("offer:Фото.jpg", 123) }
        ui.waitUntil(5000) { m.questions.isNotEmpty() || offer.isDone }
        ui.onNodeWithText("Принять").assertIsNotEnabled()
        Assert.assertFalse(offer.isDone)
        ui.onNodeWithText("Отклонить").performClick()
        Assert.assertEquals("", offer.get(5, java.util.concurrent.TimeUnit.SECONDS))
        Assert.assertTrue(m.history.isEmpty())
    }

    @Test
    fun historyOnly() {
        val m = model()
        m.record("Телефон", "Фото.jpg", true)
        m.page = "История"
        ui.onNodeWithText("Телефон · Отправлено · Фото.jpg · ", substring = true).assertExists()
        ui.onNodeWithText("МБ/с", substring = true).assertDoesNotExist()
        Assert.assertTrue(m.log.delete())
    }

    @Test
    fun qrReplay() {
        val m = model()
        m.refresh()
        val link = Link(m, "Телефон")
        link.ticket = m.qr
        val proof = "proof:" + m.qr.split("|")[3]
        Assert.assertEquals("yes", link.event(proof, 0))
        Assert.assertEquals("cancel", link.event(proof, 0))
        Assert.assertTrue(m.history.isEmpty())
    }

    @Test
    fun twoIndependentPeers() {
        val m = model()
        val a = Link(m, "Первый")
        val b = Link(m, "Второй")
        m.links.addAll(listOf(a, b))
        a.total = 10
        b.total = 10
        a.done = 3
        b.done = 7
        m.page = "Передача"
        ui.onNodeWithText("Общий прогресс · 50%").assertExists()
        ui.onNodeWithText("30%").assertExists()
        Assert.assertEquals(7L, b.done)
    }
}
