package com.mesh.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.mesh.R

/**
 * The Devices tab: unified device list (paired + discovered), mDNS error banner and status
 * line. Mirrors raw/design/1.jpg: a status dot (filled green = online, hollow gray ring =
 * offline), the device's name, and its pairing state in the "Состояние" column. A row is tapped
 * to open that device's page ([MainActivity.openDevicePage], raw/design/2.jpg); long-pressed (or
 * right-clicked) for a dark popup with Connect/Disconnect/Unpair depending on its state — there
 * are no per-row buttons any more. Purely the view layer; the state behind it lives in
 * [MainActivity], so it survives navigating to a device page and back.
 */
class DevicesFragment : Fragment(R.layout.fragment_devices) {
    private var listView: ListView? = null
    private var errorBanner: View? = null
    private var systemVideoRoutes: SystemVideoRoutes? = null
    private lateinit var adapter: DeviceRowAdapter

    private val mainActivity: MainActivity get() = requireActivity() as MainActivity

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val list = view.findViewById<ListView>(R.id.deviceListView)
        listView = list
        errorBanner = view.findViewById(R.id.mdnsErrorBanner)

        adapter = DeviceRowAdapter(mainActivity)
        list.adapter = adapter
        if (mainActivity.isTelevision) list.itemsCanFocus = true
        // ListView owns remote OK events when the row itself has no focus.
        list.setOnItemLongClickListener { _, row, _, _ -> row.performLongClick() }
        list.setOnItemClickListener { _, row, _, _ -> row.performClick() }
        if (!mainActivity.isTelevision) {
            systemVideoRoutes = SystemVideoRoutes(requireContext()) { view.post { renderDeviceList() } }
            systemVideoRoutes?.start()
        }
        view.findViewById<Button>(R.id.refreshButton).setOnClickListener { mainActivity.startDiscovery() }
        view.findViewById<View>(R.id.meshTitle).setOnClickListener { mainActivity.openDevicesPage() }
        view.findViewById<View>(R.id.settingsButton).setOnClickListener { mainActivity.openSettingsPage() }
        view.findViewById<View>(R.id.googleCastRefresh).setOnClickListener { mainActivity.googleCast?.controller?.retry() }
        view.findViewById<View>(R.id.googleCastDiscovery).visibility = View.GONE

        // Size the status column to its own heading, leaving space for long device names.
        val statusHeaderColumn = view.findViewById<TextView>(R.id.statusHeaderColumn)
        val width = statusHeaderColumn.paint.measureText(statusHeaderColumn.text.toString()).toInt() +
            (8 * resources.displayMetrics.density).toInt()
        if (width > 0) {
            statusHeaderColumn.layoutParams = statusHeaderColumn.layoutParams.apply { this.width = width }
            adapter.columnWidthPx = width
        }

        // The State column is as wide as the longest word it can hold, so every row's switch
        // sits exactly under the one above it instead of shifting with the word beside it.
        val sample = LayoutInflater.from(view.context).inflate(R.layout.item_device_row, list, false)
        val stateSample = sample.findViewById<TextView>(R.id.stateText)
        val stateWidth = listOf(R.string.available, R.string.connected, R.string.trusted,
            R.string.connecting, R.string.state).maxOf { stateSample.paint.measureText(getString(it) + "  ▾").toInt() } +
            (4 * resources.displayMetrics.density).toInt()
        if (stateWidth > 0) {
            adapter.stateWidthPx = stateWidth
            val stateHeader = view.findViewById<TextView>(R.id.stateHeaderColumn)
            stateHeader.layoutParams = stateHeader.layoutParams.apply { this.width = stateWidth }
        }

