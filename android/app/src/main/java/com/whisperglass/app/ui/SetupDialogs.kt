package com.whisperglass.app.ui

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.whisperglass.app.R
import com.whisperglass.app.audio.playsOnPhoneSpeaker

/** The first steps of a new user: privacy notice, earphones, own voice. */
class SetupDialogs(
    private val activity: AppCompatActivity,
    private val playTestSound: () -> Unit,
    private val enrollVoice: () -> Unit
) {
    private companion object {
        val NOTICE = """
            • While translation is on, the app sends the sound around you to Google Gemini. It uses your own Gemini API key, and the terms of Google apply.

            • WhisperGlass has no server. We do not receive your sound, your texts or your key.

            • If you turn on the camera, some modes also send camera pictures to Google.

            • The app never stores sound. A text history stays on this phone, and only if you turn it on. It is deleted after 30 days. Translations that you mark as wrong stay until you delete them.

            • Tell the people around you that you use a translator. In some countries you need their consent.

            • Translations can be wrong. Do not rely on them in medical, legal or emergency situations.
        """.trimIndent()
    }

    /** [onAccepted] gets the choice for the text history. */
    fun showNotice(keepHistory: Boolean, onAccepted: (keepHistory: Boolean) -> Unit) {
        val check = CheckBox(activity).apply {
            text = "Keep a text history on this phone (30 days)"
            isChecked = keepHistory
            setTextColor(activity.getColor(R.color.wg_text_primary))
        }
        AlertDialog.Builder(activity)
            .setTitle("Before You Start")
            .setView(withPadding(noticeText(), check))
            .setCancelable(false)
            .setPositiveButton("I Understand") { _, _ -> onAccepted(check.isChecked) }
            .setNegativeButton("Not Now", null)
            .show()
    }

    fun showNoticeText() {
        AlertDialog.Builder(activity)
            .setTitle("Privacy Notice")
            .setMessage(NOTICE)
            .setPositiveButton("Close", null)
            .show()
    }

    /** [onDone] = the last step was answered. [onLater] = and the wearer does not enroll the voice now. */
    fun showEarphoneCheck(onDone: () -> Unit, onLater: () -> Unit) {
        val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val connected = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map(AudioDeviceInfo::getType)
        val state = if (playsOnPhoneSpeaker(null, connected)) {
            "No earphones or glasses are connected.\n\nThe app also works with the phone speaker, but then the " +
                "microphone pauses during every translation and you miss what people say. Connect earphones or " +
                "your glasses for a real conversation."
        } else {
            "Your earphones or glasses are connected. Play the test sound to check that you can hear it."
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Earphones")
            .setMessage(state)
            .setCancelable(false)
            .setPositiveButton("Next") { _, _ -> showVoiceStep(onDone, onLater) }
            .setNeutralButton("Play Test Sound", null)
            .show()
        // Set here, so that the dialog stays open after the sound.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { playTestSound() }
    }

    private fun showVoiceStep(onDone: () -> Unit, onLater: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle("Your Voice")
            .setMessage(
                "The app can learn your voice in about 10 seconds. Then it does not translate you when you speak " +
                    "Turkish words. The voice profile stays on this phone."
            )
            .setCancelable(false)
            .setPositiveButton("Enroll My Voice") { _, _ -> onDone(); enrollVoice() }
            .setNegativeButton("Later") { _, _ -> onDone(); onLater() }
            .show()
    }

    private fun noticeText() = TextView(activity).apply {
        text = NOTICE
        textSize = 14f
        setTextColor(activity.getColor(R.color.wg_text_secondary))
    }

    private fun withPadding(text: TextView, check: CheckBox) = android.widget.ScrollView(activity).apply {
        addView(
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (24 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, 0)
                addView(text)
                addView(check)
            }
        )
    }
}
