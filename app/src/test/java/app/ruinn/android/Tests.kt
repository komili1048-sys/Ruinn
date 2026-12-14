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
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class UiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun selection() {
        ui.onNodeWithText("Отправить").performClick()
        ui.onNodeWithText("Далее", substring = true).assertIsNotEnabled()
        ui.onNodeWithText("Фото").assertDoesNotExist()
        ui.onNodeWithText("Приложения").assertExists()
        ui.onNodeWithText("Файлы").performClick()
        ui.onNodeWithText("Выбрать папку").assertExists()
        ui.onNodeWithText("Выбрать файлы").assertExists()
    }

    @Test
    fun searchApps() {
        Assert.assertTrue(appMatches("Музыка", "com.player", " МУЗ "))
        Assert.assertTrue(appMatches("Музыка", "com.player", "PLAY"))
        Assert.assertFalse(appMatches("Музыка", "com.player", "видео"))
        ui.onNodeWithText("Отправить").performClick()
        ui.onNodeWithText("Приложения").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("пример")
        ui.onNodeWithContentDescription("Сбросить поиск").performClick()
        ui.onNode(hasSetTextAction())
            .assert(
                SemanticsMatcher.expectValue(
                    androidx.compose.ui.semantics.SemanticsProperties.EditableText,
                    androidx.compose.ui.text.AnnotatedString(""),
                )
            )
    }

    @Test
    fun installedAppIcon() {
        val pm = ui.activity.packageManager
        val shadow = org.robolectric.Shadows.shadowOf(pm)
        val id = "org.example.reader"
        val info =
            android.content.pm.ApplicationInfo().apply {
                packageName = id
                nonLocalizedLabel = "Читалка"
                sourceDir = ui.activity.applicationInfo.sourceDir
            }
        shadow.installPackage(
            android.content.pm.PackageInfo().apply {
                packageName = id
                applicationInfo = info
            }
        )
        shadow.addResolveInfoForIntent(
            android.content
                .Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER),
            android.content.pm.ResolveInfo().apply {
                activityInfo =
                    android.content.pm.ActivityInfo().apply {
                        packageName = id
                        name = "Reader"
                        applicationInfo = info
                    }
            },
        )
        shadow.setApplicationIcon(
            id,
            android.graphics.drawable.ColorDrawable(android.graphics.Color.BLUE),
        )
        model().page = "Приложения"
        ui.onNode(hasSetTextAction()).performTextInput("readER")
        ui.waitUntil(5000) {
            ui.onAllNodesWithContentDescription("Значок Читалка", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        ui.onNodeWithText("Читалка").assertIsDisplayed()
        ui.onNode(hasSetTextAction()).performTextReplacement("Нет совпадений")
        ui.onNodeWithText("Читалка").assertDoesNotExist()
        ui.onNodeWithText("Приложения не найдены").assertExists()
    }

    @Test
    fun reconnectAndProgress() {
        val m = model()
        val link = Link(m, "Телефон")
        link.event("group:2", 300)
        link.event("progress", 100)
        Assert.assertEquals(100L, link.done)
        Assert.assertFalse(link.prepareReconnect())
        link.event("lost", 0)
        link.proof = "token"
        Assert.assertFalse(link.prepareReconnect())
        link.proof = ""
        Assert.assertTrue(link.prepareReconnect())
        Assert.assertEquals(0L, link.total)
        link.event("group:2", 300)
        link.event("progress", 300)
        link.event("group:2", 120)
        link.event("progress", 70)
        Assert.assertEquals(420L, link.total)
        Assert.assertEquals(370L, link.done)
        link.cancelled = true
        Assert.assertFalse(link.prepareReconnect())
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

    @Test
    fun selectionAndUndo() {
        val m = model()
        val file = java.io.File.createTempFile("sample", ".txt", m.app.cacheDir)
        file.writeText("text")
        m.items.add(Item("План.txt", file))
        m.page = "Выбор"
        ui.onNodeWithText("Выбрано · 1 · 4 Б").performClick()
        ui.onNodeWithContentDescription("Убрать План.txt").performClick()
        ui.onNodeWithText("Список пуст").assertExists()
        ui.onNodeWithText("Вернуть").performClick()
        ui.onNodeWithText("План.txt").assertExists()
        Assert.assertEquals("text", file.readText())
        file.delete()
    }

    @Test
    fun keepSplitTogether() {
        val m = model()
        val parts =
            listOf("base.apk", "split.apk").map {
                Item(it, java.io.File(it), 10, 1, "app", "Пример")
            }
        m.items.addAll(parts)
        m.page = "Выбрано"
        ui.onNodeWithText("20 Б · APK × 2").assertExists()
        ui.onNodeWithContentDescription("Убрать Пример").performClick()
        Assert.assertTrue(m.items.isEmpty())
        ui.onNodeWithText("Вернуть").performClick()
        Assert.assertEquals(parts, m.items.toList())
    }

    @Test
    fun cancelNeedsConfirmation() {
        val m = model()
        val link = Link(m, "Планшет")
        m.links.add(link)
        m.page = "Передача"
        ui.onNodeWithText("Отменить · Планшет").performClick()
        ui.onNodeWithText("Оставить").performClick()
        Assert.assertFalse(link.cancelled)
        ui.onNodeWithText("Отменить · Планшет").performClick()
        ui.onNodeWithText("Да, отменить").performClick()
        Assert.assertTrue(link.cancelled)
    }

    @Test
    fun refreshKeepsOnlyOneDevice() {
        val m = model()
        val first = Peer("first", "Телефон", "address")
        m.scanned = "ruinn/2|first"
        m.discovered(first)
        m.discovered(first.copy(name = "Другое имя"))
        Assert.assertEquals(1, m.chosen.size)
        Assert.assertEquals("Другое имя", m.chosen.single().name)
        m.discovered(first.copy(id = "second"))
        Assert.assertTrue(m.chosen.isEmpty())
        Assert.assertEquals("", m.scanned)
        Assert.assertEquals(setOf("second"), m.peers.keys.toSet())
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-xhdpi")
    fun rendersSelection() {
        capture("home")
        ui.onNodeWithText("Отправить").performClick()
        ui.onNodeWithText("Файлы").assertIsDisplayed()
        capture("selection")
    }

    private fun capture(name: String) {
        ui.runOnIdle {
            val view = ui.activity.window.decorView
            val bitmap =
                android.graphics.Bitmap.createBitmap(
                    view.width,
                    view.height,
                    android.graphics.Bitmap.Config.ARGB_8888,
                )
            view.draw(android.graphics.Canvas(bitmap))
            val out = java.io.File("build/reports/screens/$name.png")
            requireNotNull(out.parentFile).mkdirs()
            out.outputStream().use {
                Assert.assertTrue(
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                )
            }
        }
    }
}
