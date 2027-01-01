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
        val cleanup = main.substringAfter("cleanupActions = listOf(").substringBefore("finishActivity =")
        listOf("NowPlaying.owner?.end()", "PlaybackService::class.java", "MusicService::class.java", "LiveUpdater.controller.cancel()").forEach { assertTrue(it, cleanup.contains(it)) }
        assertTrue(main.contains("finishAndRemoveTask()"))
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertTrue(player.substringAfter("override fun end()").substringBefore("override fun open()").contains("try { stop() } finally"))
        val stop = player.substringAfter("private fun stop() {").substringBefore("private fun moveToChip")
        listOf("stopTrying()", "SessionHolder.ownership.release(this, oldSession)", "oldSession?.release()", "effects?.release()", "view.player = null", "p.release()", "player = null").forEach { assertTrue(it, stop.contains(it)) }
    }

    @Test fun updatesComeLastAfterADivider() {
        val menu = main.substringAfter("Screen.SETTINGS -> {").substringBefore("Screen.PLAYBACK -> PlaybackPage")
        assertTrue(menu.indexOf("N2K02SettingsDivider()") in 0 until menu.indexOf("\"About & updates\""))
        assertTrue(menu.contains("N2K02SettingsGroup(\"Player\")"))
        assertTrue(menu.contains("N2K02SettingsGroup(\"Library & access\")"))
        assertTrue(menu.contains("N2K02SettingsGroup(\"App\")"))
        assertTrue(menu.contains("N2K02UpdateBadge(updaterState)"))
    }

    @Test fun primaryMediaTransportAndSelectedCardsUseMeaningfulAccessibleRoles() {
        val player = src("app/src/main/java/com/aidx/app/PlayerOverlay.kt")
        val transport = player.substringAfter("private fun Transport(").substringBefore("private fun BottomArea")
        assertTrue(transport.contains("color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary"))
        assertTrue(transport.contains("backplate = true"))
        assertTrue(player.contains("if (backplate) Color.Black.copy(alpha = 0.62f) else Color.Transparent"))
        val channel = src("app/src/main/java/com/aidx/app/HomePage.kt")
            .substringAfter("private fun ChannelCard(").substringBefore("private fun Logo(")
        assertTrue(channel.contains("if (picked) scheme.surfaceContainerHigh"))
        assertTrue(channel.contains("if (picked) BorderStroke(1.5.dp, scheme.primary)"))
        assertTrue(channel.contains("color = titleInk"))
    }
    @Test fun systemThemeCannotBeOverriddenByOldBackup() {
        val theme = src("app/src/main/java/com/aidx/app/Theme.kt")
        val prefs = src("app/src/main/java/com/aidx/app/AppSettings.kt")
        val pages = src("app/src/main/java/com/aidx/app/SettingsPages.kt")
        val updater = src("app/src/main/java/com/aidx/app/LiveUpdater.kt")
        assertFalse(updater.contains("UpdateAutoInstallGuard"))
        assertTrue(theme.contains("N2K02Theme(darkTheme = isSystemInDarkTheme())"))
        assertTrue(theme.contains("N2K02DashboardTheme(content = content)"))
        assertTrue(main.contains("colorScheme.surface.luminance() > 0.179f"))
        assertTrue(main.contains("colorScheme.surfaceContainer.luminance() > 0.179f"))
        assertTrue(main.contains("isAppearanceLightStatusBars = lightStatus"))
        assertTrue(main.contains("isAppearanceLightNavigationBars = lightNavigation"))
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertTrue(player.contains("isAppearanceLightStatusBars = false"))
        assertTrue(player.contains("isAppearanceLightNavigationBars = false"))
        assertFalse(main.contains("Shade.") || prefs.contains("var shade") || pages.contains("onShade"))
        assertFalse(pages.contains("Choice(\"Look\""))
        assertTrue(main.contains("Backup & permissions"))
        for (value in listOf("SYSTEM", "LIGHT", "DARK", "unknown")) {
            val legacy = BackupText.read("AIDX backup 1\naidx_settings\tshade\ts\t$value\naidx_settings\tautoNext\tb\tfalse\n", setOf("aidx_settings"))!!
            val restorable = legacy.getValue("aidx_settings").filterKeys { Backup.transferable("aidx_settings", it) }
            assertEquals(mapOf("autoNext" to false), restorable)
        }
        assertTrue(Backup.transferable("aidx_bookmarks", "shade"))
        assertFalse(Backup.transferable("aidx_settings", "remote"))
    }

    @Test fun pictureInPictureIsWired() {
        val manifest = src("app/src/main/AndroidManifest.xml")
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertTrue(manifest.contains("supportsPictureInPicture=\"true\"") && manifest.contains("smallestScreenSize"))
        assertTrue(player.contains("setAutoEnterEnabled(") && player.contains("onPictureInPictureModeChanged("))
    }

    @Test fun liveFiguresHaveAButtonAndStartHidden() {
        val overlay = src("app/src/main/java/com/aidx/app/PlayerOverlay.kt")
        assertTrue(src("app/src/main/java/com/aidx/app/PlayerSheets.kt").contains("actions.stats(it)"))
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
        assertTrue(s.substringAfter("fun forgetLessons()").let { f -> listOf("brain", "experience", "costs", "mix", "chip").all { f.contains("$it = \"\"") } })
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
        assertTrue(chip.contains("if (output !== to) { screen?.detach(forget = true); give(to) }"))
        assertTrue("extras can come back while the chip draws alone", chip.substringAfter("override fun render(").substringBefore("override fun onPositionReset").contains("guard.recover("))
    }

    @Test fun oneBadVideoDoesNotDecideForTheNext() {
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        val change = player.substringAfter("override fun onPositionDiscontinuity(").substringBefore("override fun onIsPlayingChanged")
        assertTrue(change.contains("tuning.refuse = false") && change.contains("pilot.newVideo(") && change.contains("askAgain"))
        assertFalse(player.contains("forceAndroid"))
    }

    @Test fun playWorksAfterAnError() {
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertTrue(player.substringAfter("override fun playPause()").substringBefore("override fun skip").let { it.contains("STATE_IDLE") && it.contains("it.prepare()") })
        assertTrue("nothing goes on after the player is gone", player.substringAfter("private fun stop() {").substringBefore("p.release()").contains("stopTrying()"))
    }

    @Test fun privateVideosLeaveNoTrace() {
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertTrue(player.contains("remember = !hidden &&") && player.contains("FLAG_SECURE") && player.contains("if (hidden && !isFinishing) finish()"))
        assertTrue(player.contains("keep = !hidden") && player.contains("if (hidden) getString(R.string.private_video)"))
        assertTrue(player.indexOf("PrivateRules.mayOpen(") in 0 until player.indexOf("hidden = PrivateStore.holds("))
        assertTrue(src("app/src/main/java/com/aidx/app/PrivatePage.kt").let { it.contains("FLAG_SECURE") && it.contains("open = false") })
        assertTrue(src("app/src/main/AndroidManifest.xml").contains("android:allowBackup=\"false\""))
        // The original goes only after the copy was checked.
        val hide = src("app/src/main/java/com/aidx/app/PrivateStore.kt").substringAfter("fun hide(").substringBefore("fun show(")
        assertTrue(hide.indexOf("The copy is not complete") in 0 until hide.indexOf("deleteDocument("))
    }

    @Test fun otherAppsCannotOpenAidxsOwnFiles() {
        val own = "/data/user/0/com.aidx.app"
        for (bad in listOf("file:///data/user/0/com.aidx.app/files/private/a.mp4", "file:///data/data/com.aidx.app/files/private/a.mp4", "file:///sdcard/../data/user/0/com.aidx.app/files/private/a.mp4", "file:///data/user/0/com.aidx.app/files/%70rivate/a.mp4", "/data/user/0/com.aidx.app/files/private/a.mp4"))
            assertFalse(bad, PrivateRules.mayOpen(bad, false, own))
        for (good in listOf("file:///sdcard/Movies/a.mp4", "content://media/external/video/1", "https://a.org/x.mp4")) assertTrue(good, PrivateRules.mayOpen(good, false, own))
        assertTrue(PrivateRules.mayOpen("file:///data/user/0/com.aidx.app/files/private/a.mp4", true, own))
        assertEquals("ab12.mkv", PrivateRules.fileName("ab-12", "Film.MKV")); assertEquals("x.mp4", PrivateRules.fileName("../x", "bad/../name.sh"))
    }

    @Test fun theSubtitleKeyStaysOnThePhoneAndGoesToOneServer() {
        val s = src("app/src/main/java/com/aidx/app/OnlineSubtitles.kt")
        assertTrue(s.contains("Secret.encrypt(") && s.contains("instanceFollowRedirects = false") && SubtitleRules.HOST.startsWith("https://api.opensubtitles.com/"))
        assertEquals("sent in one place only", 2, s.split("\"Api-Key\"").size)
    }

    @Test fun videosAndLinksCanBeSharedWithAidx() {
        val m = src("app/src/main/AndroidManifest.xml")
        for (part in listOf("android.intent.action.SEND", "text/plain", "android.intent.category.BROWSABLE", "application/x-mpegurl")) assertTrue(part, m.contains(part))
    }

    @Test fun playerControlsStayReachableAndFeaturesHaveDedicatedPages() {
        assertFalse(showInlineQueueButtons(360f, 4))
        assertFalse(showInlineQueueButtons(520f, 1))
        assertTrue(showInlineQueueButtons(520f, 2))
        assertEquals("Player settings", playerSettingsTitle(PLAYER_SETTINGS_HOME))
        assertEquals("Sound", playerSettingsTitle(1))
        assertEquals("Subtitles", playerSettingsTitle(2))
        assertEquals("Tools", playerSettingsTitle(5))
        val overlay = src("app/src/main/java/com/aidx/app/PlayerOverlay.kt")
        val bottom = overlay.substringAfter("private fun BottomArea(").substringBefore("private fun Pill(")
        assertEquals(4, bottom.split("Pill(").size - 1)
        assertTrue(bottom.contains("ui.moreTab = PLAYER_SETTINGS_HOME"))
        assertTrue(bottom.contains("ui.moreTab = 1"))
        assertTrue(bottom.contains("ui.moreTab = 2"))
        val sheets = src("app/src/main/java/com/aidx/app/PlayerSheets.kt")
        for (name in playerSettingPages) assertTrue(sheets.contains("PlayerMenuRow(") && sheets.contains("\"$name\""))
        assertTrue(sheets.contains("Back to player settings"))
    }

    @Test fun fewSwitchesAndRareThingsFolded() {
        val pages = src("app/src/main/java/com/aidx/app/SettingsPages.kt")
        for (page in pages.split("internal fun ").drop(1).filter { "Page(" in it.substringBefore('{') }) assertTrue("no page is a wall of switches", page.split(" Toggle(").size - 1 <= 7)
        val overlay = src("app/src/main/java/com/aidx/app/PlayerOverlay.kt")
        assertTrue("the row under the video stays short", overlay.substringAfter("private fun BottomArea(").substringBefore("private fun Pill(").split("Pill(").size - 1 <= 9)
        val picture = src("app/src/main/java/com/aidx/app/PlayerSheets.kt").substringAfter("private fun PictureTab(").substringBefore("private fun CastTab(")
        assertTrue(picture.indexOf("Folded(") in 0 until picture.indexOf("LookSlider("))
    }

    @Test fun media3UpgradeKeepsOneVersionAndBothRenderersResetOnSeek() {
        val versions = src("gradle.properties").lineSequence().filter { it.startsWith("media3Version=") }.toList()
        assertEquals(1, versions.size)
        assertTrue(Regex("media3Version=\\d+\\.\\d+\\.\\d+").matches(versions.single()))
        for (path in listOf("app/build.gradle.kts", "engine/build.gradle.kts")) {
            val build = src(path)
            assertTrue(path, build.contains("providers.gradleProperty(\"media3Version\")"))
            val media3 = build.lineSequence().filter { it.contains("androidx.media3:media3-") }.toList()
            assertTrue(path, media3.isNotEmpty() && media3.all { it.contains(":\$media3Version") })
        }
        for ((renderer, reset) in listOf("AidxVideoRenderer.kt" to "pacer.forget()", "ChipRenderer.kt" to "guard.settle()")) {
            val code = src("engine/src/main/java/com/aidx/engine/$renderer")
            val callback = code.substringAfter("override fun onPositionReset(").substringBefore("override fun onStarted")
            assertTrue(renderer, callback.contains("sampleStreamIsResetToKeyFrame: Boolean"))
            assertTrue(renderer, callback.indexOf(reset) in 0 until callback.indexOf("super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)"))
        }
    }

    @Test fun subtitlePacketsUseTheMedia3InspectorModule() {
        val build = src("app/build.gradle.kts")
        val mediaModules = build.lineSequence().single { it.contains("androidx.media3:media3-") }
        assertTrue(mediaModules.contains("\"inspector\"") && mediaModules.contains(":\$media3Version"))
        val subtitles = src("app/src/main/java/com/aidx/app/AutoSubtitles.kt")
        assertTrue(subtitles.contains("import androidx.media3.inspector.MediaExtractorCompat"))
        assertFalse(subtitles.contains("import androidx.media3.exoplayer.MediaExtractorCompat"))
        val fallback = subtitles.substringAfter("private class PlayerPackets").substringBefore("internal class SoundReader")
        assertTrue(fallback.contains("MediaExtractorCompat(DefaultExtractorsFactory(), sources)") &&
            fallback.contains("setDataSource(uri, 0)") && fallback.contains("x.release()"))
    }

    @Test fun hardwareCodecSupportReceivesTheRendererContext() {
        val renderer = src("engine/src/main/java/com/aidx/engine/AidxVideoRenderer.kt")
        val constructor = renderer.substringAfter("class AidxVideoRenderer(").substringBefore(") : DecoderVideoRenderer")
        assertTrue(constructor.contains("private val codecContext: Context"))
        assertTrue(renderer.contains("out.add(AidxVideoRenderer(context, allowedVideoJoiningTimeMs, eventHandler, eventListener, tuning))"))
        assertTrue(renderer.contains("{ chipCan(codecContext, format) }"))
        val probe = renderer.substringAfter("private fun chipCan(").substringBefore("internal fun codecOf(")
        assertTrue(probe.contains("context: Context, format: Format"))
        assertTrue(probe.contains("it.hardwareAccelerated && it.isFormatSupported(context, format)"))
        assertTrue(probe.contains("getOrDefault(false)"))
    }

    @Test fun everyDecoderHasAStandIn() {
        val turns = src("app/src/main/java/com/aidx/app/PlayerActivity.kt").substringAfter("private fun takeTurns(").substringBefore("private var turned")
        assertTrue(turns.contains("tuning.sound = ") && turns.contains("tuning.refuse = true") && turns.contains("pilot.chipFails(") && turns.contains("p.prepare()"))
    }

    @Test fun nativeClassesKeepTheirNamesInTheRelease() {
        val rules = src("engine/consumer-rules.pro")
        val folder = listOf(File("engine/src/main/java/com/aidx/engine"), File("../engine/src/main/java/com/aidx/engine")).first { it.isDirectory }
        val names = folder.listFiles()!!.filter { "external fun" in it.readText() }.map { Regex("object (\\w+)").find(it.readText())!!.groupValues[1] }
        assertTrue(names.size >= 4)
        for (n in names) assertTrue("$n would be renamed and could not be called", "com.aidx.engine.$n " in rules)
    }

    @Test fun everyVideoStartsInItsOwnColoursOrTheUsersChoice() {
        val p = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertTrue(p.substringAfter("private fun freshColours()").substringBefore("private fun setLook").let { it.contains("setLook(kept)") && it.contains("Looks.load(settings.look)") })
        assertEquals("nothing but the user's tap on the offer turns the repair on", 1, p.split("automatic = true").size - 1)
        assertTrue("an offer is for one video", p.substringAfter("override fun takeOffer()").substringBefore("override fun scenes()").contains("change(ui.look.copy(automatic = true))"))
        assertTrue("a switch in the menu stays", p.contains("override fun look(value: PictureLook) { settings.look = Looks.save(value); change(value) }"))
        for (part in listOf("settings.aspect = next", "settings.shuffle = on", "settings.repeatOne = ui.repeatOne", "settings.repeatAll = ui.repeatAll")) assertTrue(part, p.contains(part))
    }

    @Test fun theScreenFollowsTheSensorEvenWhenRotationIsLocked() {
        assertEquals("both screens", 2, src("app/src/main/AndroidManifest.xml").split("android:screenOrientation=\"sensor\"").size - 1)
        assertTrue(src("app/src/main/java/com/aidx/app/PlayerActivity.kt").contains("if (settings.turn == Turn.PHONE) ActivityInfo.SCREEN_ORIENTATION_SENSOR else return"))
    }

    @Test fun theParentalPinCoversWhatItPromises() {
        val home = src("app/src/main/java/com/aidx/app/HomePage.kt"); val menu = src("app/src/main/java/com/aidx/app/VideoMenu.kt")
        assertTrue(main.contains("guarded { page = Screen.SETTINGS }") && main.contains("guarded { page = Screen.NETWORK }") && main.contains("guarded { page = Screen.PRIVATE }"))
        assertTrue(main.contains("guard.locked && page != Screen.HOME") && home.contains("guarded { wantsLink.value = true }"))
        assertTrue(menu.contains("VideoAction.BIN -> guarded {") && menu.contains("VideoAction.RENAME, VideoAction.PRIVATE -> guarded {"))
        assertTrue(Regex("guarded \\{\\s+bin\\.launch\\(").containsMatchIn(home) && home.split("createTrashRequest(").size == 2)
    }

    @Test fun incognitoAndHistoryOffLeaveNoTrace() {
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertTrue(player.contains("remember = !hidden && settings.history && !Incognito.on &&"))
    }

    @Test fun browserRemoteControlCannotBeReenabled() {
        val root = listOf(File("app/src/main"), File("src/main"), File("../app/src/main")).first { it.isDirectory }
        val source = root.resolve("java/com/aidx/app")
        assertFalse(source.resolve("Remote.kt").exists())
        assertFalse(source.resolve("RemoteServer.kt").exists())
        assertFalse(root.resolve("assets/remote.html").exists())
        assertFalse(main.contains("Screen.REMOTE") || main.contains("Remote."))
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertFalse(player.contains("RemotePlayer") || player.contains("Remote."))
        assertTrue(player.contains("CastControl("))
        val prefs = src("app/src/main/java/com/aidx/app/AppSettings.kt")
        assertFalse(prefs.contains("var remote"))
        assertTrue(prefs.contains("remove(\"remote\")"))
        assertFalse(Backup.transferable("aidx_settings", "remote"))
    }

    @Test fun musicIsOnlyForTheCarAndAndroid() {
        val m = src("app/src/main/java/com/aidx/app/MusicService.kt")
        assertTrue(m.contains("controller.isTrusted") && m.contains("ConnectionResult.reject()"))
        assertTrue(src("app/src/main/AndroidManifest.xml").let { it.contains("com.google.android.gms.car.application") && it.contains("MEDIA_PLAY_FROM_SEARCH") })
    }

    @Test fun thePinOpensOneThingAtATime() {
        assertTrue("the icon's link entry asks as well", main.contains("page = Screen.HOME; guarded { wantsLink.value = true }"))
        assertTrue(main.contains("if (page == Screen.HOME) guard.close() }") && main.contains("then(); if (page == Screen.HOME) guard.close()"))
        assertFalse(main.substringAfter("private fun shortcut(").substringBefore("private fun playSpoken(").contains("wantsLink"))
    }

    @Test fun musicGoesOnAsItWasMade() {
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertTrue(player.contains("tuning.room.wanted = settings.immersive && !ui.music") && player.contains("tuning.voices.strength = if (ui.music) 0f"))
        assertEquals("no small picture window for sound", 2, player.split("PipRules.autoEnter(settings.pip && !heard").size - 1)
        assertTrue(player.substringAfter("private fun leave()").substringBefore("override fun finish()").contains("if (!heard || hidden ||"))
        assertTrue("forgotten videos leave the widget too", src("app/src/main/java/com/aidx/app/RecentVideos.kt").split("ContinueWidget.refresh(app)").size == 3)
    }
}
