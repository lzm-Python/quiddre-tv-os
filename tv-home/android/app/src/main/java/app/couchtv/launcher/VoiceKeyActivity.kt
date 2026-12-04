package app.couchtv.launcher

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * 4.0: the remote's extra key (the one with the microphone picture) never reaches an app.
 * The TV's own key handling turns it into a request for android.speech.action.WEB_SEARCH,
 * and because nothing on this box answers that request, pressing the key did nothing at all.
 *
 * This answers it. It notes that the key was pressed, brings the home back to the front and
 * gets out of the way; the page then runs whatever action the key was given in
 * Settings, Remote key (Quiddre store in SharedPreferences, read via consumeKeyAction).
 *
 * It has no window of its own (Theme.NoDisplay), so the switch is a single frame.
 */
class VoiceKeyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            getSharedPreferences("quiddre", MODE_PRIVATE).edit().putBoolean("keyAction", true).apply()
            val i = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK
                        or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            startActivity(i)
        } catch (e: Exception) {
        }
        finish()
    }
}
