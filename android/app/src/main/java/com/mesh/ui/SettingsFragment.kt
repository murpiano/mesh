package com.mesh.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.webkit.WebView
import android.webkit.WebViewClient
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.lifecycle.lifecycleScope
import com.mesh.R
import com.mesh.core.BlockedDevice
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

/**
 * The Settings screen behind the gear (desktop: the SettingsPage in MainWindow.xaml). So far it
 * holds one thing: the blacklist, and a Remove next to each device that lets it back in.
 */
class SettingsFragment : AppCompatDialogFragment(R.layout.fragment_settings) {
    fun draftDeviceName(): String? = view?.findViewById<EditText>(R.id.deviceNameInput)?.text?.toString()
    private var listView: ListView? = null
    private var emptyText: View? = null
    private lateinit var adapter: BlockedRowAdapter

    private val mainActivity: MainActivity get() = requireActivity() as MainActivity

    override fun onStart() {
        super.onStart()
        val width = (resources.displayMetrics.widthPixels - 32 * resources.displayMetrics.density)
            .toInt().coerceAtMost((410 * resources.displayMetrics.density).toInt())
        dialog?.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog?.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val list = view.findViewById<ListView>(R.id.blockedListView)
        listView = list
        emptyText = view.findViewById(R.id.noBlockedDevicesText)

        adapter = BlockedRowAdapter(mainActivity)
        list.adapter = adapter
        view.findViewById<View>(R.id.meshTitle).setOnClickListener { dismiss() }
        view.findViewById<View>(R.id.settingsTitle).setOnClickListener { dismiss() }
        view.findViewById<View>(R.id.closeSettings).setOnClickListener { dismiss() }
        val nameInput = view.findViewById<EditText>(R.id.deviceNameInput)
        val nameFeedback = view.findViewById<TextView>(R.id.deviceNameFeedback)
        val saveName = view.findViewById<Button>(R.id.saveDeviceNameButton)
        nameInput.setText(arguments?.getString("draft_name") ?: mainActivity.deviceName)
        fun updateSaveEnabled(enabled: Boolean) {
            saveName.isEnabled = enabled
            saveName.alpha = if (enabled) 1f else 0.42f
        }
        updateSaveEnabled(nameInput.text.toString().trim() != mainActivity.deviceName)
        nameInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateSaveEnabled(s.toString().trim() != mainActivity.deviceName)
                saveName.setText(R.string.save)
                nameFeedback.visibility = View.GONE
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        saveName.setOnClickListener {
            runCatching { mainActivity.setDeviceName(nameInput.text.toString()) }
                .onSuccess {
                    nameInput.error = null
                    saveName.setText(R.string.saved)
                    updateSaveEnabled(false)
                    nameFeedback.setText(R.string.saved)
                    nameFeedback.visibility = View.VISIBLE
                    nameInput.clearFocus()
                }
                .onFailure {
                    nameInput.error = it.message
                    nameFeedback.text = it.message
                    nameFeedback.visibility = View.VISIBLE
                }
        }
        val preferences = mainActivity.getSharedPreferences("mesh_settings", android.content.Context.MODE_PRIVATE)
        val language = preferences.getString("language", "en") ?: "en"
        val theme = preferences.getString("theme", "dark") ?: "dark"
        val themedConfig = Configuration(resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (theme == "light") Configuration.UI_MODE_NIGHT_NO else Configuration.UI_MODE_NIGHT_YES)
        }
        val themeResources = requireContext().createConfigurationContext(themedConfig)
        fun color(id: Int) = themeResources.getColor(id)
        view.findViewById<Button>(R.id.languageRu).isActivated = language == "ru"
        view.findViewById<Button>(R.id.languageEn).isActivated = language == "en"
        view.findViewById<Button>(R.id.themeDark).isActivated = theme == "dark"
        view.findViewById<Button>(R.id.themeLight).isActivated = theme == "light"
        val choiceColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_activated), intArrayOf()),
            intArrayOf(color(R.color.bg_pressed), color(R.color.bg_card))
        )
        listOf(R.id.languageRu, R.id.languageEn, R.id.themeDark, R.id.themeLight, R.id.closeSettings)
            .forEach { id -> view.findViewById<Button>(id).apply {
                backgroundTintList = choiceColors
                setTextColor(color(R.color.text_primary))
                (this as? MaterialButton)?.apply {
                    strokeColor = ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_activated), intArrayOf()),
                        intArrayOf(color(R.color.status_online), color(R.color.divider))
                    )
                }
            } }
        saveName.backgroundTintList = ColorStateList.valueOf(color(R.color.bg_pressed))
        saveName.setTextColor(color(R.color.text_primary))
        view.findViewById<Button>(R.id.languageRu).setOnClickListener { changeLanguage("ru") }
        view.findViewById<Button>(R.id.languageEn).setOnClickListener { changeLanguage("en") }
        view.findViewById<Button>(R.id.themeDark).setOnClickListener { changeTheme("dark") }
        view.findViewById<Button>(R.id.themeLight).setOnClickListener { changeTheme("light") }
        view.findViewById<WebView>(R.id.authorshipBadge).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.javaScriptEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(webView: WebView?, url: String?): Boolean {
                    if (url?.startsWith("https://") == true) {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        return true
                    }
                    return false
                }
            }
            loadUrl("file:///android_asset/signature-loop.html")
        }

        renderBlockedList()
    }

    private fun changeLanguage(language: String) {
        mainActivity.getSharedPreferences("mesh_settings", android.content.Context.MODE_PRIVATE)
            .edit().putString("language", language).apply()
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language))
    }

    private fun changeTheme(theme: String) {
        mainActivity.getSharedPreferences("mesh_settings", android.content.Context.MODE_PRIVATE)
            .edit().putString("theme", theme).apply()
        AppCompatDelegate.setDefaultNightMode(if (theme == "light")
            AppCompatDelegate.MODE_NIGHT_NO else AppCompatDelegate.MODE_NIGHT_YES)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        listView = null
        emptyText = null
    }

    fun renderBlockedList() {
        val activity = activity as? MainActivity ?: return
        activity.lifecycleScope.launch {
            val blocked = activity.blockedDevices()
            adapter.rows = blocked
            adapter.notifyDataSetChanged()
            emptyText?.visibility = if (blocked.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private class BlockedRowAdapter(private val mainActivity: MainActivity) : BaseAdapter() {
        var rows: List<BlockedDevice> = emptyList()

        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val view = recycled ?: LayoutInflater.from(parent.context)
                .inflate(R.layout.item_blocked_row, parent, false)
            val row = rows[position]
            view.findViewById<TextView>(R.id.blockedNameText).text = row.name
            view.findViewById<Button>(R.id.unblockButton).setOnClickListener {
                mainActivity.unblockDevice(row.uuid)
            }
            return view
        }
    }
}
