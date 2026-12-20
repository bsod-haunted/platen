package io.github.zsozso01.platen.printservice

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import io.github.zsozso01.platen.MainActivity

/**
 * Entry point declared through the print-service meta-data ([io.github.zsozso01.platen.R.xml.print_service]):
 * when the user taps Platen in the system's "Add printer" screen, the spooler starts this activity.
 * It is a trampoline only — it opens Platen's own add-printer flow and finishes. It is exported
 * because the spooler only starts exported activities; it reveals nothing beyond the app's add dialog,
 * which always needs the user's input.
 */
class AddPrintersActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_ADD_PRINTER, true),
        )
        finish()
    }
}
