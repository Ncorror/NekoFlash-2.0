package ru.forum.adbfastboottool

import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
        val serviceName: String? = null
    ) {
        fun toBundle() = Bundle().apply {
            putString("address", address)
            putString("connect_port", connectionPort)
            putString("pairing_port", pairingPort)
        }

        companion object {
            fun fromBundle(bundle: Bundle?) = Draft(
                address = bundle?.getString("address").orEmpty(),
                connectionPort = bundle?.getString("connect_port").orEmpty(),
                pairingPort = bundle?.getString("pairing_port").orEmpty()
            )
        }
    }

    private fun dp(n: Int) = (n * context.resources.displayMetrics.density).toInt()

    private fun info(resource: Int) = TextView(context).apply {
        setText(resource)
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun field(parent: LinearLayout, label: Int, type: Int): TextInputEditText {
        val box = TextInputLayout(context).apply { hint = context.getString(label) }
        val field = TextInputEditText(box.context).apply {
            setSingleLine()
            inputType = type
        }
        box.addView(field)
        parent.addView(box)
        return field
    }

    private fun button(label: Int, action: () -> Unit) =
        MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(label)
            setAllCaps(false)
            setOnClickListener { action() }
        }

    fun show(): AlertDialog {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(20), dp(8), dp(20), dp(12))
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.adb_wifi_title)
            .setView(ScrollView(context).apply { addView(root) })
            .setNegativeButton(R.string.close_upper, null)
            .create()

        val wireless = viewModel.adbProtocol?.takeIf { it.isWireless && it.isConnected }
        if (wireless != null) {
            root.addView(info(R.string.adb_wifi_active))
            if (wireless.peerMode != AdbProtocol.PeerMode.SIDELOAD) {
                root.addView(button(R.string.adb_device_files) {
                    dialog.dismiss()
                    openFiles()
                })
            }
            val status = info(R.string.adb_wifi_active).apply { isVisible = false }
            root.addView(button(R.string.adb_wifi_disconnect) {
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

        val guide = info(R.string.adb_wifi_discovery_guide)
        root.addView(guide)
        val heading = info(R.string.adb_wifi_discovery_searching)
        root.addView(heading)
        val code = field(root, R.string.adb_wifi_pairing_code,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        code.filters = arrayOf(InputFilter.LengthFilter(6))
        val action = MaterialButton(context).apply { setAllCaps(false) }
        root.addView(action)
        val status = info(R.string.adb_wifi_discovery_searching).apply { isVisible = false }
        root.addView(status)

        val advanced = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isVisible = false
        }
        val host = field(advanced, R.string.adb_wifi_host,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply { setText(draft.address) }
        val connectPort = field(advanced, R.string.adb_wifi_connection_port,
            InputType.TYPE_CLASS_NUMBER).apply { setText(draft.connectionPort) }
        val pairPort = field(advanced, R.string.adb_wifi_pairing_port,
            InputType.TYPE_CLASS_NUMBER).apply { setText(draft.pairingPort) }
        for (f in listOf(host, connectPort, pairPort)) {
            f.doAfterTextChanged {
                updateDraft(draft.copy(address = host.text.toString(),
                    connectionPort = connectPort.text.toString(), pairingPort = pairPort.text.toString()))
            }
        }

        var pairingJob: Job? = null
        var discovery: AdbWifiDiscovery? = null
        var candidates: List<AdbWifiDiscovery.Endpoint> = emptyList()
        var pairedGuid: String? = null
        var connecting = false
        var pairing = false
        var endpointChooser: AlertDialog? = null

        fun showStatus(resource: Int) {
            status.setText(resource)
            status.isVisible = true
        }

        fun setBusy(busy: Boolean) {
            action.isEnabled = !busy
            code.isEnabled = !busy
            for (index in 0 until advanced.childCount) advanced.getChildAt(index).isEnabled = !busy
        }

        fun connect(endpoint: AdbWifiDiscovery.Endpoint) {
            if (connecting || pairing) return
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
                    showStatus(R.string.adb_wifi_connect_failed)
                }
            }
            if (error != null) {
                connecting = false
                setBusy(false)
                showStatus(error)
            }
        }

        fun connectIfPaired() {
            if (!context.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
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
            endpointChooser = MaterialAlertDialogBuilder(context)
                .setTitle(R.string.adb_wifi_choose_device)
                .setItems(endpoints.map { "${it.host} · ${it.port}" }.toTypedArray()) { _, index ->
                    // Discovery may update while the choice is on screen.
                    val endpoint = endpoints[index]
                    if (endpoint in candidates) onSelected(endpoint)
                    else showStatus(R.string.adb_wifi_endpoint_gone)
                }
                .setNegativeButton(R.string.close_upper, null)
                .show()
        }

        fun render(endpoints: List<AdbWifiDiscovery.Endpoint>, failed: Boolean) {
            candidates = endpoints
            val pairingEndpoints = endpoints.filter { it.kind == AdbWifiDiscovery.Kind.PAIR }
            val connectionEndpoints = endpoints.filter { it.kind == AdbWifiDiscovery.Kind.CONNECT }
            val preferred = connectionEndpoints.firstOrNull { it.name == draft.serviceName }
            val canPair = pairingEndpoints.isNotEmpty()
            guide.isVisible = endpoints.isEmpty()
            code.isVisible = canPair || advanced.isVisible
            action.isVisible = canPair || connectionEndpoints.isNotEmpty()
            heading.setText(when {
                canPair -> R.string.adb_wifi_code_ready
                preferred != null -> R.string.adb_wifi_previous_found
                connectionEndpoints.isNotEmpty() -> R.string.adb_wifi_discovery_found
                failed -> R.string.adb_wifi_discovery_unavailable
                else -> R.string.adb_wifi_discovery_searching
            })
            action.setText(if (canPair) R.string.adb_wifi_pair_and_connect else R.string.adb_wifi_connect)
            action.setOnClickListener {
                if (canPair) choose(pairingEndpoints) { pair(it.host, it.port) }
                else choose(preferred?.let { listOf(it) } ?: connectionEndpoints, ::connect)
            }
            connectIfPaired()
        }

        root.addView(button(R.string.adb_wifi_manual_expand) {
            advanced.isVisible = !advanced.isVisible
            code.isVisible = advanced.isVisible || candidates.any { it.kind == AdbWifiDiscovery.Kind.PAIR }
        })
        advanced.addView(button(R.string.adb_wifi_pair) {
            val address = readAddress(host) ?: return@button
            val port = readPort(pairPort) ?: return@button
            pair(address.host, port)
        })
        advanced.addView(button(R.string.adb_wifi_connect) {
            val address = readAddress(host) ?: return@button
            val port = address.port ?: readPort(connectPort) ?: return@button
            connect(AdbWifiDiscovery.Endpoint("manual", address.host, port, AdbWifiDiscovery.Kind.CONNECT))
        })
        root.addView(advanced)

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
        dialog.setOnDismissListener {
            context.lifecycle.removeObserver(observer)
            endpointChooser?.dismiss()
            pairingJob?.cancel()
            discovery?.close()
        }
        render(emptyList(), false)
        dialog.show()
        context.lifecycle.addObserver(observer)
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