        renderDeviceList()
        renderStatus()
        renderErrorBanner()
    }

    override fun onDestroyView() {
        systemVideoRoutes?.stop()
        systemVideoRoutes = null
        super.onDestroyView()
        // See ChatFragment.onDestroyView — a popup is a separate overlay window and needs an
        // explicit dismiss when this screen's view goes away.
        DarkPopup.dismissCurrent()
        listView = null
        errorBanner = null
    }

    override fun onResume() {
        super.onResume()
        if (::adapter.isInitialized) renderDeviceList()
    }

    fun renderDeviceList() {
        if (!::adapter.isInitialized) return
        val rows = mainActivity.displayDeviceRows.toMutableList()
        for (route in systemVideoRoutes?.list().orEmpty()) {
            val index = rows.indexOfFirst { it.isTelevision && it.name.equals(route.name, ignoreCase = true) }
            if (index >= 0) rows[index] = rows[index].copy(systemCastRouteId = route.id)
            else rows += DeviceRow("system-cast:${route.id}", route.name, true, false,
                false, false, "", 0, isTelevision = true, systemCastRouteId = route.id)
        }
        val updated = rows.filterNot(mainActivity::isBlockedInList).sortedBy { it.name.lowercase() }
        if (adapter.rows == updated) return
        adapter.rows = updated
        adapter.notifyDataSetChanged()
    }

    /** Receiver instructions and its last result; connection state remains in the table. */
    fun renderStatus() {
        view?.findViewById<TextView>(R.id.connectionIssueText)?.apply {
            val issue = mainActivity.statusMessage
            text = issue
            visibility = if (issue == getString(R.string.vpn_blocks_local_network) ||
                issue.startsWith("Connection failed") || issue.startsWith("Pairing failed") ||
                issue.startsWith("Startup failed") || issue.startsWith("Device address unavailable"))
                View.VISIBLE else View.GONE
        }
        view?.findViewById<androidx.mediarouter.app.MediaRouteButton>(R.id.googleCastButton)?.let {
            mainActivity.googleCast?.controller?.bindButton(it)
        }
        view?.findViewById<TextView>(R.id.googleCastStatus)?.text = mainActivity.googleCast?.let {
            it.fileStatus.ifBlank { it.controller.status }
        } ?: ""
        val help = view?.findViewById<TextView>(R.id.receiverHelp) ?: return
        help.text = mainActivity.lastCastResult.ifBlank {
            getString(R.string.cast_routes_help)
        }
        help.visibility = View.GONE
    }

    fun renderErrorBanner() {
        errorBanner?.visibility = if (mainActivity.mdnsErrorVisible) View.VISIBLE else View.GONE
    }

    private class DeviceRowAdapter(private val mainActivity: MainActivity) : BaseAdapter() {
        var rows: List<DeviceRow> = emptyList()
        /** Set once from [DevicesFragment.onViewCreated] to match the "Devices" title's width. */
        var columnWidthPx: Int = 0
        /** Set once from [DevicesFragment.onViewCreated]: the width of the word "Connecting", so
         * the State column never changes width and the switches stay in one line. */
        var stateWidthPx: Int = 0
        /** uuid of the row whose popup is currently open, if any — highlighted green like a
         * connected status dot/stripe until the popup is dismissed. */
        private var selectedUuid: String? = null

        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        private val stableIds = mutableMapOf<String, Long>()
        override fun hasStableIds() = true
        override fun getItemId(position: Int) =
            stableIds.getOrPut(rows[position].uuid) { stableIds.size.toLong() }

        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val view = recycled ?: LayoutInflater.from(mainActivity)
                .inflate(R.layout.item_device_row, parent, false)
            val row = rows[position]

            view.findViewById<TextView>(R.id.nameText).apply {
                text = row.name
                setTextColor(mainActivity.getColor(R.color.text_primary))
            }
            view.findViewById<TextView>(R.id.deviceProtocol).apply {
                alpha = 1f
                val active = mainActivity.outgoingCast()?.takeIf {
                    (it.target == row.uuid || it.target.equals(row.name, ignoreCase = true)) &&
                        (it.kind != "mesh" || mainActivity.meshMediaConnected)
                }
                val sharing = mainActivity.isPeerSharing(row.uuid)
                visibility = if (active == null && !sharing) View.GONE else View.VISIBLE
                text = if (sharing) "Sharing screen (Mesh)"
                    else active?.let { if (it.kind == "mesh") "Receiving screen (Mesh)" else it.technology } ?: ""
                setTextColor(context.getColor(R.color.status_online))
                contentDescription = if (sharing) "Receiving from ${row.name} via Mesh"
                    else active?.let { "Casting to ${row.name} via ${it.technology}" }
            }
            val stateText = view.findViewById<TextView>(R.id.stateText)
            val localizedState = when (row.stateLabel) {
                "Available" -> mainActivity.getString(R.string.available)
                "Connected" -> mainActivity.getString(R.string.connected)
                "Trusted" -> mainActivity.getString(R.string.trusted)
                "Connecting" -> mainActivity.getString(R.string.connecting)
                else -> row.stateLabel
            }
            stateText.text = "$localizedState  ▾"
            stateText.setTextColor(mainActivity.getColor(R.color.text_secondary))
            if (stateWidthPx > 0) {
                stateText.layoutParams = stateText.layoutParams.apply { width = stateWidthPx }
            }
            view.findViewById<View>(R.id.statusDot).setBackgroundResource(
                if (row.isOnline) R.drawable.status_dot_online else R.drawable.status_dot_offline)
            if (columnWidthPx > 0) {
                val column = view.findViewById<FrameLayout>(R.id.statusColumn)
                column.layoutParams = column.layoutParams.apply { width = columnWidthPx }
            }
            stateText.setOnClickListener {
                val inactive = if (row.isPaired) mainActivity.getString(R.string.trusted)
                    else mainActivity.getString(R.string.available)
                val connected = mainActivity.getString(R.string.connected)
                val choices = when {
                    !row.hasMesh -> listOf(localizedState)
                    row.isConnecting || row.isConnectedNow -> listOf(localizedState, inactive)
                    else -> listOf(localizedState, connected)
                }
                DarkPopup.show(stateText, choices, belowAnchor = true) { selected ->
                    if (selected == localizedState) return@show
                    when {
                        row.isConnecting -> mainActivity.cancelPendingConnect()
                        row.isConnectedNow -> mainActivity.disconnectMeshSession()
                        row.isPaired -> mainActivity.connectDevice(row.uuid)
                        else -> mainActivity.pairDevice(row.uuid)
                    }
                }
            }
            stateText.contentDescription = "$localizedState: ${row.name}, ${mainActivity.getString(R.string.select_status)}"
            stateText.isFocusable = mainActivity.isTelevision
            if (mainActivity.isTelevision) {
                stateText.setBackgroundResource(R.drawable.row_selector)
                (view as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
                view.setOnKeyListener { _, key, event ->
                    if (key == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        if (event.action == KeyEvent.ACTION_DOWN) stateText.requestFocus()
                        true
                    } else false
                }
                stateText.setOnKeyListener { _, key, event ->
                    if (key == KeyEvent.KEYCODE_DPAD_LEFT) {
                        if (event.action == KeyEvent.ACTION_DOWN) view.requestFocus()
                        true
                    } else false
                }
            }

            // isActivated, not a background colour: the row's drawable (row_selector) carries
            // both the highlight and the press ripple, and a colour set here would hide them.
            view.isActivated = row.uuid == selectedUuid
            view.isFocusable = true
            view.setOnClickListener {
                mainActivity.openDevicePage(row.uuid, row.name, row.googleCastRouteId, row.systemCastRouteId)
            }

            // Long-press highlights this row and opens its popup, centered on screen (see
            // DarkPopup.show), until it's dismissed.
            val showActions = View.OnLongClickListener { anchor ->
                selectedUuid = row.uuid
                notifyDataSetChanged()
                DarkPopup.show(
                    anchor, actionsFor(row),
                    onDismiss = { selectedUuid = null; notifyDataSetChanged() },
                    focusable = true
                ) { action -> handleAction(action, row) }
                true
            }
            view.setOnLongClickListener(showActions)
            stateText.setOnLongClickListener(showActions)

            return view
        }

        /** Permanent peer actions remain on long press. */
        private fun actionsFor(row: DeviceRow): List<String> =
            if (row.isPaired) listOf("Unpair", "Blacklist") else listOf("Blacklist")

        private fun handleAction(action: String, row: DeviceRow) {
            when (action) {
                "Unpair" -> mainActivity.unpairDevice(row.uuid)
                "Blacklist" -> mainActivity.blacklistDevice(row)
            }
        }
    }
}
