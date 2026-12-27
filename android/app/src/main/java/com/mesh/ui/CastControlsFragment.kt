package com.mesh.ui

import android.os.Bundle
import android.view.View
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.graphics.BitmapFactory
import android.widget.Button
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.widget.Spinner
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.view.Gravity
import android.view.ViewGroup
import android.content.Intent
import android.content.ActivityNotFoundException
import android.provider.Settings
import androidx.fragment.app.Fragment
import com.mesh.R
import com.mesh.core.CastMonitor
import com.mesh.core.CastPlacement
import com.mesh.core.CastPlacementMode
import com.mesh.core.CastSettings
import com.mesh.core.CastQualityTier
import com.mesh.core.CastWindowSize

/**
 * The cast section of a device's page: one button that starts or stops casting this phone's
 * screen to that device, and, while a cast runs, the three settings either device can change —
 * quality, sound, and where the other device shows the picture.
 *
 * Every control writes the whole settings record through [MainActivity.updateCastSettings],
 * which sends it to the other device. A record arriving from there lands here through
 * [render] instead, so an incoming change is never echoed back.
 */
class CastControlsFragment : Fragment(R.layout.fragment_cast_controls), SurfaceHolder.Callback {
    companion object {
        private const val ARG_PEER_UUID = "peerUuid"
        private const val MESH_SCREEN = 0
        private const val GOOGLE_SCREEN = 1
        private const val GOOGLE_MEDIA = 2
        private const val WIRELESS_DISPLAY = 3

        fun newInstance(peerUuid: String, peerName: String, googleRoute: String? = null,
            systemRoute: String? = null): CastControlsFragment = CastControlsFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_PEER_UUID, peerUuid)
                putString("peerName", peerName)
                putString("googleRoute", googleRoute)
                putString("systemRoute", systemRoute)
            }
        }
    }

    private val peerUuid: String get() = requireArguments().getString(ARG_PEER_UUID)!!
    private val mainActivity: MainActivity get() = requireActivity() as MainActivity

    private var stateText: TextView? = null
    private var actionArea: FrameLayout? = null
    private var meshHint: TextView? = null
    private var toggleButton: Button? = null
    private var settingsGroup: LinearLayout? = null
    private var qualityLabel: TextView? = null
    private var qualitySelect: Spinner? = null
    private var googleRotate: TextView? = null
    private var audioSwitch: Switch? = null
    private var audioUnavailableTap: View? = null
    private var placementScroll: View? = null
    private var placementGroup: LinearLayout? = null
    private var monitorRow: LinearLayout? = null
    private var monitorSelect: Spinner? = null
    private var technology: Spinner? = null
    private var technologyRow: View? = null
    private var directionSelect: Spinner? = null
    private var receivePlayer: FrameLayout? = null
    private var receiveFrame: LinearLayout? = null
    private var receiveBezel: FrameLayout? = null
    private var receiveStand: View? = null
    private var receiveFoot: View? = null
    private var receiveVideo: SurfaceView? = null
    private var receiveJpeg: ImageView? = null
    private var receiveStatus: TextView? = null
    private var receiveControls: LinearLayout? = null
    private var receiveQuality: Spinner? = null
    private var receiveSound: ImageButton? = null
    private var receiveTurns = 0
    private val hideReceiveControls = Runnable { receiveControls?.visibility = View.GONE }
    private var receiveWidth = 0
    private var receiveHeight = 0
    private var systemRoutes: SystemVideoRoutes? = null
    private var chosenTechnology = 0
    private var googleScreenAudio = true
    private fun googleScreenRoute(): SystemVideoRoute? {
        if (arguments?.getString("googleRoute") == null) return null
        val routes = systemRoutes?.list().orEmpty()
        val id = arguments?.getString("systemRoute")
        val name = arguments?.getString("peerName")
        return routes.firstOrNull { it.id == id } ?:
            routes.filter { it.name.equals(name, ignoreCase = true) }.singleOrNull()
    }
    private val castNames: List<String> get() = listOf(
        getString(R.string.cast_tech_mesh), getString(R.string.cast_tech_google_screen),
        getString(R.string.cast_tech_google_media), getString(R.string.cast_tech_wireless))
    private fun available(index: Int): Boolean = when (index) {
        MESH_SCREEN -> mainActivity.isReceivingMinimized(peerUuid) ||
            (mainActivity.peerSupportsCast(peerUuid) && mainActivity.isActivePeer(peerUuid))
        GOOGLE_SCREEN -> !mainActivity.isTelevision && arguments?.getString("googleRoute") != null
        GOOGLE_MEDIA -> !mainActivity.isTelevision && arguments?.getString("googleRoute") != null
        WIRELESS_DISPLAY -> !mainActivity.isTelevision &&
            arguments?.getString("systemRoute") != null && arguments?.getString("googleRoute") == null
        else -> false
    }

    // Set while a record from the other device is being rendered, so the listeners below do not
    // mistake it for the user moving a control and send it straight back.
    private var rendering = false
    private var settingsEditable = false

    private fun setSettingsEditable(enabled: Boolean) {
        settingsEditable = enabled
        val group = settingsGroup ?: return
        qualityLabel?.visibility = View.VISIBLE
        qualitySelect?.visibility = View.VISIBLE
        placementScroll?.visibility = View.VISIBLE
        audioUnavailableTap?.visibility = View.GONE
        audioSwitch?.alpha = 1f
        fun apply(view: View) {
            view.isEnabled = enabled
            if (view is ViewGroup) for (index in 0 until view.childCount) apply(view.getChildAt(index))
        }
        apply(group)
        group.alpha = if (enabled) 1f else 0.35f
    }

    private fun showGoogleScreenControls() {
        setSettingsEditable(false)
        settingsGroup?.alpha = 1f
        settingsGroup?.isEnabled = true
        googleRotate?.visibility = View.VISIBLE
        qualityLabel?.visibility = View.GONE
        qualitySelect?.apply {
            visibility = View.VISIBLE
            isEnabled = true
            alpha = 1f
        }
        googleRotate?.isEnabled = true
        googleRotate?.alpha = 1f
        rendering = true
        qualitySelect?.setSelection(CastQualityTier.index(mainActivity.googleScreenQuality))
        rendering = false
        placementScroll?.visibility = View.GONE
        monitorRow?.visibility = View.GONE
        val active = mainActivity.outgoingCast()?.kind == "google_stream"
        val supported = if (active) mainActivity.googleScreenAudioAvailable
            else android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
        rendering = true
        audioSwitch?.isChecked = if (active) mainActivity.googleScreenAudioEnabled
            else googleScreenAudio && supported
        rendering = false
        audioSwitch?.isEnabled = supported
        audioSwitch?.alpha = if (supported) 1f else 0.35f
        audioUnavailableTap?.apply {
            visibility = if (supported) View.GONE else View.VISIBLE
            isEnabled = true
            contentDescription = getString(R.string.cast_audio_unavailable)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        stateText = view.findViewById(R.id.castStateText)
        actionArea = view.findViewById(R.id.castActionArea)
        meshHint = view.findViewById(R.id.castMeshHint)
        toggleButton = view.findViewById(R.id.castToggleButton)
        receiveFrame = view.findViewById(R.id.castReceiveFrame)
        receiveBezel = view.findViewById(R.id.castReceiveBezel)
        receiveStand = view.findViewById(R.id.castReceiveStand)
        receiveFoot = view.findViewById(R.id.castReceiveFoot)
        receivePlayer = view.findViewById(R.id.castReceivePlayer)
        receiveVideo = view.findViewById<SurfaceView>(R.id.castReceiveVideo).also {
            it.holder.addCallback(this)
        }
        receiveJpeg = view.findViewById(R.id.castReceiveJpeg)
        receiveStatus = view.findViewById(R.id.castReceiveStatus)
        receiveControls = view.findViewById(R.id.castReceiveControls)
        receiveQuality = view.findViewById<Spinner>(R.id.castReceiveQuality).also { spinner ->
            spinner.adapter = ArrayAdapter(requireContext(), R.layout.cast_spinner_item,
                CastQualityTier.labels).also { it.setDropDownViewResource(R.layout.cast_spinner_item) }
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, selected: View?, index: Int, id: Long) {
                    if (!rendering && mainActivity.isReceiving(peerUuid))
                        current().takeIf { it.quality != CastQualityTier.values[index] }
                            ?.let { send(it.copy(quality = CastQualityTier.values[index])) }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        receiveSound = view.findViewById<ImageButton>(R.id.castReceiveSound).also { button ->
            button.setOnClickListener { send(current().let { it.copy(audio = !it.audio) }) }
        }
        view.findViewById<TextView>(R.id.castReceiveRotate).setOnClickListener {
            receiveTurns = (receiveTurns + 1) % 4
            val angle = receiveTurns * 90f
            receiveVideo?.rotation = angle
            receiveJpeg?.rotation = angle
            fitReceiveVideo()
        }
        view.findViewById<View>(R.id.castReceiveTouchLayer).setOnClickListener {
            if (receiveControls?.visibility == View.VISIBLE) {
                receiveControls?.visibility = View.GONE
                receiveControls?.removeCallbacks(hideReceiveControls)
            } else showReceiveControls()
        }
        receivePlayer?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitReceiveVideo() }
        view.findViewById<Button>(R.id.castReceiveExpand).setOnClickListener { mainActivity.resumeReceiving() }
        if (!mainActivity.isTelevision) {
            systemRoutes = SystemVideoRoutes(requireContext()) { view.post { render() } }.also {
                it.start(activeScan = true)
            }
        }
        googleScreenAudio = requireContext().getSharedPreferences("mesh_settings", 0)
            .getBoolean("google_screen_audio", true)
        settingsGroup = view.findViewById(R.id.castSettingsGroup)
        qualityLabel = view.findViewById(R.id.castQualityLabel)
        qualitySelect = view.findViewById(R.id.castQualitySelect)
        googleRotate = view.findViewById<TextView>(R.id.castGoogleRotate).also { rotate ->
            rotate.setOnClickListener { mainActivity.rotateGoogleScreen() }
        }
        audioSwitch = view.findViewById(R.id.castAudioSwitch)
        audioUnavailableTap = view.findViewById<View>(R.id.castAudioUnavailableTap).also {
            it.setOnClickListener {
                Toast.makeText(requireContext(), R.string.cast_audio_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
        placementScroll = view.findViewById(R.id.castPlacementScroll)
        placementGroup = view.findViewById(R.id.castPlacementGroup)
        monitorRow = view.findViewById(R.id.castMonitorRow)
        monitorSelect = view.findViewById(R.id.castMonitorSelect)
        directionSelect = view.findViewById<Spinner>(R.id.castDirection).also { spinner ->
            spinner.adapter = ArrayAdapter(requireContext(), R.layout.cast_spinner_item,
                arrayOf("Off", "Receive", "Send")).also {
                it.setDropDownViewResource(R.layout.cast_spinner_item)
            }
            spinner.setSelection(mainActivity.castDirection(peerUuid))
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, selected: View?, index: Int, id: Long) {
                    if (!rendering && index != mainActivity.castDirection(peerUuid)) {
                        mainActivity.setCastDirection(peerUuid, index)
                        if (index != 2) { chosenTechnology = MESH_SCREEN; technology?.setSelection(MESH_SCREEN) }
                    }
                    render()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        technology = view.findViewById<Spinner>(R.id.castTechnology).also { spinner ->
            spinner.adapter = object : ArrayAdapter<String>(requireContext(), R.layout.cast_spinner_item, castNames) {
                override fun isEnabled(position: Int) = available(position)
                private fun item(position: Int, old: View?): View =
                    (old as? TextView ?: TextView(context)).apply {
                        text = castNames[position]
                        textSize = 15f
                        gravity = Gravity.CENTER
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        contentDescription = text
                        minHeight = (52 * resources.displayMetrics.density).toInt()
                        setTextColor(context.getColor(if (available(position)) R.color.text_primary else R.color.text_disabled))
                        setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    }
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = item(position, convertView)
                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View = item(position, convertView)
            }
            chosenTechnology = castNames.indices.firstOrNull(::available) ?: MESH_SCREEN
            spinner.setSelection(chosenTechnology)
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, selected: View?, index: Int, id: Long) {
                    chosenTechnology = index; render()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        technologyRow = view.findViewById(R.id.castTechnologyRow)
        technologyRow?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            fitSelector(technologyRow, technology, castNames)
        }
        view.post {
            val labels = listOf(R.id.castDirectionLabel, R.id.castTechnologyLabel,
                R.id.castQualityLabel, R.id.castMonitorLabel).map { view.findViewById<TextView>(it) }
            val density = resources.displayMetrics.density
            val content = (view as ViewGroup).getChildAt(0)
            val contentWidth = content.width - content.paddingLeft - content.paddingRight
            val longest = labels.maxOf { it.paint.measureText(it.text.toString()).toInt() }
            val width = longest.coerceAtMost(contentWidth - (10 * density).toInt() -
                (88 * density).toInt()).coerceAtLeast(0)
            labels.forEach { label ->
                label.layoutParams = label.layoutParams.apply { this.width = width }
            }
            val needed = width + (10 * density).toInt() + (90 * density).toInt() +
                (audioSwitch?.width ?: 0)
            if (needed > contentWidth) audioSwitch?.apply {
                text = ""
                contentDescription = "Sound"
            }
            fitSelector(technologyRow, technology, castNames)
        }
        monitorRow?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            fitSelector(monitorRow, monitorSelect, current().monitors.map { it.name })
        }

        toggleButton?.setOnClickListener {
            if (mainActivity.outgoingCast() != null) {
                mainActivity.stopOutgoingCast()
                render()
                return@setOnClickListener
            }
            if (chosenTechnology == MESH_SCREEN && mainActivity.isReceivingMinimized(peerUuid)) {
                mainActivity.resumeReceiving()
                return@setOnClickListener
            }
            when (chosenTechnology) {
                MESH_SCREEN -> if (mainActivity.isCasting(peerUuid)) mainActivity.stopCast() else mainActivity.startCast(peerUuid)
                GOOGLE_MEDIA -> arguments?.getString("googleRoute")?.let { mainActivity.googleCast?.open(it) }
                GOOGLE_SCREEN -> arguments?.getString("googleRoute")?.let {
                    mainActivity.startGoogleScreenCast(peerUuid, it)
                    render()
                }
                WIRELESS_DISPLAY -> try {
                    mainActivity.beginSystemCast(peerUuid)
                    startActivity(Intent(Settings.ACTION_CAST_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    mainActivity.cancelSystemCastLaunch()
                    stateText?.setText(R.string.system_cast_unavailable)
                } catch (_: SecurityException) {
                    mainActivity.cancelSystemCastLaunch()
                    stateText?.setText(R.string.system_cast_unavailable)
                }
            }
        }

        qualityLabel?.text = "Picture:"
        qualitySelect?.adapter = ArrayAdapter(requireContext(), R.layout.cast_spinner_item,
            CastQualityTier.labels).also { it.setDropDownViewResource(R.layout.cast_spinner_item) }
        qualitySelect?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, selected: View?, index: Int, id: Long) {
                if (rendering) return
                if (chosenTechnology == GOOGLE_SCREEN && mainActivity.outgoingCast()?.let {
                        it.kind == "google_stream" && it.target != peerUuid
                    } != true) mainActivity.setGoogleScreenQuality(CastQualityTier.values[index])
                else if (settingsEditable) current().takeIf { it.quality != CastQualityTier.values[index] }
                    ?.let { send(it.copy(quality = CastQualityTier.values[index])) }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        audioSwitch?.setOnCheckedChangeListener { _: CompoundButton, checked: Boolean ->
            if (rendering) return@setOnCheckedChangeListener
            if (chosenTechnology == GOOGLE_SCREEN) {
                googleScreenAudio = checked
                if (mainActivity.outgoingCast()?.kind == "google_stream")
                    mainActivity.setGoogleScreenAudio(checked)
                else requireContext().getSharedPreferences("mesh_settings", 0).edit()
                    .putBoolean("google_screen_audio", checked).apply()
            } else if (settingsEditable) send(current().copy(audio = checked))
        }

        render()
    }

    override fun onDestroyView() {
        receiveControls?.removeCallbacks(hideReceiveControls)
        receiveVideo?.holder?.removeCallback(this)
        mainActivity.bindInlineReceiver(peerUuid, null)
        systemRoutes?.stop()
        systemRoutes = null
        super.onDestroyView()
        stateText = null
        actionArea = null
        meshHint = null
        toggleButton = null
        settingsGroup = null
        qualityLabel = null
        qualitySelect = null
        googleRotate = null
        audioSwitch = null
        audioUnavailableTap = null
        placementScroll = null
        placementGroup = null
        monitorRow = null
        monitorSelect = null
        directionSelect = null
        technology = null
        technologyRow = null
        receivePlayer = null
        receiveFrame = null
        receiveBezel = null
        receiveStand = null
        receiveFoot = null
        receiveVideo = null
        receiveJpeg = null
        receiveStatus = null
        receiveControls = null
        receiveQuality = null
        receiveSound = null
    }

    override fun onResume() {
        super.onResume()
        mainActivity.setReceiveTabVisible(peerUuid, true)
        render()
    }

    override fun onPause() {
        mainActivity.setReceiveTabVisible(peerUuid, false)
        super.onPause()
    }

    /** Redraws every control from the settings record both devices last agreed on. Called when
     * a cast starts or stops and whenever a change arrives from the other device. */
    fun render() {
        if (stateText == null) return
        val active = mainActivity.outgoingCast()
        val mode = mainActivity.castDirection(peerUuid)
        rendering = true
        directionSelect?.setSelection(mode)
        rendering = false
        val row = mainActivity.deviceRows.firstOrNull { it.uuid == peerUuid }
        val targetName = row?.name ?: arguments?.getString("peerName").orEmpty()
        val setupHint = if (available(MESH_SCREEN)) null else when (row?.meshCastSetup) {
            DeviceRow.MeshCastSetup.PAIR -> getString(R.string.cast_mesh_pair_hint, targetName)
            DeviceRow.MeshCastSetup.CONNECT -> getString(R.string.cast_mesh_connect_hint, targetName)
            DeviceRow.MeshCastSetup.OFFLINE -> getString(R.string.cast_mesh_offline_hint, targetName)
            null -> null
        }
        technology?.isEnabled = mode == 2 && active == null
        technology?.alpha = if (technology?.isEnabled == true) 1f else 0.35f
        val peerBusy = mode == 2 && mainActivity.isPeerSharing(peerUuid)
        technologyRow?.visibility = if (mode == 2 && !peerBusy) View.VISIBLE else View.GONE
        val inlineReceiving = mode == 1 && mainActivity.isReceiving(peerUuid)
        receiveFrame?.visibility = if (inlineReceiving) View.VISIBLE else View.GONE
        if (inlineReceiving) {
            val density = resources.displayMetrics.density
            val phone = row?.isPhone == true
            val television = row?.isTelevision == true
            receiveBezel?.apply {
                setBackgroundResource(when {
                    phone -> R.drawable.cast_phone_bezel
                    television -> R.drawable.cast_tv_bezel
                    else -> R.drawable.cast_monitor_bezel
                })
                val rim = ((if (phone) 11 else if (television) 9 else 6) * density).toInt()
                setPadding(rim, rim, rim, rim)
                layoutParams = layoutParams.apply {
                    width = if (phone) (210 * density).toInt() else ViewGroup.LayoutParams.MATCH_PARENT
                }
            }
            receiveStand?.visibility = if (phone) View.GONE else View.VISIBLE
            receiveStand?.apply {
                if (television) setBackgroundResource(R.drawable.cast_tv_legs)
                else setBackgroundColor(android.graphics.Color.rgb(5, 5, 6))
                layoutParams = layoutParams.apply {
                    width = if (television) ViewGroup.LayoutParams.MATCH_PARENT else (16 * density).toInt()
                    height = ((if (television) 30 else 23) * density).toInt()
                }
            }
            receiveFoot?.visibility = if (phone || television) View.GONE else View.VISIBLE
            receivePlayer?.apply {
                setBackgroundResource(if (phone) R.drawable.cast_phone_screen else R.drawable.cast_monitor_bezel)
                clipToOutline = phone
            }
            receiveFoot?.layoutParams = receiveFoot?.layoutParams?.apply {
                width = (90 * density).toInt()
            }
        }
        actionArea?.visibility = View.VISIBLE
        stateText?.visibility = if (inlineReceiving) View.GONE else View.VISIBLE
        if (peerBusy) {
            meshHint?.visibility = View.GONE
            settingsGroup?.visibility = View.GONE
            stateText?.text = getString(R.string.cast_peer_busy_sharing, targetName)
            toggleButton?.visibility = View.GONE
            return
        }
        if (mode != 2) {
            meshHint?.visibility = View.GONE
            settingsGroup?.visibility = View.GONE
            if (mode == 1) {
                renderSettings(current())
            }
            stateText?.text = when {
                mode == 0 -> "Casting is off for this device."
                mainActivity.isReceiving(peerUuid) -> "Receiving from $targetName."
                else -> "Ready to receive from $targetName."
            }
            toggleButton?.visibility = View.GONE
            toggleButton?.setText(R.string.continue_watching)
            return
        }
        settingsGroup?.visibility = View.VISIBLE
        setSettingsEditable(chosenTechnology == MESH_SCREEN)
        googleRotate?.visibility = View.GONE
        renderSettings(current())
        if (active != null) {
            val activeIndex = castNames.indexOf(active.technology)
            if (activeIndex >= 0 && active.target == peerUuid && chosenTechnology != activeIndex) {
                chosenTechnology = activeIndex
                technology?.setSelection(activeIndex)
            }
        }
        technology?.adapter?.let { (it as? android.widget.BaseAdapter)?.notifyDataSetChanged() }
        meshHint?.text = setupHint
        meshHint?.visibility = if (active == null && setupHint != null && chosenTechnology != MESH_SCREEN)
            View.VISIBLE else View.GONE
        if (active != null) {
            stateText?.text = if (active.kind == "google_stream" && !mainActivity.googleScreenStreamReady)
                getString(R.string.cast_connecting_google_screen)
            else if (active.kind == "mesh" && !mainActivity.meshMediaConnected)
                getString(R.string.cast_waiting_for_receiver)
            else if (active.kind == "mesh" && active.target == peerUuid &&
                mainActivity.castCapturePaused) getString(R.string.cast_selected_app_paused)
            else getString(R.string.cast_active_on_device,
                if (active.target == peerUuid) arguments?.getString("peerName") else active.target,
                active.technology)
            toggleButton?.visibility = View.VISIBLE
            toggleButton?.setText(if (active.kind == "system") R.string.cast_stop_in_android else R.string.stop_casting)
            val settings = if (active.kind == "mesh" && active.target == peerUuid) current() else null
            settingsGroup?.visibility = View.VISIBLE
            setSettingsEditable(settings != null && mode == 2)
            if (settings != null) renderSettings(settings)
            if (active.kind == "google_stream" && active.target == peerUuid &&
                mainActivity.googleScreenStreamReady) showGoogleScreenControls()
            else if (active.kind != "mesh") settingsGroup?.visibility = View.GONE
            return
        }
        if (!available(chosenTechnology)) {
            stateText?.text = if (chosenTechnology == MESH_SCREEN && setupHint != null)
                setupHint
            else if (castNames.indices.none(::available))
                getString(R.string.cast_no_routes, arguments?.getString("peerName"))
            else getString(R.string.cast_route_not_detected,
                castNames[chosenTechnology], arguments?.getString("peerName"))
            toggleButton?.visibility = View.GONE
            setSettingsEditable(false)
            return
        }
        toggleButton?.visibility = View.VISIBLE
        if (chosenTechnology != MESH_SCREEN) {
            stateText?.text = getString(
                when (chosenTechnology) {
                    GOOGLE_MEDIA -> R.string.cast_media_available
                    GOOGLE_SCREEN -> R.string.cast_screen_direct_available
                    else -> R.string.cast_screen_available
                }, arguments?.getString("peerName"))
            toggleButton?.setText(if (chosenTechnology == GOOGLE_MEDIA) R.string.cast_choose_media
                else if (chosenTechnology == GOOGLE_SCREEN) R.string.cast_this_screen
                else R.string.cast_open_settings)
            setSettingsEditable(false)
            if (chosenTechnology == GOOGLE_SCREEN) showGoogleScreenControls()
            return
        }
        val casting = mainActivity.isCasting(peerUuid)
        val receiving = mainActivity.isReceivingMinimized(peerUuid)
        val settings = current()

        stateText?.text = when {
            receiving -> "${arguments?.getString("peerName")} is casting to this ${if (mainActivity.isTelevision) "TV" else "phone"}."
            !casting -> ""
            else -> "This ${if (mainActivity.isTelevision) "TV's" else "phone's"} screen is on ${mainActivity.peerDisplayName()}." +
                mainActivity.castAudioError.takeIf { it.isNotBlank() }?.let { "\n$it Video continues." }.orEmpty()
        }
        stateText?.visibility = if (!casting && !receiving) View.GONE else View.VISIBLE
        toggleButton?.text = if (receiving) getString(R.string.continue_watching)
            else if (casting) getString(R.string.stop_casting) else getString(R.string.cast_this_screen)
        settingsGroup?.visibility = View.VISIBLE
        renderSettings(settings)
    }

    private fun renderSettings(settings: CastSettings) {
        rendering = true
        qualitySelect?.setSelection(CastQualityTier.index(settings.quality))
        receiveQuality?.setSelection(CastQualityTier.index(settings.quality))
        receiveSound?.apply {
            setImageResource(if (settings.audio) R.drawable.cast_sound_on_icon else R.drawable.cast_sound_off_icon)
            contentDescription = if (settings.audio) "Sound on" else "Sound off"
        }
        audioSwitch?.isChecked = settings.audio
        renderPlacement(settings)
        setSettingsEditable(settingsEditable)
        rendering = false
    }

    private fun showReceiveControls() {
        receiveControls?.visibility = View.VISIBLE
        receiveControls?.removeCallbacks(hideReceiveControls)
        receiveControls?.postDelayed(hideReceiveControls, 3000)
    }

    private fun fitSelector(rowView: View?, selector: Spinner?, labels: List<String>) {
        val row = rowView as? ViewGroup ?: return
        val target = selector ?: return
        if (row.width <= 0 || labels.isEmpty()) return
        val density = resources.displayMetrics.density
        val available = row.width - row.getChildAt(0).width - (10 * density).toInt()
        if (available <= 0) return
        val textSize = android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
        val paint = android.graphics.Paint().apply { this.textSize = textSize }
        val wanted = (labels.maxOf { paint.measureText(it) } + 32 * density).toInt()
        val width = wanted.coerceAtMost(available)
        if (target.layoutParams.width != width) target.layoutParams = target.layoutParams.apply { this.width = width }
    }

    /** Viewing choices belong to the receiving platform, not the sender. */
    private fun renderPlacement(settings: CastSettings) {
        val group = placementGroup ?: return
        group.removeAllViews()
        val monitors = settings.monitors.ifEmpty { listOf(CastMonitor("", "Display 1", 0, 0, true)) }
        val selected = monitors.indexOfFirst { it.id == settings.placement.monitorId }.coerceAtLeast(0)
        val targetPhone = mainActivity.castDirection(peerUuid) == 1 ||
            mainActivity.deviceRows.firstOrNull { it.uuid == peerUuid }?.let { it.isPhone || it.isTelevision } == true
        monitorRow?.visibility = View.GONE
        monitorSelect?.adapter = ArrayAdapter(requireContext(), R.layout.cast_spinner_item,
            monitors.map { it.name }).also { it.setDropDownViewResource(R.layout.cast_spinner_item) }
        monitorSelect?.setSelection(selected)
        fitSelector(monitorRow, monitorSelect, monitors.map { it.name })
        monitorSelect?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, selectedView: View?, index: Int, id: Long) {
                if (!rendering && settingsEditable && current().placement.monitorId != monitors[index].id)
                    send(current().let { it.copy(placement = it.placement.copy(monitorId = monitors[index].id)) })
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        val choices = buildList {
            add(Triple("", "In app", settings.placement.copy(
                mode = CastPlacementMode.WINDOW, x = 0, y = 0,
                width = CastWindowSize.IN_APP, height = CastWindowSize.IN_APP)))
            if (!targetPhone) {
            add(Triple("", getString(R.string.receiver_window), settings.placement.copy(
                mode = CastPlacementMode.WINDOW, x = 0, y = 0, width = 0, height = 0))
            )
            add(Triple("", getString(R.string.receiver_half), settings.placement.copy(
                mode = CastPlacementMode.WINDOW, x = 0, y = 0,
                width = CastWindowSize.HALF, height = CastWindowSize.HALF)))
            add(Triple("", getString(R.string.receiver_quarter), settings.placement.copy(
                mode = CastPlacementMode.WINDOW, x = 0, y = 0,
                width = CastWindowSize.QUARTER, height = CastWindowSize.QUARTER)))
            }
            (if (targetPhone) monitors.take(1) else monitors).forEachIndexed { index, monitor ->
                val number = Regex("DISPLAY(\\d+)$", RegexOption.IGNORE_CASE)
                    .find(monitor.id)?.groupValues?.get(1)?.toIntOrNull() ?: index + 1
                add(Triple(if (!targetPhone && monitors.size > 1) "$number" else "",
                    if (targetPhone || monitors.size == 1) "Full screen" else "${monitor.name}, full screen",
                    settings.placement.copy(mode = CastPlacementMode.FULLSCREEN, monitorId = monitor.id)))
            }
            if (!targetPhone && monitors.size > 1)
                add(Triple("", "All displays on one screen",
                    settings.placement.copy(mode = CastPlacementMode.ALL_MONITORS)))
        }

        val density = resources.displayMetrics.density
        val availableWidth = resources.displayMetrics.widthPixels - (40 * density).toInt()
        val buttonWidth = ((availableWidth / choices.size).coerceAtLeast((40 * density).toInt()))
            .coerceAtMost((48 * density).toInt())
        choices.forEach { (icon, label, placement) ->
            val button = Button(requireContext()).apply {
                text = icon
                textSize = 16f
                minWidth = 0
                minimumWidth = 0
                if (placement.mode == CastPlacementMode.ALL_MONITORS)
                    foreground = requireContext().getDrawable(R.drawable.cast_all_monitors_icon)
                else if (placement.mode == CastPlacementMode.FULLSCREEN)
                    foreground = requireContext().getDrawable(R.drawable.cast_fullscreen_icon)
                else if (placement.width == CastWindowSize.IN_APP)
                    foreground = requireContext().getDrawable(R.drawable.cast_in_app_icon)
                else if (placement.mode == CastPlacementMode.WINDOW && placement.width == CastWindowSize.QUARTER)
                    foreground = requireContext().getDrawable(R.drawable.cast_quarter_icon)
                else if (placement.mode == CastPlacementMode.WINDOW && placement.width == CastWindowSize.HALF)
                    foreground = requireContext().getDrawable(R.drawable.cast_half_icon)
                else foreground = requireContext().getDrawable(R.drawable.cast_window_icon)
                contentDescription = label
                tooltipText = label
                setTextColor(requireContext().getColor(R.color.text_primary))
                isSelected = matches(placement, settings.placement, settings.monitors)
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    requireContext().getColor(if (isSelected) R.color.bg_selected_active else R.color.bg_card))
                setOnClickListener {
                    if (!rendering && settingsEditable) {
                        val live = current()
                        send(live.copy(placement = live.placement.copy(mode = placement.mode,
                            monitorId = placement.monitorId, width = placement.width, height = placement.height)))
                    }
                }
            }
            group.addView(button, LinearLayout.LayoutParams(buttonWidth, (48 * density).toInt()))
        }
    }

    /** A choice is the current one when its mode matches and, for a full-screen choice, its
     * monitor does. */
    private fun matches(choice: CastPlacement, current: CastPlacement, monitors: List<CastMonitor>): Boolean {
        if (choice.mode != current.mode) return false
        if (choice.mode == CastPlacementMode.WINDOW)
            return choice.width == current.width && choice.height == current.height
        if (choice.mode != CastPlacementMode.FULLSCREEN) return true
        if (monitors.none { it.id == current.monitorId }) return monitors.firstOrNull()?.id == choice.monitorId
        return choice.monitorId == current.monitorId
    }

    private fun current(): CastSettings =
        if (mainActivity.castDirection(peerUuid) == 1) mainActivity.incomingCastSettings(peerUuid)
        else if (mainActivity.isCasting(peerUuid)) mainActivity.castSettings ?: mainActivity.castDraft(peerUuid)
        else mainActivity.castDraft(peerUuid)

    private fun send(settings: CastSettings) {
        if (mainActivity.castDirection(peerUuid) == 1) mainActivity.updateIncomingCastSettings(peerUuid, settings)
        else if (mainActivity.isCasting(peerUuid)) mainActivity.updateCastSettings(settings)
        else mainActivity.setCastDraft(peerUuid, settings)
    }

    fun showIncomingState(text: String) {
        receiveStatus?.text = text.takeUnless { it == "Receiving screen" }.orEmpty()
        receiveStatus?.visibility = if (receiveStatus?.text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    fun showIncomingJpeg(bytes: ByteArray) {
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
        receiveVideo?.visibility = View.GONE
        receiveJpeg?.apply {
            visibility = View.VISIBLE
            setImageBitmap(bitmap)
        }
        receiveWidth = bitmap.width
        receiveHeight = bitmap.height
        fitReceiveVideo()
    }

    fun showIncomingSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        receiveJpeg?.visibility = View.GONE
        receiveVideo?.visibility = View.VISIBLE
        receiveWidth = width
        receiveHeight = height
        fitReceiveVideo()
    }

    private fun fitReceiveVideo() {
        val player = receivePlayer ?: return
        val video = receiveVideo ?: return
        if (receiveWidth <= 0 || receiveHeight <= 0 || player.width <= 0) return
        val rotated = receiveTurns % 2 != 0
        val pictureWidth = if (rotated) receiveHeight else receiveWidth
        val pictureHeight = if (rotated) receiveWidth else receiveHeight
        val desiredHeight = (player.width.toFloat() * pictureHeight / pictureWidth).toInt()
            .coerceIn((120 * resources.displayMetrics.density).toInt(),
                (360 * resources.displayMetrics.density).toInt())
        if (player.layoutParams.height != desiredHeight)
            player.layoutParams = player.layoutParams.apply { height = desiredHeight }
        if (player.height <= 0) return
        val scale = minOf(player.width.toFloat() / pictureWidth, player.height.toFloat() / pictureHeight)
        val width = (receiveWidth * scale).toInt().coerceAtLeast(1)
        val height = (receiveHeight * scale).toInt().coerceAtLeast(1)
        if (video.layoutParams.width != width || video.layoutParams.height != height)
            video.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
        receiveJpeg?.apply {
            if (layoutParams.width != width || layoutParams.height != height)
                layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
            scaleType = ImageView.ScaleType.FIT_XY
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        mainActivity.bindInlineReceiver(peerUuid, holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        mainActivity.bindInlineReceiver(peerUuid, null)
    }
}
