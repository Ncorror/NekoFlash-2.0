package ru.forum.adbfastboottool

import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.Gravity
import android.widget.ProgressBar
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Short discovery-first Wireless ADB panel. The proven transport and pairing client are reused. */
internal class AdbWifiDialog(
    private val context: AppCompatActivity,
    private val viewModel: DeviceViewModel,
    private val scope: CoroutineScope,
    private val draft: Draft,
    private val openFiles: () -> Unit,
    private val updateDraft: (Draft) -> Unit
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
            root.addView(ui.action(R.string.adb_wifi_disconnect) {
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
        val action = ui.action(R.string.adb_wifi_connect, true) {}
        val manualMode = ui.action(R.string.adb_wifi_pair) {}
        val mode = ui.action(R.string.adb_wifi_manual_expand) { }.apply { id = R.id.wifiManual }
        root.addView(action)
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

        var pairingJob: Job? = null
        var discovery: AdbWifiDiscovery? = null
        var candidates: List<AdbWifiDiscovery.Endpoint> = emptyList()
        var pairedGuid: String? = null
        var connecting = false
        var pairing = false
        var endpointChooser: AlertDialog? = null

        var discoveryFailed = false

        fun showStatus(resource: Int) {
            val pending = resource == R.string.adb_wifi_pairing || resource == R.string.adb_wifi_connecting ||
                resource == R.string.adb_wifi_paired || resource == R.string.adb_wifi_discovery_wait_connect
            status.setTextColor(context.getColor(if (pending) R.color.text_secondary else R.color.log_error))
            status.setText(resource)
            status.isVisible = true
        }

        fun setBusy(busy: Boolean) {
            action.isEnabled = !busy
            code.isEnabled = !busy
            mode.isEnabled = !busy
            manualMode.isEnabled = !busy
            for (index in 0 until advanced.childCount) advanced.getChildAt(index).isEnabled = !busy
        }

        fun connect(endpoint: AdbWifiDiscovery.Endpoint) {
            if (connecting || pairing) return
            pairedGuid = null
            connecting = true
            setBusy(true)
            showStatus(R.string.adb_wifi_connecting)
            val error = viewModel.connectWirelessAdb(endpoint.host, endpoint.port) { success ->
                if (!dialog.isShowing) return@connectWirelessAdb
                connecting = false
                setBusy(false)
                if (success) {
                    updateDraft(Draft(endpoint.host, endpoint.port.toString(), pairPort.text.toString(),
                        endpoint.name.takeUnless { it == "manual" }))
                    dialog.dismiss()
                } else {
                    showStatus(if (viewModel.wirelessKeyRejected) R.string.adb_wifi_certificate
                        else R.string.adb_wifi_connect_failed)
                }
            }
            if (error != null) {
                connecting = false
                setBusy(false)
                showStatus(error)
            }
        }

        fun connectIfPaired() {
            if (!dialog.isShowing || !context.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            val guid = pairedGuid ?: return
            val endpoint = candidates.firstOrNull {
                it.kind == AdbWifiDiscovery.Kind.CONNECT && AdbWifiEndpointMatch.isPairMate(it.name, guid)
            }
            if (endpoint == null) showStatus(R.string.adb_wifi_discovery_wait_connect)
            else {
                pairedGuid = null
                connect(endpoint)
            }
        }

        fun pair(targetHost: String, port: Int) {
            if (connecting || pairing) return
            val pin = code.text.toString().trim()
            if (pin.length != 6 || pin.any { it !in '0'..'9' }) {
                code.error = context.getString(R.string.adb_wifi_code_error)
                code.requestFocus()
                return
            }
            pairedGuid = null
            pairing = true
            setBusy(true)
            showStatus(R.string.adb_wifi_pairing)
            pairingJob = scope.launch {
                try {
                    pairedGuid = viewModel.pairWirelessAdb(targetHost, port, pin)
                    code.text?.clear()
                    showStatus(R.string.adb_wifi_paired)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    showStatus(R.string.adb_wifi_pair_failed)
                } finally {
                    pairing = false
                    setBusy(false)
                }
                connectIfPaired()
            }
        }

        fun choose(endpoints: List<AdbWifiDiscovery.Endpoint>, onSelected: (AdbWifiDiscovery.Endpoint) -> Unit) {
            if (endpoints.size == 1) {
                onSelected(endpoints.single())
                return
            }
            endpointChooser = ui.dialog()
                .setItems(endpoints.map { "${it.host} · ${it.port}" }.toTypedArray()) { _, index ->
                    // Discovery may update while the choice is on screen.
                    val endpoint = endpoints[index]
                    if (endpoint in candidates) onSelected(endpoint)
                    else showStatus(R.string.adb_wifi_endpoint_gone)
                }
                .setNegativeButton(R.string.close_upper, null)
                .showPanel(context.getString(R.string.adb_wifi_choose_device), R.drawable.ic_wifi)
        }

        fun render(endpoints: List<AdbWifiDiscovery.Endpoint>, failed: Boolean) {
            candidates = endpoints
            val pairingEndpoints = endpoints.filter { it.kind == AdbWifiDiscovery.Kind.PAIR }
            val connectionEndpoints = endpoints.filter { it.kind == AdbWifiDiscovery.Kind.CONNECT }
            val preferred = connectionEndpoints.firstOrNull { it.name == draft.serviceName }
            val canPair = pairingEndpoints.isNotEmpty()
            discoveryFailed = failed
            val manual = advanced.isVisible
            automatic.isVisible = !manual
            guide.isVisible = !canPair && preferred == null && (!failed || connectionEndpoints.isNotEmpty())
            progress.isVisible = !failed && endpoints.isEmpty()
            codeBox.isVisible = if (manual) manualPair else canPair
            connectPortBox.isVisible = !manualPair
            pairPortBox.isVisible = manualPair
            action.isVisible = manual || canPair || connectionEndpoints.isNotEmpty()
            manualMode.isVisible = manual
            manualMode.setText(if (manualPair) R.string.adb_wifi_use_connection else R.string.adb_wifi_use_pairing)
            mode.setText(if (manual) R.string.adb_wifi_use_discovery else R.string.adb_wifi_manual_expand)
            heading.setText(when {
                canPair -> R.string.adb_wifi_code_ready
                preferred != null -> R.string.adb_wifi_previous_found
                connectionEndpoints.isNotEmpty() -> R.string.adb_wifi_discovery_found
                failed -> R.string.adb_wifi_discovery_unavailable
                else -> R.string.adb_wifi_discovery_searching
            })
            action.setText(when {
                manual && manualPair -> R.string.adb_wifi_pair
                !manual && canPair -> R.string.adb_wifi_pair_and_connect
                else -> R.string.adb_wifi_connect
            })
            action.setOnClickListener {
                if (manual) {
                    separatePort()
                    val address = readAddress(host) ?: return@setOnClickListener
                    if (manualPair) {
                        pair(address.host, readPort(pairPort) ?: return@setOnClickListener)
                    } else {
                        val port = readPort(connectPort) ?: return@setOnClickListener
                        connect(AdbWifiDiscovery.Endpoint("manual", address.host, port, AdbWifiDiscovery.Kind.CONNECT))
                    }
                } else if (canPair) choose(pairingEndpoints) { pair(it.host, it.port) }
                else choose(preferred?.let { listOf(it) } ?: connectionEndpoints, ::connect)
            }
            connectIfPaired()
        }

        fun changeMode(manual: Boolean, pair: Boolean) {
            if (advanced.isVisible) separatePort()
            // Manual selection supersedes pending automatic pairing.
            pairedGuid = null
            code.text?.clear()
            code.error = null
            status.isVisible = false
            advanced.isVisible = manual
            manualPair = pair
            updateDraft(currentDraft())
            render(candidates, discoveryFailed)
        }
        mode.setOnClickListener { changeMode(!advanced.isVisible, false) }
        manualMode.setOnClickListener { changeMode(true, !manualPair) }

        val observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (!dialog.isShowing || discovery != null) return
                discovery = AdbWifiDiscovery(context, ::render).also { it.start() }
            }

            override fun onStop(owner: LifecycleOwner) {
                endpointChooser?.dismiss()
                discovery?.close()
                discovery = null
                candidates = emptyList()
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
            pairingJob?.cancel()
            discovery?.close()
        }
        render(emptyList(), false)
        dialog.show()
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
