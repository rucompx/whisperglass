package com.whisperglass.app.ui

import android.content.Intent
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.whisperglass.app.history.HistoryLine
import com.whisperglass.app.history.HistoryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows, shares and deletes the texts that are stored on the phone. */
class HistoryDialogs(private val activity: AppCompatActivity) {
    private companion object {
        const val SHARE_LIMIT = 100_000 // characters; Android refuses much more in one share
    }

    private val store = HistoryStore.of(activity)

    fun showDays(keepsHistory: Boolean) = load({ store.days() to store.reports() }) { (days, reports) ->
        val names = days.toMutableList()
        if (reports.isNotEmpty()) names.add(0, "Wrong translations (${reports.size})")
        val dialog = AlertDialog.Builder(activity).setTitle("History").setNegativeButton("Close", null)
        if (names.isEmpty()) {
            dialog.setMessage(
                if (keepsHistory) "Nothing is saved yet. Texts appear here some seconds after they are translated."
                else "The history is off. Turn on \"Keep a text history on this phone\" in Settings."
            )
        } else {
            dialog.setNeutralButton("Delete All") { _, _ -> confirmDelete() }
            dialog.setItems(names.toTypedArray()) { _, which ->
                val name = names[which]
                if (name in days) load({ store.read(name) }) { showLines(name, it) }
                else showLines("Wrong translations", reports)
            }
        }
        dialog.show()
    }

    private fun showLines(title: String, lines: List<HistoryLine>) {
        val text = HistoryStore.asText(lines)
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(text)
            .setPositiveButton("Share") { _, _ -> share(title, text) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun share(title: String, text: String) {
        if (text.length > SHARE_LIMIT) {
            Toast.makeText(activity, "This is a long text. Only the last part is shared.", Toast.LENGTH_LONG).show()
        }
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "WhisperGlass · $title")
            .putExtra(Intent.EXTRA_TEXT, text.takeLast(SHARE_LIMIT))
        activity.startActivity(Intent.createChooser(send, "Share"))
    }

    private fun confirmDelete() {
        AlertDialog.Builder(activity)
            .setTitle("Delete all saved texts?")
            .setMessage("This also deletes the wrong translations that you marked. You cannot undo it.")
            .setPositiveButton("Delete") { _, _ ->
                load({ store.deleteAll() }) { Toast.makeText(activity, "Deleted.", Toast.LENGTH_SHORT).show() }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun <T> load(read: () -> T, show: (T) -> Unit) {
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(read) }
            result.onSuccess(show).onFailure {
                Toast.makeText(activity, "The saved texts cannot be read.", Toast.LENGTH_LONG).show()
            }
        }
    }
}
