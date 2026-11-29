package app.naviamp.desktop

import app.naviamp.domain.cache.AudioByteStore
import app.naviamp.domain.cache.AudioStorageDirectoryEffects
import app.naviamp.domain.cache.AudioStorageFileCollision
import app.naviamp.domain.cache.isNaviampOwnedAudioFileName
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Native path and file effects; the shared registry owns authorization and relocation policy. */
class DesktopAudioDirectoryEffects : AudioStorageDirectoryEffects {
    override suspend fun prepareDirectory(parent: String, childNames: List<String>): String {
        var directory = Path.of(parent).toAbsolutePath().normalize()
        for (child in childNames) directory = directory.resolve(childName(child))
        Files.createDirectories(directory)
        directory = directory.toRealPath()
        requireAvailableDirectory(directory)
        val probe = directory.resolve(newFileName("part"))
        val channel = FileChannel.open(probe, CREATE_NEW, READ, WRITE, NOFOLLOW_LINKS)
        try {
            channel.use {
                val bytes = ByteBuffer.wrap(byteArrayOf(1))
                while (bytes.hasRemaining()) channel.write(bytes)
                channel.force(true)
                channel.position(0)
                bytes.clear()
                check(channel.read(bytes) == 1 && bytes.get(0) == 1.toByte()) {
                    "Audio directory does not support reading and writing"
                }
            }
        } finally {
            // The channel is closed before deletion, as required by Windows.
            Files.delete(probe)
        }
        return directory.toString()
    }

    override fun parentDirectory(path: String): String =
        Path.of(path).toAbsolutePath().normalize().parent.toString()

    override fun filePath(directory: String, fileName: String): String =
        Path.of(directory).toAbsolutePath().normalize().resolve(childName(fileName)).toString()

    override fun fileName(path: String): String = Path.of(path).fileName.toString()

    override fun contains(directory: String, path: String): Boolean {
        val root = Path.of(directory).toAbsolutePath().normalize()
        val parent = Path.of(path).toAbsolutePath().normalize().parent ?: return false
        return parent == root
    }

    override fun exists(path: String): Boolean {
        val file = Path.of(path).toAbsolutePath().normalize()
        requireAvailableDirectory(file.parent)
        val attributes = try {
            Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            // A disconnected drive or missing root is not evidence that an audio file was deleted.
            requireAvailableDirectory(file.parent)
            return false
        }
        if (!attributes.isRegularFile) throw IOException("Audio path is not a regular file: $file")
        return true
    }

    override suspend fun copy(source: String, destination: String): Long {
        check(exists(source)) { "Downloaded audio is missing" }
        val target = Path.of(destination).toAbsolutePath().normalize()
        requireAvailableDirectory(target.parent)
        val output = try {
            FileChannel.open(target, CREATE_NEW, WRITE, NOFOLLOW_LINKS)
        } catch (_: FileAlreadyExistsException) {
            throw AudioStorageFileCollision(destination)
        }
        return output.use { writer ->
            FileChannel.open(Path.of(source).toAbsolutePath().normalize(), READ, NOFOLLOW_LINKS).use { reader ->
                val buffer = ByteBuffer.allocate(64 * 1024)
                var copied = 0L
                val context = currentCoroutineContext()
                while (true) {
                    context.ensureActive()
                    val count = reader.read(buffer)
                    if (count < 0) break
                    buffer.flip()
                    while (buffer.hasRemaining()) writer.write(buffer)
                    copied += count
                    buffer.clear()
                }
                writer.force(true)
                copied
            }
        }
    }

    override fun delete(path: String): Boolean {
        if (!exists(path)) return true
        return try {
            Files.delete(Path.of(path).toAbsolutePath().normalize())
            true
        } catch (_: NoSuchFileException) {
            requireAvailableDirectory(Path.of(path).toAbsolutePath().normalize().parent)
            true
        }
    }

    override fun byteStore(directory: String): AudioByteStore = DesktopAudioByteStore(Path.of(directory))

    override fun newFileName(extension: String): String =
        (UUID.randomUUID().toString().replace("-", "") + "." + extension).also {
            require(isNaviampOwnedAudioFileName(it)) { "Unsupported audio file extension" }
        }

    private fun childName(name: String): Path {
        val child = Path.of(name)
        require(!child.isAbsolute && child.nameCount == 1 && name != "." && name != ".." &&
            '/' !in name && '\\' !in name && ':' !in name && name.isNotEmpty()) {
            "Expected a direct child name"
        }
        return child
    }

    private fun requireAvailableDirectory(directory: Path) {
        if (!Files.readAttributes(directory, BasicFileAttributes::class.java).isDirectory) {
            throw IOException("Audio directory is unavailable: $directory")
        }
        // Unlike Files.isReadable/exists this propagates access and offline-volume failures.
        Files.newDirectoryStream(directory).use { }
    }
}
