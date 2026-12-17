package ch.nokillswit

import ch.nokillswit.infra.crypto.KeyOrigin
import ch.nokillswit.infra.crypto.LocalKeyStore
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.name
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The keys Hypatia makes for itself on a local start (`infra/crypto/LocalKeys.kt`): made once, reused, owner-only, and one key even
 * when two starts race.
 */
class LocalKeyStoreTest {
    private val made = mutableListOf<Path>()

    private fun freshDirectory(): Path = Files.createTempDirectory("hypatia-local-keys-").also(made::add)

    @AfterTest
    fun cleanUp() {
        made.forEach { path ->
            // A directory the test made unwritable must be writable again to go.
            if (Files.exists(path) && FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            }
            path.toFile().deleteRecursively()
        }
        made.clear()
    }

    private fun namesIn(directory: Path): List<String> = Files.list(directory).use { stream -> stream.map { it.name }.toList() }

    private val posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    private fun modeOf(path: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    @Test
    fun `the first start makes a key of 64 hex characters and writes it to its own file`() {
        val directory = freshDirectory().resolve("keys") // does not exist yet: made with its parents
        val key = LocalKeyStore(directory).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")

        assertEquals(KeyOrigin.GENERATED, key.origin)
        assertTrue(Regex("[0-9a-f]{64}").matches(key.value), "a 64 hex key")
        assertEquals(key.value, Files.readString(directory.resolve("data-encryption-key")).trim())
        assertEquals(listOf("data-encryption-key"), namesIn(directory), "no temporary file left")
    }

    @Test
    fun `every key is its own file, and its own value`() {
        val directory = freshDirectory()
        val store = LocalKeyStore(directory)
        val data = store.obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")
        val jwt = store.obtain("jwt-secret", "JWT_SECRET")

        assertNotEquals(data.value, jwt.value)
        assertEquals(setOf("data-encryption-key", "jwt-secret"), namesIn(directory).toSet())
    }

    @Test
    fun `a later start reads the key it made, and makes no other`() {
        val directory = freshDirectory()
        val first = LocalKeyStore(directory).obtain("jwt-secret", "JWT_SECRET")
        val again = LocalKeyStore(directory).obtain("jwt-secret", "JWT_SECRET")

        assertEquals(KeyOrigin.READ, again.origin)
        assertEquals(first.value, again.value)
    }

    @Test
    fun `a key somebody wrote by hand is read, in lower case, and a file that is no key is refused without quoting it`() {
        val directory = freshDirectory()
        val upper = "AB".repeat(32)
        Files.writeString(directory.resolve("data-encryption-key"), "$upper\n")
        assertEquals(upper.lowercase(), LocalKeyStore(directory).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY").value)

        Files.writeString(directory.resolve("jwt-secret"), "this-is-not-a-key-NEEDLE")
        val refused = assertFailsWith<IllegalStateException> { LocalKeyStore(directory).obtain("jwt-secret", "JWT_SECRET") }
        val said = refused.message.orEmpty()
        assertTrue("jwt-secret" in said && "JWT_SECRET" in said, "names the file and the variable")
        assertFalse("NEEDLE" in refused.message.orEmpty(), "never quotes what it read")
    }

    @Test
    fun `without a directory a key lives as long as the process, one per name`() {
        val store = LocalKeyStore(null)
        val first = store.obtain("jwt-secret", "JWT_SECRET")

        assertEquals(KeyOrigin.PROCESS, first.origin)
        assertEquals(first.value, store.obtain("jwt-secret", "JWT_SECRET").value)
        assertNotEquals(first.value, LocalKeyStore(null).obtain("jwt-secret", "JWT_SECRET").value, "another process, another key")
    }

    @Test
    fun `the directory is 0700 and the files 0600, and what was looser is tightened`() {
        if (!posix) return // no POSIX permissions on this file system: nothing to pin
        val directory = freshDirectory().resolve("keys")
        LocalKeyStore(directory).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")
        assertEquals("rwx------", modeOf(directory))
        assertEquals("rw-------", modeOf(directory.resolve("data-encryption-key")))

        // A directory and a file somebody made with the umask of a shell.
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.setPosixFilePermissions(directory.resolve("data-encryption-key"), PosixFilePermissions.fromString("rw-r--r--"))
        LocalKeyStore(directory).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")
        assertEquals("rwx------", modeOf(directory))
        assertEquals("rw-------", modeOf(directory.resolve("data-encryption-key")))
    }

    @Test
    fun `a directory that cannot be written to is an error that names the variable to set instead`() {
        if (!posix) return
        val directory = freshDirectory()
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"))
        if (Files.isWritable(directory)) return // running as root: the mode stops nobody

        val refused = assertFailsWith<IllegalStateException> {
            LocalKeyStore(directory).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")
        }
        assertTrue("set DATA_ENCRYPTION_KEY" in refused.message.orEmpty(), refused.message)
    }

    @Test
    fun `starts at once end with one key, the same in all of them`() {
        val directory = freshDirectory()
        val starts = 16
        val pool = Executors.newFixedThreadPool(starts)
        try {
            val ready = CountDownLatch(starts)
            val go = CountDownLatch(1)
            val results = (1..starts).map {
                pool.submit<Pair<String, KeyOrigin>> {
                    val store = LocalKeyStore(directory) // each its own: no lock of the object helps, only the file system
                    ready.countDown()
                    go.await()
                    store.obtain("data-encryption-key", "DATA_ENCRYPTION_KEY").let { it.value to it.origin }
                }
            }
            assertTrue(ready.await(30, TimeUnit.SECONDS))
            go.countDown()
            val keys = results.map { it.get(60, TimeUnit.SECONDS) }

            assertEquals(1, keys.map { it.first }.toSet().size, "one key")
            assertEquals(1, keys.count { it.second == KeyOrigin.GENERATED }, "one start made it, the others read it")
            assertEquals(keys.first().first, Files.readString(directory.resolve("data-encryption-key")).trim())
            assertEquals(listOf("data-encryption-key"), namesIn(directory), "no temporary file left")
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a key file that is a symbolic link is refused, whatever it points to`() {
        if (!posix) return
        val directory = freshDirectory()
        val real = directory.resolve("elsewhere")
        Files.writeString(real, "ab".repeat(32))
        Files.createSymbolicLink(directory.resolve("data-encryption-key"), real)

        val refused = assertFailsWith<IllegalStateException> {
            LocalKeyStore(directory).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")
        }
        val said = refused.message.orEmpty()
        assertTrue("symbolic link" in said && directory.resolve("data-encryption-key").toString() in said, said)
        assertFalse("ab".repeat(32) in said)
    }

    /** Somebody else: no file can be given away without root, so the test says whose a path is. */
    private object Stranger : java.nio.file.attribute.UserPrincipal {
        override fun getName() = "a-stranger"
    }

    private fun ownedBy(stranger: Path): (Path) -> java.nio.file.attribute.UserPrincipal = { path ->
        if (path == stranger) Stranger else Files.getOwner(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
    }

    @Test
    fun `a key file that another user owns is refused, and what it holds is not quoted`() {
        if (!posix) return
        val directory = freshDirectory()
        val file = directory.resolve("jwt-secret")
        Files.writeString(file, "cd".repeat(32))

        val refused = assertFailsWith<IllegalStateException> {
            LocalKeyStore(directory, ownerOf = ownedBy(file)).obtain("jwt-secret", "JWT_SECRET")
        }
        val said = refused.message.orEmpty()
        assertTrue("another user" in said && "jwt-secret" in said && "JWT_SECRET" in said, said)
        assertFalse("cd".repeat(32) in said)
        assertEquals("cd".repeat(32), LocalKeyStore(directory).obtain("jwt-secret", "JWT_SECRET").value, "ours, it is read")
    }

    @Test
    fun `a directory that another user owns is refused, before a key is made in it`() {
        if (!posix) return
        val directory = freshDirectory()

        val refused = assertFailsWith<IllegalStateException> {
            LocalKeyStore(directory, ownerOf = ownedBy(directory)).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")
        }
        assertTrue("belongs to another user" in refused.message.orEmpty() && directory.toString() in refused.message.orEmpty())
        assertEquals(emptyList(), namesIn(directory), "nothing was made, not even a probe's leftover")
    }

    @Test
    fun `the owner is the owner of a file this process makes, not a user name, so a uid with no name keeps its keys`() {
        if (!posix) return
        val directory = freshDirectory()
        val before = System.getProperty("user.name")
        // What the JVM reports for a uid that has no entry in the passwd file (a CI job or a devcontainer run as an arbitrary uid).
        System.setProperty("user.name", "?")
        try {
            val first = LocalKeyStore(directory).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")
            val again = LocalKeyStore(directory).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")
            assertEquals(KeyOrigin.GENERATED, first.origin)
            assertEquals(KeyOrigin.READ, again.origin)
            assertEquals(first.value, again.value)
        } finally {
            System.setProperty("user.name", before)
        }
    }

    @Test
    fun `a temporary file removed as stale before it is linked is made again, and the key is still made`() {
        val directory = freshDirectory()
        var removed = 0
        val store = LocalKeyStore(directory, beforeLink = { temporary ->
            if (removed++ == 0) Files.delete(temporary) // as another start's cleanup would, after a minute of stalling
        })

        val key = store.obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")

        assertEquals(KeyOrigin.GENERATED, key.origin)
        assertEquals(2, removed, "one more try, with a new file")
        assertEquals(key.value, Files.readString(directory.resolve("data-encryption-key")).trim())
        assertEquals(listOf("data-encryption-key"), namesIn(directory))
    }

    @Test
    fun `a directory that others can write to and that cannot be made private is refused, before anything is made in it`() {
        if (!posix) return
        // The system's shared temporary directory: world-writable and, for anybody but its owner, not theirs to tighten.
        val shared = Path.of("/tmp")
        val us = System.getProperty("user.name")
        if (!Files.isDirectory(shared) || Files.getOwner(shared).name == us) return
        val before = Files.list(shared).use { it.count() }

        val refused = assertFailsWith<IllegalStateException> { LocalKeyStore(shared).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY") }

        assertTrue("cannot be made private" in refused.message.orEmpty() && "/tmp" in refused.message.orEmpty(), refused.message)
        assertFalse(Files.exists(shared.resolve("data-encryption-key")))
        assertTrue(Files.list(shared).use { it.count() } <= before + 1, "nothing was left behind")
    }

    @Test
    fun `a key file that is not text is refused with advice about the file, not the directory`() {
        val directory = freshDirectory()
        Files.write(directory.resolve("data-encryption-key"), byteArrayOf(0xC3.toByte(), 0x28, 0xFF.toByte(), 0xFE.toByte()))

        val said = assertFailsWith<IllegalStateException> {
            LocalKeyStore(directory).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")
        }.message.orEmpty()
        assertTrue("is not text" in said && "delete it" in said && "writable" !in said, said)
    }

    @Test
    fun `old temporary files of a start that died are removed, and a fresh one that may be in use is not`() {
        val directory = freshDirectory()
        val old = directory.resolve(".new-dead.tmp").also { Files.writeString(it, "x") }
        val fresh = directory.resolve(".new-alive.tmp").also { Files.writeString(it, "x") }
        val other = directory.resolve("notes.tmp").also { Files.writeString(it, "x") }
        Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(3600)))

        LocalKeyStore(directory).obtain("data-encryption-key", "DATA_ENCRYPTION_KEY")

        assertFalse(Files.exists(old))
        assertTrue(Files.exists(fresh) && Files.exists(other))
    }
}
