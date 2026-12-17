package com.kaios.runner.ui.settings

import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.kaios.runner.R
import com.kaios.runner.compatibility.CompatibilityProfiles
import com.kaios.runner.compatibility.UserAgentMode
import com.kaios.runner.services.EmulatorClock
import com.kaios.runner.runtime.EmulatorPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val prefs = getSharedPreferences(EmulatorPreferences.NAME, Context.MODE_PRIVATE)
        val emulatorClock = EmulatorClock(this)
        var followDeviceTime = emulatorClock.followsDeviceTime()
        val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { isLenient = false }
        val timeInput = findViewById<EditText>(R.id.emulator_time_input)
        timeInput.setText(timeFormat.format(Date(emulatorClock.now())))
        findViewById<Button>(R.id.reset_time_button).setOnClickListener {
            emulatorClock.reset()
            followDeviceTime = true
            timeInput.setText(timeFormat.format(Date()))
        }
        timeInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) followDeviceTime = false
        }
        // KaiOS 2.x is the out-of-the-box default. "Automatic" remains selectable below
        // for anyone who wants per-app profiles back; it is saved as AUTO_PROFILE.
        val savedId = prefs.getString(EmulatorPreferences.PROFILE, DEFAULT_PROFILE) ?: DEFAULT_PROFILE

        val profileGroup = findViewById<RadioGroup>(R.id.profile_group)

        // "Automatic" leaves each app on the profile chosen for it in the launcher.
        // Picking a specific one here is a deliberate global override — without this
        // option there was no way back to per-app control once anything was saved.
        profileGroup.addView(RadioButton(this).apply {
            id = View.generateViewId()
            text = "Automatic (each app's own profile)"
            tag = AUTO_PROFILE
            isChecked = CompatibilityProfiles.fromId(savedId) == null
        })

        CompatibilityProfiles.all.forEach { profile ->
            profileGroup.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = "${profile.name}: ${profile.screenWidth}x${profile.screenHeight}"
                tag = profile.id
                isChecked = profile.id == savedId
            })
        }

        // Browser identity. KaiOS is the default: sites serve the lightweight build they
        // send feature phones, which renders fast and smooth on this engine. Modern is there
        // for the few sites that now gate sign-in on a current engine.
        val agentGroup = findViewById<RadioGroup>(R.id.user_agent_group)
        val savedAgent = UserAgentMode.fromId(
            prefs.getString(EmulatorPreferences.USER_AGENT, UserAgentMode.KAIOS.id)
        )
        UserAgentMode.entries.forEach { mode ->
            agentGroup.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = mode.label
                tag = mode.id
                isChecked = mode == savedAgent
            })
        }

        val statusBarCheck = findViewById<CheckBox>(R.id.show_status_bar_checkbox).apply {
            isChecked = prefs.getBoolean(EmulatorPreferences.SHOW_STATUS_BAR, true)
        }
        val keypadCheck = findViewById<CheckBox>(R.id.show_keypad_checkbox).apply {
            isChecked = prefs.getBoolean(EmulatorPreferences.SHOW_KEYPAD, false)
        }
        val backgroundMediaCheck = findViewById<CheckBox>(R.id.background_media_checkbox).apply {
            isChecked = prefs.getBoolean(EmulatorPreferences.KEEP_PLAYING_IN_BACKGROUND, true)
        }

        findViewById<Button>(R.id.save_button).setOnClickListener {
            val emulatorTime = runCatching { timeFormat.parse(timeInput.text.toString().trim()) }
                .getOrNull()
            if (emulatorTime == null) {
                timeInput.error = "Use YYYY-MM-DD HH:MM"
                return@setOnClickListener
            }
            if (followDeviceTime) emulatorClock.reset() else emulatorClock.setTime(emulatorTime.time)
            val selectedId = profileGroup.checkedRadioButtonId
            val radio = findViewById<RadioButton>(selectedId)
            val profileId = radio?.tag as? String ?: AUTO_PROFILE
            val agentId = findViewById<RadioButton>(agentGroup.checkedRadioButtonId)?.tag as? String
                ?: UserAgentMode.KAIOS.id
            prefs.edit()
                .putString(EmulatorPreferences.PROFILE, profileId)
                .putString(EmulatorPreferences.USER_AGENT, agentId)
                .putBoolean(EmulatorPreferences.SHOW_STATUS_BAR, statusBarCheck.isChecked)
                .putBoolean(EmulatorPreferences.SHOW_KEYPAD, keypadCheck.isChecked)
                .putBoolean(
                    EmulatorPreferences.KEEP_PLAYING_IN_BACKGROUND,
                    backgroundMediaCheck.isChecked
                )
                .apply()
            val profileName = CompatibilityProfiles.fromId(profileId)?.name ?: "Automatic"
            val mode = UserAgentMode.fromId(agentId)
            Toast.makeText(
                this,
                "Saved: $profileName · ${mode.label}",
                Toast.LENGTH_SHORT
            ).show()
            finish()
        }
    }

    companion object {
        /** Not a profile id, so CompatibilityProfiles.fromId() returns null and the
         *  per-app choice is used. */
        private const val AUTO_PROFILE = "auto"

        /** Shipped default: every app runs the KaiOS 2.5 profile unless changed. */
        private const val DEFAULT_PROFILE = "kaios_2x"
    }
}
