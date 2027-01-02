package com.avesdrop.suite.feature.files

import net.lingala.zip4j.model.enums.EncryptionMethod
import java.io.File
import java.io.IOException

/** What to decrypt with; [Automatic] goes by what the file itself says. */
internal enum class CipherChoice(val label: String) {
    Automatic("Automatic"),
    AesCrypt("AES Crypt"),
    Zip("Password ZIP"),
}

internal sealed interface Detected {
    data object AesCryptFile : Detected
    data class PasswordArchive(val type: ArchiveType, val description: String) : Detected
    data object Unknown : Detected
}

/** Looks at the first bytes of [file], whatever it is called. */
internal fun detectEncryption(file: File, ticker: Ticker = Ticker {}): Detected {
    val head = ByteArray(8)
    val count = file.inputStream().use { input ->
        var have = 0
        while (have < head.size) {
            val read = input.read(head, have, head.size - have)
            if (read < 0) break
            have += read
        }
        have
    }
    fun starts(vararg bytes: Int) = count >= bytes.size && bytes.indices.all { head[it] == bytes[it].toByte() }
    return when {
        AesCrypt.version(head.copyOf(count)) != null -> Detected.AesCryptFile
        starts(0x50, 0x4B, 0x03, 0x04) -> passwordArchive(file, ArchiveType.Zip, ticker)
        starts(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) -> passwordArchive(file, ArchiveType.SevenZ, ticker)
        starts(0x52, 0x61, 0x72, 0x21) -> passwordArchive(file, ArchiveType.Rar, ticker)
        else -> Detected.Unknown
    }
}

private fun passwordArchive(file: File, type: ArchiveType, ticker: Ticker): Detected {
    val encrypted = try {
        ArchiveEngine.list(file, ticker = ticker, type = type).encrypted
    } catch (e: PasswordException) {
        true // even the file names are hidden
    } catch (e: IOException) {
        false
    }
    if (!encrypted) return Detected.Unknown
    val description = when (type) {
        ArchiveType.Zip -> net.lingala.zip4j.ZipFile(file).use { zip ->
            val method = zip.fileHeaders.firstOrNull { it.isEncrypted }?.encryptionMethod
            if (method == EncryptionMethod.AES) "ZIP with AES" else "ZIP with the old ZipCrypto"
        }
        ArchiveType.SevenZ -> "7Z with a password"
        else -> "RAR with a password"
    }
    return Detected.PasswordArchive(type, description)
}

/** "photo.jpg.aes" gives "photo.jpg" back. */
internal fun decryptedName(file: File): String {
    val name = file.name
    if (name.length > 4 && name.endsWith(".aes", ignoreCase = true)) return name.dropLast(4)
    val extension = file.extension
    return if (extension.isEmpty()) "$name (decrypted)" else "${file.nameWithoutExtension} (decrypted).$extension"
}
