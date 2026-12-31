package ru.forum.adbfastboottool

import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.LocaleList
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.core.view.descendants
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.forum.adbfastboottool.AdbWifiDiscovery.Endpoint
import ru.forum.adbfastboottool.AdbWifiDiscovery.Kind

/** Installed-app UI checks use emulator fixtures only and never execute a device operation. */
@RunWith(AndroidJUnit4::class)
class InterfacePolishAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val prefs get() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private var previousTheme: String? = null
    private var previousLanguage: String? = null
    private var previousPlatformLanguage = ""
    private val state get() = File(context.filesDir, "execution-state")
    private val fixture get() = File(context.filesDir, "ui-queue-fixture.img")
    private val tabs = listOf(
        Triple(R.id.tabHome, R.id.pageHome, "home"),
        Triple(R.id.tabFastboot, R.id.containerFastboot, "quick"),
        Triple(R.id.tabAdb, R.id.containerAdb, "sideload"),
        Triple(R.id.tabUnlock, R.id.pageUnlock, "unlock"),
        Triple(R.id.tabSettings, R.id.pageSettings, "settings")
    )

    @Before fun prepareEmulator() {
        previousLanguage = prefs.getString("language_tag", null)
        if (Build.VERSION.SDK_INT >= 33) {
            previousPlatformLanguage = context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags()
        }
        prefs.edit().putString("language_tag", "ru").commit()
        instrumentation.runOnMainSync {
            OnboardingGate.complete()
            DeviceSessionStore.viewModelStore.clear()
            setTestLocale("ru")
        }
        state.deleteRecursively()
    }

    @After fun clearEmulatorFixtures() {
        instrumentation.runOnMainSync {
            DeviceSessionStore.viewModelStore.clear()
            previousTheme?.let { AppTheme.setMode(context, it) }
            setTestLocale(if (Build.VERSION.SDK_INT >= 33) previousPlatformLanguage else previousLanguage.orEmpty())
        }
        prefs.edit().putString("language_tag", previousLanguage).commit()
        state.deleteRecursively()
        fixture.delete()
    }

    private fun vm() = DeviceSessionStore.get(context.applicationContext as Application)
    private fun setTestLocale(tag: String) {
        if (Build.VERSION.SDK_INT >= 33) {
            // No active AppCompatActivity exists in setup; use the framework's per-app locale API.
            context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(tag)
        } else {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
        }
    }
    private fun list(activity: MainActivity) = activity.findViewById<RecyclerView>(R.id.rvMassQueue)
    private fun waitUi(scenario: ActivityScenario<MainActivity>, seconds: Long = 10, condition: (MainActivity) -> Boolean) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition(it) }
            if (ready) return
            check(System.nanoTime() < deadline) { "UI did not reach the expected state" }
            Thread.sleep(20)
        }
    }
    // IME can survive a previous instrumentation Activity on API 26. A focused
    // manual partition field shrinks the Mass queue to zero visible rows; do
    // not mistake that for a scrolling/RecyclerView regression.
    private fun dismissIme(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            val input = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            input.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
            activity.currentFocus?.clearFocus()
        }
        waitUi(scenario) { activity ->
            ViewCompat.getRootWindowInsets(activity.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == false
        }
    }

    private fun fullyVisible(view: View) {
        val rect = Rect()
        assertTrue(view.getGlobalVisibleRect(rect))
        assertEquals(view.height, rect.height())
        assertEquals(view.width, rect.width())
    }
    private fun openMass(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity {
            it.findViewById<View>(R.id.tabFastboot).performClick()
            it.findViewById<View>(R.id.btnFastbootSectionMass).performClick()
        }
        waitUi(scenario) { list(it).childCount > 0 }
    }

    @Test fun thousandRowsRecycleAndKeepOrderFormAndScrollAcrossRecreation() {
        fixture.writeBytes(ByteArray(512))
        val source = FirmwareSource.WorkspaceFile(fixture)
        val targets = (0 until 1000).map { "p${it.toString().padStart(4, '0')}" }
        lateinit var items: List<FlashQueueDraftItem>
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openMass(scenario)
            // A standalone launch must discard an old uncommitted draft. Populate this
            // live task through the real batched verification path instead of reviving a ghost.
            scenario.onActivity { vm().addFlashQueueSources(targets.map { it to source }) }
            waitUi(scenario, seconds = 45) { list(it).adapter!!.itemCount == targets.size + 1 }
            scenario.onActivity { activity ->
                items = vm().currentFlashOperationDraft().items
                assertEquals(targets, items.map { it.partition })
                assertEquals(1001, list(activity).adapter!!.itemCount)
                assertEquals("Populated ConcatAdapter must allow saved scroll restoration",
                    RecyclerView.Adapter.StateRestorationPolicy.ALLOW,
                    list(activity).adapter!!.stateRestorationPolicy)
                assertTrue("Queue inflated too many views", list(activity).childCount < 30)
                assertTrue(activity.findViewById<View>(R.id.btnMassSelectImage).hasOnClickListeners())
                assertTrue(activity.findViewById<View>(R.id.btnMassSelectMultiple).hasOnClickListeners())
            }
            dismissIme(scenario)
            AndroidUiCapture.save(scenario, "mass-1000-header.png")
            // The first RecyclerView layout may still be consuming a queued
            // layout pass on API 26. Request scroll after that frame, then
            // require the *actual* adapter row 251 before changing its order.
            scenario.onActivity {
                val queue = list(it)
                queue.post { (queue.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(250, 0) }
            }
            waitUi(scenario) { list(it).findViewHolderForAdapterPosition(251) != null }
            scenario.onActivity { activity ->
                assertNull(activity.findViewById<View>(R.id.btnMassSelectMultiple))
                val row = list(activity).findViewHolderForAdapterPosition(251)!!.itemView
                assertTrue(row.findViewById<TextView>(R.id.tvQueuePartition).text.contains("p0250"))
                row.findViewById<View>(R.id.btnQueueUp).performClick()
                assertEquals("p0250", vm().currentFlashOperationDraft().items[249].partition)
            }
            waitUi(scenario) {
                list(it).findViewHolderForAdapterPosition(250)?.itemView
                    ?.findViewById<TextView>(R.id.tvQueuePartition)?.text?.contains("p0250") == true
            }
            scenario.onActivity {
                list(it).findViewHolderForAdapterPosition(250)!!.itemView.findViewById<View>(R.id.btnQueueDown).performClick()
                assertEquals("p0250", vm().currentFlashOperationDraft().items[250].partition)
            }
            waitUi(scenario) {
                list(it).findViewHolderForAdapterPosition(251)?.itemView
                    ?.findViewById<TextView>(R.id.tvQueuePartition)?.text?.contains("p0250") == true
            }
            var firstVisible = -1
            var anchorText = ""
            scenario.onActivity {
                list(it).findViewHolderForAdapterPosition(251)!!.itemView.findViewById<View>(R.id.btnQueueRemove).performClick()
                assertEquals(items.filter { item -> item.partition != "p0250" }, vm().currentFlashOperationDraft().items)
            }
            // Wait for the removed-row diff AND the actual layout frame;
            // adapter count alone can update before API 26 attaches row views.
            waitUi(scenario) {
                val queue = list(it)
                val position = (queue.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
                queue.adapter!!.itemCount == 1000 && position > 1 &&
                    !queue.hasPendingAdapterUpdates() &&
                    queue.findViewHolderForAdapterPosition(position) != null
            }
            scenario.onActivity {
                val queue = list(it)
                firstVisible = (queue.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
                assertTrue("Queue lost its deep scroll anchor before recreation", firstVisible > 1)
                anchorText = queue.findViewHolderForAdapterPosition(firstVisible)!!
                    .itemView.findViewById<TextView>(R.id.tvQueuePartition).text.toString()
            }
            scenario.recreate()
            waitUi(scenario) {
                val queue = list(it)
                queue.adapter!!.itemCount == 1000 &&
                    (queue.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition() == firstVisible &&
                    queue.findViewHolderForAdapterPosition(firstVisible)?.itemView
                        ?.findViewById<TextView>(R.id.tvQueuePartition)?.text?.toString() == anchorText
            }
            scenario.onActivity {
                assertEquals(View.VISIBLE, it.findViewById<View>(R.id.fastbootMassSection).visibility)
                fullyVisible(it.findViewById(R.id.btnMassExecute))
                fullyVisible(it.findViewById(R.id.btnMassReboot))
                assertTrue(list(it).childCount < 30)
                assertFalse(vm().operationActive.value!!)
            }
            AndroidUiCapture.save(scenario, "mass-999-restored.png")
            scenario.onActivity { (list(it).layoutManager as LinearLayoutManager).scrollToPositionWithOffset(0, 0) }
            waitUi(scenario) { it.findViewById<View>(R.id.btnMassSelectMultiple) != null }
            scenario.onActivity {
                fullyVisible(it.findViewById(R.id.btnMassPreview))
                assertTrue(it.findViewById<View>(R.id.btnMassClearQueue).hasOnClickListeners())
                assertEquals(items.filter { item -> item.partition != "p0250" }, vm().currentFlashOperationDraft().items)
            }
        }
    }

    private fun capturePages(scenario: ActivityScenario<MainActivity>, prefix: String) {
        // Preserve the exact visibility assertions with a clean, keyboard-free viewport.
        dismissIme(scenario)
        waitUi(scenario) { it.resources.configuration.locales[0].language == "ru" }
        tabs.forEach { (tab, page, name) ->
            scenario.onActivity {
                it.findViewById<View>(tab).performClick()
                if (tab == R.id.tabFastboot) it.findViewById<View>(R.id.btnFastbootSectionQuick).performClick()
            }
            AndroidUiCapture.save(scenario, "$prefix-$name.png")
            // An animation-free emulator can still deliver a final system-bar
            // resize after the captured frame. Keep the exact full visibility
            // requirement, but wait for stable window insets before asserting.
            waitUi(scenario) { activity ->
                tabs.all { (button, _, _) ->
                    val label = activity.findViewById<TextView>(button)
                    val rect = Rect()
                    label.isShown && label.getGlobalVisibleRect(rect) &&
                        rect.width() == label.width && rect.height() == label.height
                }
            }
            scenario.onActivity {
                assertEquals(View.VISIBLE, it.findViewById<View>(page).visibility)
                fullyVisible(it.findViewById(R.id.btnHeaderWifi))
                fullyVisible(it.findViewById(R.id.btnTerminalOpen))
                if (tab == R.id.tabHome) {
                    fullyVisible(it.findViewById(R.id.homeDeviceHeading))
                    assertTrue(it.findViewById<View>(R.id.homeDeviceFacts).isShown)
                }
                assertEquals("Главная", it.findViewById<TextView>(R.id.tabHome).text.toString())
                tabs.forEach { (button, _, _) ->
                    val label = it.findViewById<TextView>(button)
                    fullyVisible(label)
                    assertEquals("Navigation label wraps: ${label.text}", 1, label.lineCount)
                }
                if (page == R.id.containerFastboot) {
                    listOf(R.id.btnFastbootSectionQuick, R.id.btnFastbootSectionMass, R.id.btnFastbootSectionTools).forEach { id ->
                        val label = it.findViewById<TextView>(id)
                        assertEquals("Section label wraps: ${label.text}", 1, label.lineCount)
                    }
                }
                assertFalse(vm().operationActive.value!!)
            }
        }
        openMass(scenario)
        AndroidUiCapture.save(scenario, "$prefix-mass-empty.png")
        scenario.onActivity {
            assertEquals("Header alone must not permit queue state restoration",
                RecyclerView.Adapter.StateRestorationPolicy.PREVENT,
                list(it).adapter!!.stateRestorationPolicy)
            assertFalse(it.findViewById<View>(R.id.btnMassExecute).isEnabled)
            fullyVisible(it.findViewById(R.id.btnMassExecute))
            val reboot = it.findViewById<TextView>(R.id.btnMassReboot)
            fullyVisible(reboot)
            assertTrue(reboot.hasOnClickListeners())
            assertEquals(it.getString(R.string.flash_rev7_reboot), (reboot.text.takeIf { label -> label.isNotEmpty() } ?: reboot.contentDescription).toString())
            if (it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                fullyVisible(it.findViewById(R.id.btnMassSelectMultiple))
                fullyVisible(it.findViewById(R.id.btnMassSelectImage))
            }
            val tools = it.findViewById<View>(R.id.btnFastbootSectionTools)
            fullyVisible(tools)
            assertEquals(View.GONE, it.findViewById<View>(R.id.fastbootToolsSection).visibility)
            assertTrue(tools.performClick())
            assertTrue(it.findViewById<View>(R.id.fastbootToolsSection).isShown)
            assertFalse(it.findViewById<View>(R.id.fastbootMassSection).isShown)
            assertFalse(it.findViewById<View>(R.id.btnToolErase).isShown)
            assertTrue(it.findViewById<View>(R.id.sparseSource).isShown)
            if (prefix != "landscape-large") assertFalse(it.findViewById<View>(R.id.sparseConvert).isEnabled)
            assertEquals("512 МиБ", it.imageSize(512L * 1024 * 1024))
            assertTrue(it.sparseFailure("simg2img: bad CRC32 chunk").startsWith("Ошибка"))
            assertTrue(it.sparseFailure("simg2img: truncated sparse image").contains("обрывается"))
            assertFalse(it.sparseFailure("simg2img: system failure").contains("system failure"))
            assertEquals("Конвертация образа · sample.img → RAW", it.getString(R.string.sparse_started, "sample.img"))
        }
        AndroidSparseImage.Writer(fixture, 4096, 131072L).use { writer ->
            writer.fill(0x04030201, 131072L)
            writer.finish()
        }
        scenario.onActivity { it.sparsePanel.select(android.net.Uri.fromFile(fixture)) }
        waitUi(scenario) { it.findViewById<TextView>(R.id.sparseSize).text.toString() == "512 МиБ" }
        scenario.onActivity {
            assertEquals("ui-queue-fixture_raw.img", it.findViewById<EditText>(R.id.sparseOutput).text.toString())
            assertFalse(vm().workspaceImport.isBusy)
        }
        AndroidUiCapture.save(scenario, "$prefix-tools.png")
        if (prefix == "portrait") {
            // Validate conversion admission with a tiny real seekable provider input; do not
            // depend on the emulator having 512 MiB free for the preceding display fixture.
            val share = File(context.cacheDir, "shared-logs").apply { mkdirs() }
            val tiny = File.createTempFile("stage5-replace-", ".img", share)
            try {
                AndroidSparseImage.Writer(tiny, 4096, 1L).use { it.fill(0x04030201, 1L); it.finish() }
                val bytes = tiny.readBytes()
                val choice = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", tiny)
                scenario.onActivity { it.sparsePanel.select(choice) }
                ScreenGallery(scenario).cancelReadyConverterReplacement(tiny.name)
                assertArrayEquals("SAF Back never modifies input", bytes, tiny.readBytes())
            } finally { tiny.delete() }
            val dir = File(context.cacheDir, "local-image-fixtures").apply { mkdirs() }
            val superFile = ImageFixtures.superImage(dir)
            val payload = ImageFixtures.payload(dir)
            try {
                val fragment = fixture.copyTo(File(dir, "super.img.0"), overwrite = true)
                scenario.onActivity {
                    it.sparsePanel.changeMode(ImageTool.SUPER)
                    it.sparsePanel.select(android.net.Uri.fromFile(fragment))
                }
                waitUi(scenario) {
                    it.findViewById<TextView>(R.id.sparseInfo).text.toString() == it.getString(R.string.image_super_part)
                }
                scenario.onActivity { assertFalse(it.findViewById<View>(R.id.sparseConvert).isEnabled) }
                val raw = superFile.readBytes()
                val second = File(dir, "super.img.1")
                fun splitPart(file: File, first: Int, end: Int) {
                    AndroidSparseImage.Writer(file, 4096, 16L).use { writer ->
                        writer.skip(first.toLong())
                        writer.raw(raw.copyOfRange(first * 4096, end * 4096))
                        writer.skip(16L - end)
                        writer.finish()
                    }
                }
                splitPart(fragment, 0, 8)
                splitPart(second, 8, 12)
                // A missing tail can still have consecutive file numbers.
                assertTrue(runCatching { SuperParts.scan(fragment) {} }.isFailure)
                splitPart(second, 7, 16)
                assertTrue(runCatching { SuperParts.scan(fragment) {} }.isFailure)
                splitPart(second, 8, 16)
                val provider = "com.android.externalstorage.documents"
                fun doc(id: String) = android.provider.DocumentsContract.buildDocumentUri(provider, id)
                val selected = doc("primary:local-image-fixtures/super.img.0")
                val resolved = primarySuperPart(context.cacheDir, selected, fragment.name, fragment.length())
                assertEquals(fragment.canonicalFile, resolved)
                assertTrue(primarySuperPart(context.cacheDir, selected, fragment.name, 1L) == null)
                assertTrue(primarySuperPart(context.cacheDir, doc("primary:../super.img.0"), fragment.name, null) == null)
                assertTrue(primarySuperPart(context.cacheDir, selected.buildUpon().authority("other").build(), fragment.name, null) == null)
                val set = SuperParts.scan(requireNotNull(resolved)) {}
                assertEquals(2, set.count())
                val decoded = File(dir, "joined.img")
                val cancellation = ImportCancellation()
                set.open(cancellation::check).use { stream ->
                    SparseConversion.run(File(context.applicationInfo.nativeLibraryDir, "libneko_simg2img.so"),
                        stream, decoded, cancellation, {}) { _, _ -> }
                }
                assertArrayEquals(raw, decoded.readBytes())
                scenario.onActivity { it.sparsePanel.select(android.net.Uri.fromFile(fragment)) }
                waitUi(scenario) {
                    it.findViewById<View>(R.id.imagePartitions).isShown &&
                        it.findViewById<TextView>(R.id.sparseSource).text.toString() == it.getString(R.string.super_set, 2)
                }
                AndroidUiCapture.save(scenario, "tools-super-parts.png")
                for ((mode, file) in listOf(ImageTool.ENCODE to superFile, ImageTool.SUPER to superFile,
                        ImageTool.PAYLOAD to payload)) {
                    scenario.onActivity {
                        it.sparsePanel.changeMode(mode)
                        it.sparsePanel.select(android.net.Uri.fromFile(file))
                    }
                    waitUi(scenario) {
                        if (mode.extract) it.findViewById<View>(R.id.imagePartitions).isShown
                        else it.findViewById<EditText>(R.id.sparseOutput).text.toString() == "super_sparse.img"
                    }
                    AndroidUiCapture.save(scenario, "tools-" + mode.command + ".png")
                    if (mode.extract) scenario.onActivity { activity ->
                        assertFalse(activity.findViewById<View>(R.id.sparseConvert).isEnabled)
                        assertFalse(activity.findViewById<View>(R.id.imageResultFields).isShown)
                        val parts = activity.findViewById<TextView>(R.id.imagePartitions)
                        assertEquals(activity.getString(R.string.image_pick), parts.text.toString())
                        assertTrue(parts.performClick())
                        val picker = SparsePanel::class.java.getDeclaredField("options").apply {
                            isAccessible = true
                        }.get(activity.sparsePanel) as androidx.appcompat.app.AlertDialog
                        val toggle = picker.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)
                        val applySelection = picker.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                        assertFalse(applySelection.isEnabled)
                        toggle.performClick()
                        assertTrue(applySelection.isEnabled)
                        assertEquals(activity.getString(R.string.image_clear), toggle.text.toString())
                        toggle.performClick()
                        assertFalse(applySelection.isEnabled)
                        toggle.performClick()
                        applySelection.performClick()
                    }
                    if (mode.extract) waitUi(scenario) {
                        it.findViewById<View>(R.id.imageResultFields).isShown &&
                            it.findViewById<TextView>(R.id.imagePartitions).text.toString() ==
                                it.getString(R.string.image_parts, 2, 2)
                    }
                }
            } finally {
                scenario.onActivity { it.sparsePanel.changeMode(ImageTool.DECODE) }
                for (file in listOf("super.img.0", "super.img.1", "joined.img")) File(dir, file).delete()
                superFile.delete()
                payload.delete()
            }
        }
        scenario.onActivity { it.findViewById<View>(R.id.btnFastbootSectionMass).performClick() }
    }

    @Test fun wifiPairsByCodeAndReconnectsOnlyAfterAnExplicitTap() {
        val history = context.getSharedPreferences("wireless_adb", Context.MODE_PRIVATE)
        val old = history.getString("last_service", null)
        val id = "adb-TEST-PHONE-Qx03aB"
        val target = Endpoint(id, "192.0.2.7", 34210, Kind.PAIR)
        val link = target.copy(kind = Kind.CONNECT, port = 40819)
        val other = link.copy(name = "adb-OTHER-PHONE-Qx03aB", host = "192.0.2.8")
        val calls = mutableListOf<Pair<String, Int>>()
        var pairCount = 0
        var refusePort: Int? = null
        var dialTransient = false
        var closed = 0
        lateinit var emit: (List<Endpoint>, Boolean) -> Unit
        lateinit var wifi: androidx.appcompat.app.AlertDialog
        var draft = AdbWifiDialog.Draft()
        fun open(activity: MainActivity) = AdbWifiDialog(
            activity, vm(), activity.lifecycleScope, AdbWifiDialog.Draft(), {}, { draft = it },
            discover = { listener ->
                emit = listener
                listener(emptyList(), false)
                java.io.Closeable { closed++ }
            },
            pairDevice = { host, port, pin ->
                assertEquals(target.host, host)
                assertEquals(target.port, port)
                assertEquals("012345", pin)
                pairCount++
                if (pairCount == 1) throw WifiPairFailure.beforeExchange(java.net.ConnectException())
                AdbWifiEndpointMatch.Paired(id, host, port)
            },
            connectDevice = { host, port, done ->
                calls.add(host to port)
                dialTransient = port == refusePort
                done(!dialTransient)
                null
            },
            wasTransientDial = { dialTransient }
        ).show()
        try {
            history.edit().remove("last_service").commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> wifi = open(activity) }
                scenario.onActivity {
                    val code = wifi.findViewById<EditText>(R.id.wifiPairingCode)!!
                    val submit = wifi.findViewById<View>(R.id.wifiSubmit)!!
                    assertTrue(code.isShown)
                    assertFalse(code.isSaveEnabled)
                    assertFalse(submit.isEnabled)
                    code.setText("012345")
                    assertFalse(submit.isEnabled)
                    emit(listOf(other, target), false)
                    assertFalse(wifi.findViewById<View>(R.id.wifiReconnect)!!.isShown)
                    assertTrue(submit.isEnabled)
                    code.setText("01234")
                    assertFalse(submit.isEnabled)
                    code.setText("012345")
                    submit.performClick()
                    assertEquals("012345", code.text.toString()) // retry window, no second entry
                    assertFalse(code.isEnabled)
                }
                waitUi(scenario) { pairCount == 2 }
                scenario.onActivity {
                    assertEquals("", wifi.findViewById<EditText>(R.id.wifiPairingCode)!!.text.toString())
                    // A stale PAIR or a different device cannot finish this request.
                    emit(listOf(target, other), false)
                    assertTrue(calls.isEmpty())
                    emit(listOf(other, link), false)
                    assertEquals(listOf(link.host to link.port), calls)
                    assertEquals(id, draft.serviceName)
                    assertEquals(id, history.getString("last_service", null))
                }
                waitUi(scenario) { closed == 1 }
                scenario.onActivity { activity ->
                    val stale = emit
                    wifi = open(activity)
                    val moved = link.copy(host = "192.0.2.9", port = 45010)
                    emit(listOf(other, moved), false)
                    stale(listOf(other), false)
                    assertEquals(1, calls.size)
                    assertFalse(wifi.findViewById<View>(R.id.wifiPairingCode)!!.isShown)
                    val reconnect = wifi.findViewById<TextView>(R.id.wifiReconnect)!!
                    assertEquals(activity.getString(R.string.adb_wifi_reconnect), reconnect.text.toString())
                    refusePort = moved.port
                    reconnect.performClick()
                    assertEquals(listOf(link.host to link.port, moved.host to moved.port), calls)
                    val fresh = moved.copy(port = 45011)
                    emit(listOf(other, fresh.copy(host = "192.0.2.99")), false)
                    assertEquals(2, calls.size) // no port-following across devices/addresses
                    emit(listOf(other, fresh), false)
                    assertEquals(listOf(link.host to link.port, moved.host to moved.port, fresh.host to fresh.port), calls)
                    assertEquals(2, pairCount)
                }
                waitUi(scenario) { closed == 2 }
            }
        } finally {
            history.edit().putString("last_service", old).commit()
        }
    }

    /** Release-site images use a single presentation independent of the RU regression matrix. */
    @Test fun englishDarkGallery() {
        previousTheme = AppTheme.selectedMode(context)
        prefs.edit().putString("language_tag", "en").commit()
        instrumentation.runOnMainSync {
            setTestLocale("en")
            AppTheme.setMode(context, AppTheme.MODE_DARK)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun click(id: Int) = scenario.onActivity { it.findViewById<View>(id).performClick() }
            fun save(name: String) {
                waitUi(scenario) {
                    val config = it.resources.configuration
                    config.locales[0].language == "en" &&
                        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES &&
                        it.findViewById<TextView>(R.id.tabHome).text.toString() == "Home"
                }
                AndroidUiCapture.save(scenario, "en-dark-$name.png")
            }
            dismissIme(scenario)
            click(R.id.tabHome)
            save("home")
            click(R.id.tabAdb)
            save("sideload")
            click(R.id.tabUnlock)
            save("unlock")
            click(R.id.tabFastboot)
            click(R.id.btnFastbootSectionQuick)
            save("flash")
            click(R.id.btnFastbootSectionTools)
            val sample = File(context.cacheDir, "gallery").also { it.mkdirs() }.resolve("system.img")
            AndroidSparseImage.Writer(sample, 4096, 131072L).use { writer ->
                writer.fill(0x04030201, 131072L)
                writer.finish()
            }
            scenario.onActivity { it.sparsePanel.select(android.net.Uri.fromFile(sample)) }
            waitUi(scenario) { it.findViewById<View>(R.id.sparseConvert).isEnabled }
            save("tools")
            sample.delete()
            openMass(scenario)
            ScreenGallery(scenario).mapping("en-dark-mass")
            click(R.id.tabHome)
            lateinit var wifi: androidx.appcompat.app.AlertDialog
            scenario.onActivity { activity ->
                wifi = AdbWifiDialog(activity, vm(), activity.lifecycleScope, AdbWifiDialog.Draft(), {}, {}).show()
                wifi.findViewById<View>(R.id.wifiManual)!!.performClick()
                val root = wifi.window!!.decorView as android.view.ViewGroup
                root.descendants.filterIsInstance<android.widget.Button>()
                    .first { it.text == activity.getString(R.string.adb_wifi_use_pairing) }.performClick()
            }
            save("wifi")
            scenario.onActivity { wifi.dismiss() }
            waitUi(scenario) { it.hasWindowFocus() }
            click(R.id.btnTerminalOpen)
            waitUi(scenario) {
                com.google.android.material.bottomsheet.BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel)).state ==
                    com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
            }
            // Exercise the real Back path to cancel pending IME retries. Never publish
            // the emulator's separately themed keyboard or its suggestion strip.
            waitUi(scenario) { activity ->
                ViewCompat.getRootWindowInsets(activity.findViewById<View>(R.id.rootCoordinator))
                    ?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            scenario.onActivity { activity ->
                val field = MainActivity::class.java.getDeclaredField("consoleDockController")
                field.isAccessible = true
                assertTrue((field.get(activity) as ConsoleDockController).handleBack())
            }
            waitUi(scenario) { activity ->
                ViewCompat.getRootWindowInsets(activity.findViewById<View>(R.id.rootCoordinator))
                    ?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
            save("terminal")
        }
    }

    @Test fun allFiveTabsAndFastbootSectionsRenderInRussian() {
        // Cover both palettes across the emulator matrix without duplicating the captures.
        previousTheme = AppTheme.selectedMode(context)
        instrumentation.runOnMainSync {
            AppTheme.setMode(context, if (Build.VERSION.SDK_INT == 26) AppTheme.MODE_DARK else AppTheme.MODE_WHITE)
            OnboardingGate.endSession()
        }
        try {
            ActivityScenario.launch(WelcomeActivity::class.java).use { welcome ->
                AndroidUiCapture.save(welcome, "welcome.png")
            }
        } finally {
            OnboardingGate.complete()
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            if (Build.VERSION.SDK_INT == 26) {
                waitUi(scenario) {
                    it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                }
            }
            capturePages(scenario, "portrait")
            val gallery = ScreenGallery(scenario)
            gallery.navigation()
            var wifiDraft = AdbWifiDialog.Draft()
            lateinit var wifi: androidx.appcompat.app.AlertDialog
            lateinit var files: androidx.appcompat.app.AlertDialog
            scenario.onActivity { activity ->
                wifi = AdbWifiDialog(activity, vm(), activity.lifecycleScope, wifiDraft, {}, { wifiDraft = it }).show()
            }
            AndroidUiCapture.save(scenario, "wifi-discovery.png")
            scenario.onActivity { wifi.findViewById<View>(R.id.wifiManual)!!.performClick() }
            AndroidUiCapture.save(scenario, "wifi-manual.png")
            scenario.onActivity { activity ->
                val root = wifi.window!!.decorView as android.view.ViewGroup
                val host = root.descendants.filterIsInstance<android.widget.EditText>().first { it.isShown }
                host.setText("192.0.2.1:40401")
                assertEquals("40401", wifiDraft.connectionPort)
                root.descendants.filterIsInstance<android.widget.Button>()
                    .first { it.text == activity.getString(R.string.adb_wifi_use_pairing) }.performClick()
                assertTrue(wifi.findViewById<View>(R.id.wifiPairingCode)!!.isShown)
                assertEquals("192.0.2.1", host.text.toString())
                host.setText("192.0.2.1:40502")
                assertEquals("40502", wifiDraft.pairingPort)
                assertEquals("40401", wifiDraft.connectionPort)
                root.descendants.filterIsInstance<android.widget.Button>()
                    .first { it.isShown && it.text == activity.getString(R.string.adb_wifi_use_connection) }.performClick()
                assertEquals("192.0.2.1", host.text.toString())
                root.descendants.filterIsInstance<android.widget.Button>()
                    .first { it.text == activity.getString(R.string.adb_wifi_use_pairing) }.performClick()
                assertEquals("40502", wifiDraft.pairingPort)
            }
            AndroidUiCapture.save(scenario, "wifi-pair.png")
            scenario.onActivity { activity ->
                wifi.dismiss()
                files = AdbDeviceFilesDialog(activity, "/sdcard/Download", list = {
                    listOf(AdbDeviceDirectory.Entry("Documents", true),
                        AdbDeviceDirectory.Entry("nekoflash-test.bin", false),
                        AdbDeviceDirectory.Entry("backup.zip", false))
                }, pull = { error("Unexpected download") }, send = { error("Unexpected upload") }).show()
            }
            AndroidUiCapture.save(scenario, "device-files.png")
            scenario.onActivity {
                val rows = files.findViewById<android.widget.ListView>(R.id.deviceEntries)!!
                assertEquals(3, rows.adapter.count)
                fullyVisible(files.findViewById<View>(R.id.transferAction)!!)
                assertTrue(rows.height >= rows.getChildAt(0).height)
                rows.performItemClick(rows.getChildAt(1), 1, rows.adapter.getItemId(1))
            }
            AndroidUiCapture.save(scenario, "device-download.png")
            scenario.onActivity {
                assertFalse(files.findViewById<View>(R.id.transferAction)!!.isShown)
                fullyVisible(files.findViewById<View>(R.id.transferDownload)!!)
                files.findViewById<View>(R.id.transferAlternative)!!.performClick()
                files.findViewById<View>(R.id.transferAlternative)!!.performClick()
            }
            AndroidUiCapture.save(scenario, "device-folder-confirm.png")
            scenario.onActivity { files.dismiss() }
            for (available in listOf(true, false)) {
                scenario.onActivity { activity ->
                    files = AdbDeviceFilesDialog(activity, "/sdcard/Download", list = {
                        if (available) emptyList() else null
                    }, pull = { error("Unexpected download") }, send = { error("Unexpected upload") }).show()
                }
                AndroidUiCapture.save(scenario, if (available) "device-empty.png" else "device-unavailable.png")
                scenario.onActivity {
                    assertEquals(available, files.findViewById<View>(R.id.transferAction)!!.isEnabled)
                    assertEquals(available, files.findViewById<View>(R.id.transferAction)!!.isShown)
                    assertEquals(!available, files.findViewById<View>(R.id.transferAlternative)!!.isShown)
                    assertFalse(files.findViewById<View>(R.id.transferDestination)!!.isShown)
                    files.dismiss()
                }
            }
            gallery.settingsAndRecents()
        }
    }

    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().use { reader -> reader.readText().trim() }
    }

    @Test fun largeFontAndLandscapeKeepNavigationAndMassActionVisible() {
        val oldScale = shell("settings get system font_scale").toFloatOrNull() ?: 1f
        try {
            shell("settings put system font_scale 1.3")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitUi(scenario) { it.resources.configuration.fontScale >= 1.29f }
                capturePages(scenario, "large")
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                waitUi(scenario) { it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
                capturePages(scenario, "landscape-large")
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                waitUi(scenario) { it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT }
            }
        } finally { shell("settings put system font_scale $oldScale") }
    }
}
