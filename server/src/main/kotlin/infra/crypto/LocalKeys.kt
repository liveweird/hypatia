package ch.nokillswit.infra.crypto

import io.ktor.server.application.*
import io.ktor.util.AttributeKey
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.HexFormat

/**
 * The keys Hypatia makes for itself on a local start, so that no working secret has to be committed (`.claude/docs/security.md` "Local
 * keys"). Only in development mode, only for a key whose variable is blank: `DATA_ENCRYPTION_KEY` and `JWT_SECRET`. A key that is set
 * always wins, in both modes, and production mode never generates and never reads the directory: a blank key there is refused as ever.
 */
internal val LocalKeysKey = AttributeKey<LocalKeys>("LocalKeys")

/** What the two keys of this start are, where a blank variable let Hypatia make or read one (null where the variable was set). */
internal class LocalKeys(val dataEncryptionKey: String?, val jwtSecret: String?)

/** The file names under the keys directory; one key per file. */
internal const val DATA_ENCRYPTION_KEY_FILE = "data-encryption-key"
internal const val JWT_SECRET_FILE = "jwt-secret"

/** The keys of this start, resolved once however many plugins ask (the JWT secret is configured before the cipher). */
internal fun Application.localKeys(): LocalKeys = attributes.computeIfAbsent(LocalKeysKey) { resolveLocalKeys() }

private fun Application.resolveLocalKeys(): LocalKeys {
    val config = environment.config
    val dataKeyBlank = config.property("security.encryption.key").getString().isBlank()
    val jwtBlank = config.property("jwt.secret").getString().isBlank()
    if (!developmentMode || !(dataKeyBlank || jwtBlank)) return LocalKeys(null, null)

    val directory = config.propertyOrNull("security.localKeys.dir")?.getString()?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
    val store = LocalKeyStore(directory)
    val dataKey = if (dataKeyBlank) store.obtain(DATA_ENCRYPTION_KEY_FILE, "DATA_ENCRYPTION_KEY") else null
    val jwt = if (jwtBlank) store.obtain(JWT_SECRET_FILE, "JWT_SECRET") else null
    // One line: which key was made, which was read, from where. The path, never a value.
    val said = listOfNotNull(
        dataKey?.let { "DATA_ENCRYPTION_KEY ${it.origin.said}" },
        jwt?.let { "JWT_SECRET ${it.origin.said}" },
    ).joinToString("; ")
    if (directory == null) {
        log.warn(
            "Local keys: $said. LOCAL_KEYS_DIR is not set, so they live in this process only: stored connection passwords " +
                "and sessions do not survive a restart.",
        )
    } else {
        log.info("Local keys in {}: {}", directory, said)
    }
    return LocalKeys(dataKey?.value, jwt?.value)
}

internal enum class KeyOrigin(val said: String) {
    GENERATED("generated and stored"),
    READ("read from the directory"),
    PROCESS("generated for this process only"),
}

internal class ObtainedKey(val value: String, val origin: KeyOrigin)

/**
 * One file per key under [directory] (a directory made 0700, files 0600, where the file system has POSIX permissions), or, with no
 * directory, a key that lives as long as the process. The first start makes the key; two starts at once end with ONE key, because a
 * file is only ever made whole by a hard link to a file already written and flushed (atomic, and it fails when the target exists), and
 * the loser of the race reads the winner's file.
 *
 * What is read is trusted as a secret, so it is refused unless it is ours: a key file that is a symbolic link, or that another user
 * owns, or that group or others can still write after the permissions were tightened, and a directory that another user owns or that
 * group or others can still write to (whoever owns the directory can rename a file over the key). "Ours" is the owner of a file this
 * process makes in the directory, never a user name: a uid without an entry in the passwd file has none. Each refusal names the path
 * and never anything of the content.
 */
