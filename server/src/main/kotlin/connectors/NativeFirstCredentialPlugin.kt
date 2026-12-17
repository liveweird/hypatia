package ch.nokillswit.connectors

import org.mariadb.jdbc.Configuration
import org.mariadb.jdbc.HostAddress
import org.mariadb.jdbc.plugin.Credential
import org.mariadb.jdbc.plugin.CredentialPlugin

/**
 * Makes the driver answer a server's greeting with `mysql_native_password`, whatever plugin the greeting names. That answer is a proof of
 * the password (a scramble of it with the server's challenge), the same the driver gives a server that greets with it; the server then
 * goes on with the account's own plugin, and the driver judges that one against `restrictedAuth`. Without it the driver refuses a
 * greeting with `caching_sha2_password`, which MySQL 8 sends to every account, even for one whose password is a native one.
 *
 * It is used only where the password may not be handed over (`TlsMode.REQUIRED` without the administrator's word). It carries the user
 * and password the driver was given and nothing else. Found by the driver through `META-INF/services`.
 */
class NativeFirstCredentialPlugin : CredentialPlugin {
    private var credential = Credential(null, null)

    override fun type(): String = TYPE

    override fun defaultAuthenticationPluginType(): String = NATIVE

    override fun initialize(conf: Configuration, userName: String?, hostAddress: HostAddress?): CredentialPlugin =
        NativeFirstCredentialPlugin().also { it.credential = Credential(userName ?: conf.user(), conf.password()) }

    override fun get(): Credential = credential

    companion object {
        const val TYPE = "hypatia-native-first"
        private const val NATIVE = "mysql_native_password"
    }
}
