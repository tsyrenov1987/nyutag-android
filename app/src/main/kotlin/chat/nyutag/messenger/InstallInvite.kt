package chat.nyutag.messenger

import android.content.Context
import chat.nyutag.core.nyutag.InviteCode
import chat.nyutag.messenger.data.Prefs
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener

/**
 * Код приглашения, с которым человек пришёл в Google Play со страницы nyutag.chat/i/ (`referrer=nyutag_invite=КОД`).
 * Читаем один раз после установки: дальше форма регистрации откроется с подставленным кодом. 16.12: раньше код
 * терялся по дороге через магазин, и приглашённые регистрировались без него.
 */
object InstallInvite {
    private const val DONE = "install_referrer_read"

    fun read(context: Context, prefs: Prefs, onCode: (String) -> Unit) {
        if (prefs.get(DONE) != null) return
        val client = runCatching { InstallReferrerClient.newBuilder(context).build() }.getOrNull() ?: return
        runCatching {
            client.startConnection(object : InstallReferrerStateListener {
                override fun onInstallReferrerSetupFinished(code: Int) {
                    if (code != InstallReferrerClient.InstallReferrerResponse.SERVICE_UNAVAILABLE) prefs.put(DONE, "1")
                    if (code == InstallReferrerClient.InstallReferrerResponse.OK) {
                        val referrer = runCatching { client.installReferrer.installReferrer }.getOrNull().orEmpty()
                        parse(referrer)?.let(onCode)
                    }
                    runCatching { client.endConnection() }
                }

                override fun onInstallReferrerServiceDisconnected() = Unit
            })
        }
    }

    /** `nyutag_invite=ABCD1234` (возможно, среди utm_*) → «ABCD-1234». */
    fun parse(referrer: String): String? {
        val raw = referrer.split('&').firstNotNullOfOrNull { part ->
            part.substringAfter("nyutag_invite=", "").takeIf { part.startsWith("nyutag_invite=") }
        } ?: return null
        return InviteCode.fromLink("nyutag://invite/$raw")
    }
}
