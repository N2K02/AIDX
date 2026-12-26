package com.aidx.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source-level guard for the shared N2K02 layout: header, navigation, Quit, Settings order, no Logs page. */
class UiContractTest {
    private fun src(p: String) = listOf(File(p), File("../$p")).first { it.isFile }.readText()
    private val main = src("app/src/main/java/com/aidx/app/MainActivity.kt")

    @Test fun headerHasPageOnTheLeftAndAppOnTheRight() {
        val header = main.substringAfter("topBar = {").substringBefore("bottomBar = {")
        assertTrue(header.indexOf("Text(page.title") in 0 until header.indexOf("Text(\"AIDX\""))
        assertTrue(header.contains("N2K02AppIcon"))
        assertFalse("No double title", header.contains("N2K02UpdateTitle("))
        assertEquals(2, header.split("Text(").size - 1)
    }

    @Test fun quitFollowsSettingsAndStopsOwnWork() {
        val home = main.indexOf("label = { Text(\"Home\") }")
        val settings = main.indexOf("label = { Text(\"Settings\") }")
        val quit = main.indexOf("label = { Text(\"Quit\") }")
        assertTrue(home in 0 until settings && settings < quit)
        assertTrue(main.contains("LiveUpdater.controller.cancel()") && main.contains("finishAndRemoveTask()"))
    }

    @Test fun updatesComeLastAfterADivider() {
        val menu = main.substringAfter("Screen.SETTINGS -> {").substringBefore("Screen.PLAYBACK -> PlaybackPage")
        assertTrue(menu.indexOf("HorizontalDivider(") in 0 until menu.indexOf("\"About & updates\""))
    }

    @Test fun pictureInPictureIsWired() {
        val manifest = src("app/src/main/AndroidManifest.xml")
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertTrue(manifest.contains("supportsPictureInPicture=\"true\"") && manifest.contains("smallestScreenSize"))
        assertTrue(player.contains("setAutoEnterEnabled(") && player.contains("onPictureInPictureModeChanged("))
    }

    @Test fun liveFiguresHaveAButtonAndStartHidden() {
        val overlay = src("app/src/main/java/com/aidx/app/PlayerOverlay.kt")
        assertTrue(overlay.contains("actions.stats(!ui.showStats)"))
        assertTrue(overlay.contains("if (ui.showStats && ui.stats.isNotEmpty())"))
        assertTrue(src("app/src/main/java/com/aidx/app/AppSettings.kt").contains("getBoolean(\"showFigures\", false)"))
    }

    @Test fun noLogsPageAndNoStoredLogs() {
        assertFalse(main.contains("LOGS"))
        assertFalse(src("app/src/main/java/com/aidx/app/AppLog.kt").contains("appendText("))
    }

    @Test fun theBrainIsOnByDefaultAndGivesWayToTheUser() {
        assertTrue(src("app/src/main/java/com/aidx/app/AppSettings.kt").contains("flag(\"autopilot\", true)"))
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        for (part in listOf("BARS", "SOUND", "SUBTITLES")) assertTrue(part, player.contains("hands(Autopilot.Part.$part"))
        assertTrue("switching it off undoes its changes", player.contains("if (!on) obey(Autopilot.Orders())"))
        assertTrue(main.contains("SettingsLink(Screen.BRAIN"))
    }

    @Test fun playbackFiguresKeepTheLastFewAndNoAddresses() {
        var book = ""
        for (i in 1L..15L) { book = PlayBook.add(book, i, "first\nline"); book = PlayBook.add(book, i, "play $i") }
        assertTrue(book.lines().size == 12 && book.lines().last() == "15 play 15" && book.lines().first() == "4 play 4")
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        val report = player.substringAfter("private fun report(").substringBefore("private var lastPlay")
        assertTrue("no names", !report.contains("title") && !report.contains("uri"))
    }

    @Test fun thereIsNothingToChooseAboutDecodersAndProcessors() {
        val s = src("app/src/main/java/com/aidx/app/AppSettings.kt")
        for (old in listOf("DecoderOrder", "EnhanceMode", "Goal")) { assertFalse(old, s.contains(old)); assertFalse(old, main.contains(old)) }
        assertFalse(main.contains("RadioButton(") || main.contains("\"Decoder\"") || main.contains("\"Processors\""))
        val brain = main.substringAfter("private fun BrainPage(").substringBefore("private fun PlaybackPage(")
        assertTrue("one page shows every processor", listOf("CPU", "Chip", "GPU", "NPU").all { brain.contains("Node(\"$it\"") })
        assertFalse("no switches on it", brain.contains("Toggle("))
        assertTrue(s.substringAfter("fun forgetLessons()").let { f -> listOf("brain", "experience", "costs", "mix", "chip").all { f.contains("$it = \"\"") } && !f.contains("taste =") })
    }

    @Test fun aPhoneOnTheChargerNeverSavesBattery() {
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertTrue(player.contains("battery.update(now, charging || manager.isCharging,"))
        assertTrue("the plug counts, not only a rising battery", player.contains("charging = (state?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0"))
    }

    @Test fun theChipLetsGoOfTheScreenBeforeItDisappears() {
        val chip = src("engine/src/main/java/com/aidx/engine/ChipRenderer.kt")
        val gone = chip.substringAfter("if (real == null) {").substringBefore("} else route()")
        assertTrue(gone.indexOf("give(null)") in 0 until gone.indexOf("screen?.detach()"))
        assertTrue(chip.substringAfter("override fun onDisabled()").substringBefore("override fun onReset()").contains("screen?.detach()"))
        // The decoder must leave the screen before the GPU may use it.
        assertTrue(chip.indexOf("give(s.input)") in 0 until chip.indexOf("s.attach(to"))
        assertTrue(chip.contains("if (output !== to) { screen?.detach(); give(to) }"))
    }
}
