package ir.solina.files.core.apk

import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.stagedWrite
import ir.solina.files.core.remote.RemoteCredentialCrypto
import java.io.File
import java.io.IOException
import java.security.SecureRandom

/** New stores use a device-wrapped random password. Existing stores keep their export path. */
internal object SigningPassword {
    @Synchronized fun forStore(file: File): CharArray {
        val wrapped = File(file.parentFile, "${file.name}.wrapped")
        val context = "signing-store:${file.name}"
        if (wrapped.exists()) {
            return RemoteCredentialCrypto.decrypt(context, wrapped.readText())?.toCharArray()
                ?: throw IOException("Cannot unlock signing key")
        }
        if (file.exists()) return "android".toCharArray()
        val password = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val encrypted = RemoteCredentialCrypto.encrypt(context, password)
        check(RemoteCredentialCrypto.decrypt(context, encrypted) == password)
        LocalFileAccess.stagedWrite(wrapped, replace = false) { it.write(encrypted.toByteArray()) }
        return password.toCharArray()
    }
}
