package ru.forum.adbfastboottool

import android.content.Context
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.ProgressBar
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.forum.adbfastboottool.AdbWifiDiscovery.Endpoint
import ru.forum.adbfastboottool.AdbWifiEndpointMatch.Paired

/** Short discovery-first Wireless ADB panel. The proven transport and pairing client are reused. */
internal class AdbWifiDialog(
    private val context: AppCompatActivity,
    private val viewModel: DeviceViewModel,
    private val scope: CoroutineScope,
    private val draft: Draft,
    private val openFiles: () -> Unit,
    private val updateDraft: (Draft) -> Unit,
    private val discover: ((List<Endpoint>, Boolean) -> Unit) -> Closeable = { publish ->
        AdbWifiDiscovery(context, publish).also { it.start() }
    },
    private val pairDevice: suspend (String, Int, String) -> Paired = viewModel::pairWirelessAdb,
    private val connectDevice: (String, Int, (Boolean) -> Unit) -> Int? = { host, port, result ->
        viewModel.connectWirelessAdb(host, port, result)
    },
    private val wasTransientDial: () -> Boolean = { viewModel.wirelessDialTransient }
) {
    data class Draft(
        val address: String = "",
        val connectionPort: String = "",
        val pairingPort: String = "",
        val serviceName: String? = null,
        val manual: Boolean = false,
        val manualPair: Boolean = false
    ) {
        fun toBundle() = Bundle().apply {
            putString("address", address)
            putString("connect_port", connectionPort)
            putString("pairing_port", pairingPort)
            putString("service_name", serviceName)
            putBoolean("manual", manual)
            putBoolean("manual_pair", manualPair)
        }

        companion object {
            fun fromBundle(bundle: Bundle?) = Draft(
                address = bundle?.getString("address").orEmpty(),
                connectionPort = bundle?.getString("connect_port").orEmpty(),
                pairingPort = bundle?.getString("pairing_port").orEmpty(),
                serviceName = bundle?.getString("service_name"),
                manual = bundle?.getBoolean("manual") == true,
                manualPair = bundle?.getBoolean("manual_pair") == true
            )
        }
    }

    private val ui = ConnectionUi(context)
    private fun dp(n: Int) = ui.dp(n)

    private fun field(parent: LinearLayout, label: Int, type: Int): TextInputLayout {
        val box = TextInputLayout(context).apply {
            hint = context.getString(label)
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            val radius = dp(12).toFloat()
            setBoxCornerRadii(radius, radius, radius, radius)
            setPadding(0, dp(4), 0, dp(4))
        }
        val field = TextInputEditText(box.context).apply {
            setSingleLine()
            inputType = type
        }
        box.addView(field)
        parent.addView(box)
        return box
    }

    fun show(): AlertDialog {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(18), dp(8), dp(18), dp(14))
        }
        val dialog = ui.dialog().setView(ScrollView(context).apply { addView(root) }).create()
        root.addView(ui.header(R.string.adb_wifi_title, R.drawable.ic_wifi) { dialog.dismiss() })

        val wireless = viewModel.adbProtocol?.takeIf { it.isWireless && it.isConnected }
        if (wireless != null) {
            root.addView(ui.label(R.string.adb_wifi_active).apply {
                setTextColor(context.getColor(R.color.log_success))
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_status_check_green, 0, 0, 0)
                compoundDrawablePadding = dp(8)
            })
            if (wireless.peerMode != AdbProtocol.PeerMode.SIDELOAD) {
                root.addView(ui.action(R.string.adb_device_files, true, R.drawable.ic_device_folder) {
                    dialog.dismiss()
                    openFiles()
                })
            }
            val status = ui.label(R.string.adb_wifi_active).apply {
                setTextColor(context.getColor(R.color.log_error))
                isVisible = false
            }
            root.addView(ui.menuAction(R.string.adb_wifi_disconnect) {
                val error = viewModel.disconnectWirelessAdb(wireless)
                if (error == null) dialog.dismiss() else {
                    status.setText(error)
                    status.isVisible = true
                }
            })
            root.addView(status)
            val stateObserver = Observer<DeviceViewModel.ConnectionState> {
                if (!wireless.isConnected) dialog.dismiss()
            }
            dialog.setOnDismissListener { viewModel.connectionState.removeObserver(stateObserver) }
            dialog.show()
            viewModel.connectionState.observe(context, stateObserver)
            return dialog
        }

        val automatic = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val heading = ui.label(R.string.adb_wifi_discovery_searching).apply {
            textSize = 16f
            setTextColor(context.getColor(R.color.text_primary))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, 0, 0, 0)
        }
        val progress = ProgressBar(context, null, android.R.attr.progressBarStyleSmall)
        automatic.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(context.getColor(R.color.bg_elevated))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            addView(progress, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) })
            addView(heading)
        })
        val guide = ui.label(R.string.adb_wifi_discovery_guide).apply {
            setPadding(0, dp(12), 0, dp(8))
        }
        automatic.addView(guide)
        root.addView(automatic)
        val advanced = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isVisible = draft.manual
        }
        root.addView(advanced)
        val hostBox = field(advanced, R.string.adb_wifi_host,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val host = (hostBox.editText as TextInputEditText).apply { setText(draft.address) }
        val connectPortBox = field(advanced, R.string.adb_wifi_connection_port,
            InputType.TYPE_CLASS_NUMBER)
        val connectPort = (connectPortBox.editText as TextInputEditText).apply { setText(draft.connectionPort) }
        val pairPortBox = field(advanced, R.string.adb_wifi_pairing_port,
            InputType.TYPE_CLASS_NUMBER)
        val pairPort = (pairPortBox.editText as TextInputEditText).apply { setText(draft.pairingPort) }
        val codeBox = field(root, R.string.adb_wifi_pairing_code,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        val code = (codeBox.editText as TextInputEditText).apply {
            id = R.id.wifiPairingCode
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            textSize = 22f
            letterSpacing = 0.18f
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            filters = arrayOf(InputFilter.LengthFilter(6))
            gravity = Gravity.CENTER
        }
        val status = ui.label(R.string.adb_wifi_discovery_searching).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            isVisible = false
        }
        root.addView(status)
        val action = ui.action(R.string.adb_wifi_pair_and_connect, true) { }.apply { id = R.id.wifiSubmit }
        val reconnect = ui.menuAction(R.string.adb_wifi_use_connection) { }.apply { id = R.id.wifiReconnect }
        val retry = ui.menuAction(R.string.adb_wifi_retry_search) { }.apply { id = R.id.wifiRetry }
        val manualMode = ui.menuAction(R.string.adb_wifi_pair) { }
        val mode = ui.menuAction(R.string.adb_wifi_manual_expand) { }.apply { id = R.id.wifiManual }
        root.addView(action)
        root.addView(reconnect)
        root.addView(retry)
        root.addView(manualMode)
        root.addView(mode)

        var manualPair = draft.manual && draft.manualPair

        // Save a pasted port with the field it belongs to, even if Android recreates the dialog.
        fun currentDraft(): Draft {
            val value = host.text.toString()
            val endpoint = AdbWifiAddress.parse(value)
            val port = endpoint?.port?.toString()
            return draft.copy(
                manual = advanced.isVisible,
                manualPair = manualPair,
                address = if (endpoint?.port != null) endpoint.host else value,
                connectionPort = if (!manualPair && port != null) port else connectPort.text.toString(),
                pairingPort = if (manualPair && port != null) port else pairPort.text.toString()
            )
        }

        // Wait for the complete address. Splitting on the first digit breaks manual typing.
        fun separatePort() {
            val endpoint = AdbWifiAddress.parse(host.text.toString()) ?: return
            val port = endpoint.port ?: return
            val field = if (manualPair) pairPort else connectPort
            field.setText(port.toString())
            field.error = null
            host.setText(endpoint.host)
        }
        host.setOnFocusChangeListener { _, focused -> if (!focused) separatePort() }
        for (f in listOf(host, connectPort, pairPort)) {
            f.doAfterTextChanged { updateDraft(currentDraft()) }
        }

        // Creation of the first Wi-Fi host identity can be slow. Start while the user is
        // choosing the target; pair() shares single-flight initialization and reports failures.
        val prepareJob = scope.launch {
            try {
                viewModel.prepareWirelessPairing()
            } catch (_: WifiPairFailure) {
                // A user-initiated attempt reports a typed local-key failure; no PIN in logs.
            }
        }
        var pairingJob: Job? = null
        var searchTimer: Job? = null
        var discovery: Closeable? = null
        var generation = 0
        var candidates: List<Endpoint> = emptyList()
        var paired: Paired? = null
        var codeTarget: Endpoint? = null
        var waitingForConnection = false
        var pairedTimeout = false
        var retryConnectFrom: Endpoint? = null
        var connectRetryTimer: Job? = null
        var pinExpiry: Job? = null
        var retainedManualTarget: Pair<String, Int>? = null
        var connecting = false
        var pairing = false
        var endpointChooser: AlertDialog? = null
        var discoveryFailed = false
        var timedOut = false
        val preferences = context.getSharedPreferences("wireless_adb", Context.MODE_PRIVATE)
        var previous = preferences.getString("last_service", null) ?: draft.serviceName

        fun remember(service: String) {
            if (service.isBlank() || service == "manual") return
            previous = service
            preferences.edit { putString("last_service", service) }
        }

        fun showStatus(resource: Int, pending: Boolean = false) {
            status.setTextColor(context.getColor(if (pending) R.color.text_secondary else R.color.log_error))
            status.setText(resource)
            status.isVisible = true
        }

        fun pairingTargets() = AdbWifiEndpointMatch.codeTargets(candidates, paired)
        fun connections() = candidates.filter { it.kind == AdbWifiDiscovery.Kind.CONNECT }
        fun familiar() = previous?.let { name ->
            connections().singleOrNull { it.name.equals(name, ignoreCase = true) }
        }

        fun render() {
            val manual = advanced.isVisible
            val canPair = pairingTargets().isNotEmpty()
            val known = familiar() != null
            val hasConnections = connections().isNotEmpty()
            val busy = pairing || connecting
            val waiting = waitingForConnection && !busy
            val resume = !canPair && (known || pairedTimeout) && code.text.isNullOrEmpty()
            val searching = !canPair && !known && !discoveryFailed && !timedOut && !resume
            automatic.isVisible = !manual
            guide.isVisible = !manual && !busy && !waiting && !canPair && !known && !resume
            progress.isVisible = busy || waiting || searching
            heading.setText(when {
                pairing -> R.string.adb_wifi_pairing
                connecting -> R.string.adb_wifi_connecting
                waiting -> R.string.adb_wifi_discovery_wait_connect
                canPair -> R.string.adb_wifi_code_ready
                known -> R.string.adb_wifi_previous_found
                pairedTimeout -> R.string.adb_wifi_paired_timeout
                discoveryFailed -> R.string.adb_wifi_discovery_unavailable
                timedOut -> R.string.adb_wifi_not_found
                else -> R.string.adb_wifi_discovery_searching
            })
            // Keep the field stable while DNS-SD resolves, even if CONNECT arrives before PAIR.
            codeBox.isVisible = if (manual) manualPair else !waiting && !connecting && !resume
            code.isEnabled = !busy && !waiting
            connectPortBox.isVisible = !manualPair
            pairPortBox.isVisible = manualPair
            action.isVisible = manual || (!waiting && !connecting && !resume)
            action.setText(when {
                !manual -> R.string.adb_wifi_pair_and_connect
                manualPair -> R.string.adb_wifi_pair
                else -> R.string.adb_wifi_connect
            })
            action.isEnabled = !busy && !waiting && when {
                manual && !manualPair -> true
                else -> (manual || canPair) && AdbWifiEndpointMatch.validCode(code.text.toString())
            }
            reconnect.isVisible = !manual && !waiting && !busy && hasConnections &&
                !canPair && code.text.isNullOrEmpty() && (!pairedTimeout || known)
            reconnect.setText(if (known) R.string.adb_wifi_reconnect else R.string.adb_wifi_use_connection)
            retry.isVisible = !manual && !busy && !waiting && (discoveryFailed || timedOut) && !canPair && !known
            manualMode.isVisible = manual
            manualMode.setText(if (manualPair) R.string.adb_wifi_use_connection else R.string.adb_wifi_use_pairing)
            mode.setText(if (manual) R.string.adb_wifi_use_discovery else R.string.adb_wifi_manual_expand)
            mode.isEnabled = !busy
            manualMode.isEnabled = !busy
            for (index in 0 until advanced.childCount) advanced.getChildAt(index).isEnabled = !busy
        }

        fun startTimer() {
            searchTimer?.cancel()
            timedOut = false
            searchTimer = scope.launch {
                delay(12_000)
                if (!dialog.isShowing || discovery == null) return@launch
                timedOut = true
                if (waitingForConnection) {
                    waitingForConnection = false
                    pairedTimeout = true
                    if (advanced.isVisible) {
                        manualPair = false
                        updateDraft(currentDraft())
                        showStatus(R.string.adb_wifi_manual_paired)
                    }
                }
                render()
            }
        }

        fun connect(endpoint: Endpoint, allowRetry: Boolean = true) {
            if (connecting || pairing || !dialog.isShowing) return
            retryConnectFrom = null
            connectRetryTimer?.cancel()
            waitingForConnection = false
            pairedTimeout = false
            connecting = true
            code.text?.clear()
            render()
            if (advanced.isVisible) showStatus(R.string.adb_wifi_connecting, true)
            else status.isVisible = false
            val error = connectDevice(endpoint.host, endpoint.port) result@{ success ->
                if (success) remember(endpoint.name)
                if (!dialog.isShowing) return@result
                connecting = false
                if (success) {
                    updateDraft(Draft(endpoint.host, endpoint.port.toString(), pairPort.text.toString(),
                        endpoint.name.takeUnless { it == "manual" }))
                    dialog.dismiss()
                } else {
                    // A stale advertised port refused the TCP dial. Only continue an already
                    // requested trusted connection, once, on a fresh matching record.
                    val trusted = previous?.equals(endpoint.name, true) == true ||
                        paired?.connection(listOf(endpoint)) != null
                    if (allowRetry && trusted && wasTransientDial() && !advanced.isVisible &&
                        context.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        val replacement = AdbWifiEndpointMatch.replacement(endpoint, candidates)
                        if (replacement != null) {
                            connect(replacement, false)
                            return@result
                        }
                        retryConnectFrom = endpoint
                        connectRetryTimer = scope.launch {
                            delay(3_000L)
                            retryConnectFrom = null
                        }
                    }
                    render()
                    showStatus(when {
                        viewModel.wirelessKeyRejected -> R.string.adb_wifi_certificate
                        paired?.connection(listOf(endpoint)) != null -> R.string.adb_wifi_paired_offline
                        else -> R.string.adb_wifi_connect_failed
                    })
                }
            }
            if (error != null) {
                connecting = false
                render()
                showStatus(error)
            }
        }

        fun connectIfPaired() {
            if (!waitingForConnection || !dialog.isShowing ||
                !context.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            paired?.connection(candidates)?.let { connect(it) }
        }

        fun pair(targetHost: String, port: Int, advertised: Endpoint? = null) {
            if (connecting || pairing || waitingForConnection || !dialog.isShowing) return
            val pin = code.text.toString()
            if (!AdbWifiEndpointMatch.validCode(pin)) {
                code.error = context.getString(R.string.adb_wifi_code_error)
                code.requestFocus()
                return
            }
            pairedTimeout = false
            pairing = true
            val epoch = generation
            // A PIN belongs only to its original pairing window; never silently retarget.
            fun stillValid() = epoch == generation && dialog.isShowing &&
                (advertised == null || advertised in candidates) &&
                code.text.toString() == pin
            render()
            if (advanced.isVisible) showStatus(R.string.adb_wifi_pairing, true)
            else status.isVisible = false
            pairingJob = scope.launch {
                try {
                    val result = pairWithBoundedRetry(::stillValid, { delay(450L) }) { retryHost ->
                        pairDevice(retryHost ?: targetHost, port, pin)
                    }
                    if (generation != epoch || !dialog.isShowing) return@launch
                    code.text?.clear()
                    paired = result
                    val guid = result.guid
                    remember(if (guid.startsWith("adb-", true)) guid else "adb-$guid")
                    waitingForConnection = true
                    if (advanced.isVisible) showStatus(R.string.adb_wifi_paired, true)
                    startTimer()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    if (generation != epoch || !dialog.isShowing) return@launch
                    val kind = (e as? WifiPairFailure)?.kind ?: WifiPairFailure.Kind.PROTOCOL
                    // Retain a PIN only for a safe retry on the *same* visible window.
                    if (kind !in setOf(WifiPairFailure.Kind.DIAL_TRANSIENT, WifiPairFailure.Kind.RESOLVE) || !stillValid()) {
                        code.text?.clear()
                    }
                    if (!code.text.isNullOrEmpty()) {
                        if (advertised == null) retainedManualTarget = targetHost to port
                        pinExpiry?.cancel()
                        pinExpiry = scope.launch {
                            delay(45_000L)
                            if (!pairing && code.text.toString() == pin) code.text?.clear()
                        }
                    }
                    showStatus(when (kind) {
                        WifiPairFailure.Kind.AUTH -> R.string.adb_wifi_new_code
                        WifiPairFailure.Kind.TARGET_CHANGED -> R.string.adb_wifi_endpoint_gone
                        WifiPairFailure.Kind.KEY -> R.string.adb_wifi_local_key_error
                        WifiPairFailure.Kind.TLS -> R.string.adb_wifi_pair_tls_error
                        WifiPairFailure.Kind.RESOLVE, WifiPairFailure.Kind.DIAL_TRANSIENT -> R.string.adb_wifi_pair_dial_error
                        WifiPairFailure.Kind.NETWORK -> R.string.adb_wifi_pair_interrupted
                        WifiPairFailure.Kind.PROTOCOL -> R.string.adb_wifi_pair_failed
                    })
                } finally {
                    pairing = false
                    if (dialog.isShowing) render()
                }
                connectIfPaired()
            }
        }

        fun choose(endpoints: List<Endpoint>, onSelected: (Endpoint) -> Unit) {
            if (endpoints.isEmpty()) {
                showStatus(R.string.adb_wifi_endpoint_gone)
                return
            }
            if (endpoints.size == 1) {
                onSelected(endpoints.single())
                return
            }
            endpointChooser = ui.dialog()
                .setItems(endpoints.map { "${it.name} · ${it.host}" }.toTypedArray()) { _, index ->
                    val endpoint = endpoints[index]
                    if (endpoint in candidates) onSelected(endpoint)
                    else showStatus(R.string.adb_wifi_endpoint_gone)
                }
                .setNegativeButton(R.string.close_upper, null)
                .showPanel(context.getString(R.string.adb_wifi_choose_device), R.drawable.ic_wifi)
        }

        fun startDiscovery() {
            candidates = emptyList()
            discoveryFailed = false
            startTimer()
            val session = ++generation
            discovery = discover publish@{ endpoints, failed ->
                if (session != generation || !dialog.isShowing) return@publish
                candidates = endpoints
                if (!advanced.isVisible && code.text?.isNotEmpty() == true) {
                    // A duplicate announcement briefly hides the old service while it resolves.
                    // Preserve the draft for the same endpoint, never silently retarget it.
                    val live = pairingTargets()
                    val bound = codeTarget
                    if (bound != null && live.isNotEmpty() && bound !in live) {
                        code.text?.clear()
                        showStatus(R.string.adb_wifi_endpoint_gone)
                    } else if (bound == null) codeTarget = live.singleOrNull()
                }
                discoveryFailed = failed
                render()
                if (context.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    retryConnectFrom?.let { AdbWifiEndpointMatch.replacement(it, candidates) }?.let {
                        connect(it, false)
                    }
                }
                connectIfPaired()
            }
        }

        fun changeMode(manual: Boolean, pair: Boolean) {
            retryConnectFrom = null
            connectRetryTimer?.cancel()
            if (advanced.isVisible) separatePort()
            waitingForConnection = false
            pairedTimeout = false
            code.text?.clear()
            code.error = null
            status.isVisible = false
            advanced.isVisible = manual
            manualPair = pair
            updateDraft(currentDraft())
            render()
        }

        action.setOnClickListener {
            if (!action.isEnabled) return@setOnClickListener
            if (advanced.isVisible) {
                separatePort()
                val address = readAddress(host) ?: return@setOnClickListener
                if (manualPair) {
                    pair(address.host, readPort(pairPort) ?: return@setOnClickListener)
                } else {
                    val port = readPort(connectPort) ?: return@setOnClickListener
                    connect(Endpoint("manual", address.host, port, AdbWifiDiscovery.Kind.CONNECT))
                }
            } else {
                val bound = codeTarget
                choose(pairingTargets().filter { bound == null || it == bound }) {
                    codeTarget = it
                    pair(it.host, it.port, it)
                }
            }
        }
        for (f in listOf(host, pairPort)) {
            f.doAfterTextChanged {
                val retained = retainedManualTarget
                if (retained != null && advanced.isVisible && manualPair) {
                    val input = AdbWifiAddress.parse(host.text.toString())
                    val port = input?.port ?: AdbWifiAddress.parsePort(pairPort.text.toString())
                    if (input?.host != retained.first || port != retained.second) code.text?.clear()
                }
            }
        }
        code.doAfterTextChanged { value ->
            retainedManualTarget = null
            pinExpiry?.cancel()
            if (value.isNullOrEmpty()) codeTarget = null
            else if (!advanced.isVisible && codeTarget == null) codeTarget = pairingTargets().singleOrNull()
            if (!pairing && !connecting && !waitingForConnection) status.isVisible = false
            render()
        }
        code.setOnEditorActionListener { _, id, _ ->
            if (id != EditorInfo.IME_ACTION_DONE) false else {
                if (action.isEnabled) action.performClick()
                else if (!AdbWifiEndpointMatch.validCode(code.text.toString())) {
                    code.error = context.getString(R.string.adb_wifi_code_error)
                }
                true
            }
        }
        reconnect.setOnClickListener {
            val known = familiar()
            if (known != null) connect(known) else choose(connections()) { connect(it) }
        }
        retry.setOnClickListener {
            status.isVisible = false
            generation++
            discovery?.close()
            waitingForConnection = pairedTimeout
            pairedTimeout = false
            startDiscovery()
        }
        mode.setOnClickListener { changeMode(!advanced.isVisible, false) }
        manualMode.setOnClickListener { changeMode(true, !manualPair) }

        val observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (dialog.isShowing && discovery == null) startDiscovery()
            }

            override fun onStop(owner: LifecycleOwner) {
                retryConnectFrom = null
                connectRetryTimer?.cancel()
                pinExpiry?.cancel()
                endpointChooser?.dismiss()
                generation++
                searchTimer?.cancel()
                discovery?.close()
                discovery = null
                candidates = emptyList()
                code.text?.clear()
            }
        }
        // An established connection can outlive the Activity that initiated it.
        val connected = Observer<DeviceViewModel.ConnectionState> { state ->
            if (!connecting && state == DeviceViewModel.ConnectionState.ADB &&
                viewModel.adbProtocol?.let { it.isWireless && it.isConnected } == true) {
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener {
            context.lifecycle.removeObserver(observer)
            viewModel.connectionState.removeObserver(connected)
            endpointChooser?.dismiss()
            generation++
            searchTimer?.cancel()
            pairingJob?.cancel()
            prepareJob.cancel()
            connectRetryTimer?.cancel()
            pinExpiry?.cancel()
            code.text?.clear()
            discovery?.close()
        }
        render()
        dialog.show()
        dialog.enableEditorIme()
        context.lifecycle.addObserver(observer)
        viewModel.connectionState.observe(context, connected)
        return dialog
    }

    private fun readAddress(field: TextInputEditText): AdbWifiAddress? {
        val address = AdbWifiAddress.parse(field.text.toString())
        if (address != null) return address
        field.error = context.getString(R.string.adb_wifi_host_error)
        field.requestFocus()
        return null
    }

    private fun readPort(field: TextInputEditText): Int? {
        val port = AdbWifiAddress.parsePort(field.text.toString())
        if (port != null) return port
        field.error = context.getString(R.string.adb_wifi_port_error)
        field.requestFocus()
        return null
    }
}