internal class LocalKeyStore(
    private val directory: Path?,
    private val random: SecureRandom = SecureRandom(),
    /** Who owns a path. A parameter so that a test can make a file or a directory somebody else's (giving one away takes root). */
    private val ownerOf: (Path) -> UserPrincipal = { Files.getOwner(it, LinkOption.NOFOLLOW_LINKS) },
    /** Called with the finished temporary file just before it is linked: a test removes it here, as a cleanup by another start would. */
    private val beforeLink: (Path) -> Unit = {},
) {
    private val inMemory = HashMap<String, String>()
    /** The user of this process, found once the directory is there ([probeOwner]); null where the file system has no owners to compare. */
    private var us: UserPrincipal? = null

    @Synchronized
    fun obtain(file: String, variable: String): ObtainedKey {
        if (directory == null) return ObtainedKey(inMemory.getOrPut(file) { newKey() }, KeyOrigin.PROCESS)
        try {
            prepare(directory)
            val target = directory.resolve(file)
            readKey(target, variable)?.let { return ObtainedKey(it, KeyOrigin.READ) }
            val candidate = newKey()
            if (createWhole(directory, target, candidate, variable)) return ObtainedKey(candidate, KeyOrigin.GENERATED)
            val winner = readKey(target, variable) ?: throw IOException("the file vanished while it was being read")
            return ObtainedKey(winner, KeyOrigin.READ)
        } catch (_: CharacterCodingException) {
            // An IOException of its own kind: the file is not text, which has nothing to do with the directory being writable.
            error("The local key file ${directory.resolve(file)} is not text: delete it to have a new one made, or set $variable.")
        } catch (e: IOException) {
            refuse(e, directory.resolve(file), variable)
        }
    }

    /** Opening a symbolic link without following it fails with ELOOP: that is advice about the file, not about the directory. */
    private fun refuse(e: IOException, target: Path, variable: String): Nothing {
        if (e is FileSystemException && e.reason?.contains("symbolic link", ignoreCase = true) == true) {
            error("The local key file $target is a symbolic link: replace it with the file, or set $variable.")
        }
        // The class and the directory, never anything of a key: the way out is to set the variable.
        error(
            "Cannot keep the local key for $variable in $directory (${e.javaClass.simpleName}): " +
                "make the directory writable, or set $variable.",
        )
    }

    private fun newKey(): String = HexFormat.of().formatHex(ByteArray(KEY_BYTES).also(random::nextBytes))

    private fun prepare(directory: Path) {
        if (!Files.isDirectory(directory)) Files.createDirectories(directory, *attributes(DIRECTORY_PERMISSIONS))
        ownerOnly(directory)
        check(!writableByOthers(directory)) {
            "The local keys directory $directory can be written to by its group or by others and cannot be made private: " +
                "use a directory of your own, or set the keys by their variables."
        }
        if (posix(directory)) {
            if (us == null) us = probeOwner(directory)
            check(ownedByUs(directory)) {
                "The local keys directory $directory belongs to another user than the one running Hypatia: " +
                    "use a directory of your own, or set the keys by their variables."
            }
        }
        removeStaleTemporaries(directory)
    }

    /** What an earlier start that died between making and linking its file left. Only old ones: another start may be writing one now. */
    private fun removeStaleTemporaries(directory: Path) {
        val cutoff = FileTime.from(Instant.now().minus(STALE_TEMPORARY))
        try {
            Files.newDirectoryStream(directory, TEMPORARY_GLOB).use { stream ->
                stream.filter { isOlder(it, cutoff) }.forEach { Files.deleteIfExists(it) }
            }
        } catch (_: IOException) {
            // Clearing up is a courtesy: it must not stop a start.
        }
    }

    private fun isOlder(path: Path, cutoff: FileTime): Boolean =
        Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.getLastModifiedTime(path) < cutoff

    /** Null where there is no file yet. A file that is no key is an error that names the file and never quotes it. */
    private fun readKey(target: Path, variable: String): String? {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return null
        check(!Files.isSymbolicLink(target)) {
            "The local key file $target is a symbolic link: replace it with the file, or set $variable."
        }
        if (posix(target)) {
            check(ownedByUs(target)) {
                "The local key file $target belongs to another user than the one running Hypatia: set $variable."
            }
            ownerOnly(target)
            check(!writableByOthers(target)) { "The local key file $target can be written to by its group or by others: set $variable." }
        }
        val text = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS).use { input ->
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(input.readNBytes(MAX_KEY_FILE_BYTES))).toString().trim()
        }
        check(text.length == KEY_BYTES * 2 && text.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "The local key file $target is not $KEY_BYTES bytes of hex: delete it to have a new one made, or set $variable."
        }
        return text.lowercase()
    }

    /**
     * True when [target] was made with [key], false when somebody else made it first. Never leaves a half-written [target]. A start
     * that stalled for over a minute may have had its temporary file removed as stale by another: the link then finds nothing, and one
     * more try with a new file is the answer.
     */
    private fun createWhole(directory: Path, target: Path, key: String, variable: String): Boolean {
        repeat(ATTEMPTS - 1) {
            try {
                return createOnce(directory, target, key, variable)
            } catch (_: NoSuchFileException) {
                // Try again with a fresh file.
            }
        }
        return createOnce(directory, target, key, variable)
    }

    private fun createOnce(directory: Path, target: Path, key: String, variable: String): Boolean {
        val temporary = Files.createTempFile(directory, ".new-", ".tmp", *attributes(FILE_PERMISSIONS))
        try {
            // On the disk before it has its name: a crash must not leave a name with nothing behind it.
            FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                val bytes = ByteBuffer.wrap((key + "\n").toByteArray(StandardCharsets.UTF_8))
                while (bytes.hasRemaining()) channel.write(bytes)
                channel.force(true)
            }
            beforeLink(temporary)
            val made = try {
                Files.createLink(target, temporary)
                true
            } catch (_: FileAlreadyExistsException) {
                false
            } catch (_: UnsupportedOperationException) {
                error(
                    "The file system of $directory has no hard links, which a key file is made with: " +
                        "use another directory, or set $variable.",
                )
            }
            if (made) syncDirectory(directory)
            return made
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    /** So that the new name survives a crash. Best effort: a platform that cannot open a directory has nothing to sync. */
    private fun syncDirectory(directory: Path) {
        try {
            FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
        } catch (_: IOException) {
            // Windows, and file systems that refuse it.
        }
    }

    private fun attributes(permissions: Set<PosixFilePermission>): Array<FileAttribute<*>> =
        if (posix(directory)) arrayOf(PosixFilePermissions.asFileAttribute(permissions)) else emptyArray()

    /**
     * Takes group and other permissions away from what already exists (never adds an owner's: a directory that was made read-only
     * stays so). Where they cannot be taken away, [writableByOthers] says so afterwards.
     */
    private fun ownerOnly(path: Path) {
        if (!posix(path)) return
        try {
            val current = Files.getPosixFilePermissions(path)
            val owners = current.filterTo(HashSet()) { it.name.startsWith("OWNER_") }
            if (owners != current) Files.setPosixFilePermissions(path, owners)
        } catch (_: IOException) {
            // Not ours to change (a mount set up by somebody else).
        }
    }

    private fun writableByOthers(path: Path): Boolean = posix(path) &&
        Files.getPosixFilePermissions(path).any { it == PosixFilePermission.GROUP_WRITE || it == PosixFilePermission.OTHERS_WRITE }

    private fun ownedByUs(path: Path): Boolean = ownerOf(path) == checkNotNull(us) { "the owner is found when the directory is prepared" }

    /** The user of this process: whoever owns a file it makes in the directory. */
    private fun probeOwner(directory: Path): UserPrincipal {
        val probe = try {
            Files.createTempFile(directory, ".new-owner-", ".tmp", *attributes(FILE_PERMISSIONS))
        } catch (_: IOException) {
            // A directory that cannot be written to (a read-only mount holding the keys): the user the system knows this process as.
            return directory.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
        }
        try {
            return Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS)
        } finally {
            Files.deleteIfExists(probe)
        }
    }

    private fun posix(path: Path?): Boolean =
        (path ?: Path.of(".")).fileSystem.supportedFileAttributeViews().contains("posix")

    companion object {
        const val KEY_BYTES = 32
        private const val MAX_KEY_FILE_BYTES = 1024
        private const val ATTEMPTS = 2
        private const val TEMPORARY_GLOB = ".new-*.tmp"
        private val STALE_TEMPORARY: Duration = Duration.ofMinutes(1)
        val DIRECTORY_PERMISSIONS: Set<PosixFilePermission> = PosixFilePermissions.fromString("rwx------")
        val FILE_PERMISSIONS: Set<PosixFilePermission> = PosixFilePermissions.fromString("rw-------")
    }
}

/** SHA-256 of [text] as lower-case hex: how a published key or secret is recognised without being written down. */
internal fun sha256Hex(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8)))
