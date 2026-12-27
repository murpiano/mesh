package com.mesh.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Button
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.mesh.R

/**
 * One device's page (raw/design/2.jpg): header ("Mesh" + device name + settings), a back arrow
 * under "Mesh" with the connection-status word centered under the device name, and the
 * chat/explorer section tabs with their own content below. Opened by tapping a paired row on
 * [DevicesFragment] (see [MainActivity.openDevicePage]); the back arrow (or the system Back
 * button, see MainActivity.onBackPressedDispatcher) returns to it. Only one device page is ever
 * open at a time — this is plain navigation, not browser-style tabs.
 */
class DeviceFragment : Fragment(R.layout.fragment_device) {
    companion object {
        private const val ARG_PEER_UUID = "peerUuid"
        private const val ARG_PEER_NAME = "peerName"

        fun newInstance(peerUuid: String, peerName: String, googleRoute: String? = null,
            systemRoute: String? = null): DeviceFragment = DeviceFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_PEER_UUID, peerUuid)
                putString(ARG_PEER_NAME, peerName)
                putString("googleRoute", googleRoute)
                putString("systemRoute", systemRoute)
            }
        }
    }

    val peerUuid: String get() = requireArguments().getString(ARG_PEER_UUID)!!
    fun recreatedForUi(): DeviceFragment = DeviceFragment().apply {
        arguments = Bundle(requireArguments()).apply {
            putString("selectedSection", currentSection?.name)
        }
    }
    private val peerName: String get() = requireArguments().getString(ARG_PEER_NAME)!!
    private val isMesh: Boolean get() = !peerUuid.startsWith("google-cast:") &&
        !peerUuid.startsWith("system-cast:") && !peerUuid.startsWith("lan:")
    private val isPaired: Boolean get() = mainActivity.displayDeviceRows.any { it.uuid == peerUuid && it.isPaired }

    private var statusStripe: View? = null
    private var statusLabel: TextView? = null
    private var chatTab: View? = null
    private var explorerTab: View? = null
    private var castTab: View? = null
    private var remoteTab: View? = null
    private var chatLabel: TextView? = null
    private var explorerLabel: TextView? = null
    private var castLabel: TextView? = null
    private var remoteLabel: TextView? = null
    private var pendingSection: Section? = null
    private var currentSection: Section? = null

    private val mainActivity: MainActivity get() = requireActivity() as MainActivity

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<TextView>(R.id.deviceNameText).text = peerName
        view.findViewById<View>(R.id.meshTitle).setOnClickListener { mainActivity.openDevicesPage() }
        view.findViewById<View>(R.id.settingsButton).setOnClickListener { mainActivity.openSettingsPage() }

        statusStripe = view.findViewById(R.id.connectionStatusStripe)
        statusLabel = view.findViewById(R.id.connectionStatusLabel)
        chatTab = view.findViewById(R.id.chatSectionTab)
        explorerTab = view.findViewById(R.id.explorerSectionTab)
        chatLabel = view.findViewById(R.id.chatSectionLabel)
        explorerLabel = view.findViewById(R.id.explorerSectionLabel)
        castTab = view.findViewById(R.id.castSectionTab)
        castLabel = view.findViewById(R.id.castSectionLabel)
        if (mainActivity.isTelevision) {
            view.findViewById<View>(R.id.meshTitle).isFocusable = true
            chatTab?.isFocusable = true
            explorerTab?.isFocusable = true
            castTab?.isFocusable = true
            explorerTab?.nextFocusRightId = R.id.castSectionTab
            castTab?.nextFocusLeftId = R.id.explorerSectionTab
        }
        chatTab?.alpha = if (isPaired) 1f else 0.4f
        explorerTab?.alpha = if (isPaired) 1f else 0.4f
        remoteTab = null
        remoteLabel = null

        chatTab?.setOnClickListener { selectSection(Section.CHAT) }
        explorerTab?.setOnClickListener { selectSection(Section.EXPLORER) }
        castTab?.setOnClickListener { selectSection(Section.CAST) }
        remoteTab?.setOnClickListener { selectSection(Section.REMOTE) }
        val restored = requireArguments().getString("selectedSection")?.let { runCatching { Section.valueOf(it) }.getOrNull() }
        selectSection(currentSection ?: restored ?: if (isPaired) Section.CHAT else Section.CAST)
        refreshConnectionState()
        refreshCastSection()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        statusStripe = null
        statusLabel = null
        chatTab = null
        explorerTab = null
        chatLabel = null
        explorerLabel = null
        castTab = null
        castLabel = null
        remoteTab = null
        remoteLabel = null
    }

    override fun onResume() {
        super.onResume()
        val section = pendingSection
        pendingSection = null
        if (section != null) selectSection(section)
        refreshConnectionState()
    }

    private enum class Section { CHAT, EXPLORER, CAST, REMOTE }

    private fun selectSection(section: Section) {
        if (section != Section.CAST && !isPaired) {
            if (isMesh) Toast.makeText(requireContext(), "Connect with Mesh", Toast.LENGTH_SHORT).show()
            return
        }
        // Connection/cast callbacks also arrive while another app is being shared. Defer
        // navigation until the fragment is mutable again instead of losing saved state.
        if (!isAdded || childFragmentManager.isStateSaved) {
            pendingSection = section
            return
        }
        val fragment = when (section) {
            Section.CHAT -> ChatFragment.newInstance(peerUuid)
            Section.EXPLORER -> ExplorerFragment.newInstance(peerUuid)
            Section.CAST -> CastControlsFragment.newInstance(peerUuid, peerName,
                requireArguments().getString("googleRoute"), requireArguments().getString("systemRoute"))
            Section.REMOTE -> RemoteControlFragment.newInstance(peerUuid)
        }
        childFragmentManager.beginTransaction().replace(R.id.deviceChildContainer, fragment).commit()
        currentSection = section

        // isActivated, not a background colour: tab_selector carries both the open tab's colour
        // and the ripple, and a colour set here would hide them.
        chatTab?.isActivated = section == Section.CHAT
        explorerTab?.isActivated = section == Section.EXPLORER
        castTab?.isActivated = section == Section.CAST
        remoteTab?.isActivated = section == Section.REMOTE
        chatLabel?.setTextColor(sectionColor(section == Section.CHAT))
        explorerLabel?.setTextColor(sectionColor(section == Section.EXPLORER))
        castLabel?.setTextColor(sectionColor(section == Section.CAST))
        remoteLabel?.setTextColor(sectionColor(section == Section.REMOTE))
    }

    private fun sectionColor(active: Boolean) =
        requireContext().getColor(if (active) R.color.text_primary else R.color.text_secondary)

    /** The chat section's own fragment, if it's the one currently showing — used by
     * [MainActivity.notifyChatChanged] to live-refresh whichever chat is on screen. */
    /** The cast section's own fragment, if it is the one currently showing. */
    private fun castChild(): CastControlsFragment? =
        childFragmentManager.findFragmentById(R.id.deviceChildContainer) as? CastControlsFragment

    fun refreshLocalFolderName() {
        (childFragmentManager.findFragmentById(R.id.deviceChildContainer) as? ExplorerFragment)
            ?.onDeviceNameChanged()
    }

    /**
     * Shows or hides the cast tab and redraws its controls. The tab is there only while this
     * device is connected and announced that it understands casting — an older build would
     * close the connection on the cast messages. A cast that is running keeps the tab even if
     * the row's state lags behind.
     */
    fun refreshCastSection() {
        castTab?.visibility = View.VISIBLE
        castChild()?.render()
    }

    fun receivingChild(): CastControlsFragment? = castChild()

    fun showCastSection() = selectSection(Section.CAST)

    fun chatChild(): ChatFragment? = childFragmentManager.findFragmentById(R.id.deviceChildContainer) as? ChatFragment
    fun explorerChild(): ExplorerFragment? = childFragmentManager.findFragmentById(R.id.deviceChildContainer) as? ExplorerFragment

    /** Updates the status stripe color and, if the chat section is showing, its Send-enabled
     * state. Called whenever connection state could have changed (mirrors the Windows design's
     * RefreshTabConnectionState, see MainActivity.rebuildDeviceRows). */
    fun refreshConnectionState() {
        val status = if (isMesh) mainActivity.connectionStatusFor(peerUuid)
            else MainActivity.ConnectionStatus.AVAILABLE
        val color = requireContext().getColor(status.colorRes)
        statusStripe?.setBackgroundColor(if (status == MainActivity.ConnectionStatus.CONNECTED)
            color else android.graphics.Color.TRANSPARENT)
        statusLabel?.text = status.label
        statusLabel?.setTextColor(color)
        chatChild()?.refreshConnectionState()
        refreshCastSection()
        val remoteAvailable = mainActivity.peerSupportsRemoteControl(peerUuid) && mainActivity.isActivePeer(peerUuid)
        remoteTab?.visibility = if (remoteAvailable) View.VISIBLE else View.GONE
        if (!remoteAvailable && remoteTab?.isActivated == true)
            selectSection(Section.CHAT)
    }
}
