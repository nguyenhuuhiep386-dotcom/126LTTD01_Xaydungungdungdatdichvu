package vn.servio.core.utils

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.fragment.app.Fragment
import com.google.android.material.snackbar.Snackbar
import vn.servio.core.R

/**
 * "Gọi" buttons: the dialer with the number filled in (ACTION_DIAL needs no permission). Some ROMs or work profiles
 * have no dialer or block it; then the number goes to the clipboard and a message says so, instead of a crash or a
 * button that does nothing.
 */
object Dialer {
    fun dial(fragment: Fragment, phone: String) {
        val number = phone.filterNot { it.isWhitespace() || it == '.' }
        try {
            fragment.startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)))
        } catch (_: ActivityNotFoundException) {
            fallback(fragment, number)
        } catch (_: SecurityException) {
            fallback(fragment, number)
        }
    }

    private fun fallback(fragment: Fragment, number: String) {
        val context = fragment.context ?: return
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(number, number))
        fragment.view?.let { Snackbar.make(it, context.getString(R.string.dial_unavailable, number), Snackbar.LENGTH_LONG).show() }
    }
}
