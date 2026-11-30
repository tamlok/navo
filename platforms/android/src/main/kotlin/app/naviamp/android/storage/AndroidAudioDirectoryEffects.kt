package app.naviamp.android

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.Os
import android.system.OsConstants
import app.naviamp.audiotags.CloseableAudioByteSource
import app.naviamp.domain.cache.AudioByteStore
import app.naviamp.domain.cache.AudioByteWriter
import app.naviamp.domain.cache.AudioStorageDirectoryEffects
import app.naviamp.domain.cache.AudioStorageFileCollision
import app.naviamp.domain.cache.StoredAudioBytes
import app.naviamp.domain.cache.isNaviampOwnedAudioFileName
import app.naviamp.domain.playback.PlaybackRandomAccessSource
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Android's only codec for managed documents; database paths remain opaque to shared storage. */
class AndroidAudioDirectoryEffects(private val resolver: ContentResolver? = null) : AudioStorageDirectoryEffects {
    override suspend fun prepareDirectory(parent: String, childNames: List<String>): String {
        childNames.forEach(::requireChildName)
        if (!parent.startsWith("content:")) {
            require(!isAndroidAudioDocumentLocator(parent))
            var directory = File(parent).canonicalFile.toPath()
            Files.createDirectories(directory)
            for (name in childNames) directory = Files.createDirectories(directory.resolve(name))
            val root = directory.toRealPath().toString()
            val probe = filePath(root, newFileName(".part"))
            writeExclusive(probe) { writer -> writer.write(byteArrayOf(1, 2, 3), 3) }
            try {
                File(probe).inputStream().use { check(it.read() == 1) }
                FileChannel.open(File(probe).toPath()).use { check(it.position(1).size() == 3L) }
            } finally { delete(probe) }
            return root
        }
        var directory = directoryUri(parent)
        requireGrant(directory)
        requireDirectory(directory)
        for (name in childNames) {
            val existing = directChild(directory, name)
            directory = if (existing != null) {
                check(existing.mimeType == Document.MIME_TYPE_DIR) { "Audio folder is not a directory" }
                existing.uri
            } else {
                val created = requireNotNull(DocumentsContract.createDocument(contentResolver, directory, Document.MIME_TYPE_DIR, name)) {
                    "Could not create audio directory"
                }
                try {
                    val actual = directChild(directory, name)
                    check(actual?.uri == created && actual.mimeType == Document.MIME_TYPE_DIR) { "Audio directory name is not exclusive" }
                    created
                } catch (failure: Throwable) {
                    cleanupDocument(created, failure)
                    throw failure
                }
            }
            requireDirectory(directory)
        }
        val root = directory.toString()
        val probe = filePath(root, newFileName(".part"))
        writeExclusive(probe) { writer -> writer.write(byteArrayOf(1, 2, 3), 3) }
        try {
            openRandomAccessSource(probe).use { source ->
                check(source.lengthBytes == 3L && source.read(1, 1).contentEquals(byteArrayOf(2)))
            }
        } finally { delete(probe) }
        return root
    }

    override fun parentDirectory(path: String): String =
        if (isAndroidAudioDocumentLocator(path)) decode(path).directory.toString()
        else requireNotNull(File(path).canonicalFile.parent)

    override fun filePath(directory: String, fileName: String): String {
        requireOwnedName(fileName)
        return if (directory.startsWith("content:")) {
            val root = directoryUri(directory).toString()
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(root.toByteArray(Charsets.UTF_8))
            "navo-audio://document/$token/$fileName"
        } else {
            require(!isAndroidAudioDocumentLocator(directory))
            File(File(directory).canonicalFile, fileName).path
        }
    }

    override fun fileName(path: String): String =
        if (isAndroidAudioDocumentLocator(path)) decode(path).name else File(path).name

    override fun contains(directory: String, path: String): Boolean {
        if (directory.startsWith("content:")) {
            return isAndroidAudioDocumentLocator(path) && decode(path).directory == directoryUri(directory)
        }
        if (isAndroidAudioDocumentLocator(path) || path.startsWith("content:")) return false
        return File(path).canonicalFile.parentFile == File(directory).canonicalFile
    }

    override fun exists(path: String): Boolean {
        if (isAndroidAudioDocumentLocator(path)) return resolveDocument(path) != null
        return rawAttributes(path)?.isRegularFile == true
    }

    override suspend fun copy(source: String, destination: String): Long =
        openInputStream(source).use { input ->
            writeExclusive(destination) { output ->
                val context = currentCoroutineContext()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    context.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    context.ensureActive()
                    if (count > 0) output.write(buffer, count)
                }
            }
        }

    override fun delete(path: String): Boolean {
        if (isAndroidAudioDocumentLocator(path)) {
            val document = resolveDocument(path) ?: return true
            return DocumentsContract.deleteDocument(contentResolver, document)
        }
        val attributes = rawAttributes(path) ?: return true
        return attributes.isRegularFile && Files.deleteIfExists(File(path).toPath())
    }

    override fun byteStore(directory: String): AudioByteStore = object : AudioByteStore {
        override fun audioFilePath(fileName: String): String = filePath(directory, fileName).also { path ->
            if (!directory.startsWith("content:")) Files.createDirectories(File(directory).toPath())
            if (exists(path)) throw AudioStorageFileCollision(path)
        }

        override suspend fun writeAudioBytes(
            temporaryFileName: String,
            errorMessage: String,
            writeBytes: suspend (AudioByteWriter) -> String,
        ): StoredAudioBytes {
            if (!directory.startsWith("content:")) Files.createDirectories(File(directory).toPath())
            val temporary = filePath(directory, temporaryFileName)
            var finalName: String? = null
            val size = writeExclusive(temporary) { writer -> finalName = writeBytes(writer) }
            try {
                val destination = filePath(directory, checkNotNull(finalName))
                if (temporary == destination) return StoredAudioBytes(destination, size)
                renameExclusive(temporary, destination)
                return StoredAudioBytes(destination, size)
            } catch (failure: Throwable) {
                try { delete(temporary) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        override fun deleteAudioBytes(filePath: String) {
            if (contains(directory, filePath) && isNaviampOwnedAudioFileName(fileName(filePath))) delete(filePath)
        }
    }

    override fun newFileName(extension: String): String =
        (UUID.randomUUID().toString().replace("-", "") + "." + extension.removePrefix(".")).also(::requireOwnedName)

    fun openInputStream(path: String): InputStream = if (isAndroidAudioDocumentLocator(path)) {
        val document = resolveDocument(path) ?: throw FileNotFoundException(path)
        requireNotNull(contentResolver.openInputStream(document)) { "Could not read audio document" }
    } else {
        check(rawAttributes(path)?.isRegularFile == true) { "Audio file is unavailable" }
        File(path).inputStream()
    }

    fun openRandomAccessSource(path: String): AndroidAudioDocumentSource {
        val document = resolveDocument(path) ?: throw FileNotFoundException(path)
        val descriptor = requireNotNull(contentResolver.openFileDescriptor(document, "r")) { "Could not open audio document" }
        return AndroidAudioDocumentSource(descriptor)
    }

    private val contentResolver: ContentResolver get() = checkNotNull(resolver) { "ContentResolver is required for audio documents" }

    private fun rawAttributes(path: String): BasicFileAttributes? = try {
        require(!path.startsWith("content:")) { "Use a managed audio document locator" }
        Files.readAttributes(File(path).toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (missing: NoSuchFileException) {
        // A missing/inaccessible volume is not confirmation that one audio file disappeared.
        val parent = requireNotNull(File(path).absoluteFile.parentFile).toPath()
        check(Files.readAttributes(parent, BasicFileAttributes::class.java).isDirectory)
        Files.newDirectoryStream(parent).use { }
        null
    }

    private suspend fun writeExclusive(path: String, write: suspend (AudioByteWriter) -> Unit): Long {
        var count = 0L
        if (isAndroidAudioDocumentLocator(path)) {
            val location = decode(path)
            requireGrant(location.directory)
            val created = createExclusive(location, path)
            try {
                val descriptor = requireNotNull(contentResolver.openFileDescriptor(created, "rw")) { "Could not write audio document" }
                ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                    check(Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_SET) == 0L) { "Audio document is not seekable" }
                    check(Os.fstat(descriptor.fileDescriptor).st_size == 0L) { "New audio document is not empty" }
                    write(AudioByteWriter { bytes, size -> output.write(bytes, 0, size); count += size })
                    output.flush()
                    output.fd.sync()
                    check(Os.fstat(descriptor.fileDescriptor).st_size == count) { "Audio document length changed while writing" }
                }
                verifyCreated(location, created, path)
            } catch (failure: Throwable) {
                cleanupDocument(created, failure)
                throw failure
            }
        } else {
            requireOwnedName(File(path).name)
            val channel = try {
                FileChannel.open(File(path).toPath(), CREATE_NEW, WRITE)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                throw AudioStorageFileCollision(path)
            }
            try {
                channel.use {
                    val output = Channels.newOutputStream(it)
                    write(AudioByteWriter { bytes, size -> output.write(bytes, 0, size); count += size })
                    it.force(true)
                    check(it.size() == count) { "Audio file length changed while writing" }
                }
            } catch (failure: Throwable) {
                try { Files.deleteIfExists(File(path).toPath()) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        return count
    }

    private fun renameExclusive(source: String, destination: String) {
        if (isAndroidAudioDocumentLocator(source)) {
            val target = decode(destination)
            val original = requireNotNull(resolveDocument(source)) { "Temporary audio document disappeared" }
            if (directChild(target.directory, target.name, collisionPath = destination) != null) throw AudioStorageFileCollision(destination)
            val renamed = requireNotNull(DocumentsContract.renameDocument(contentResolver, original, target.name)) {
                "Could not rename audio document"
            }
            try { verifyCreated(target, renamed, destination) } catch (failure: Throwable) {
                cleanupDocument(renamed, failure)
                throw failure
            }
        } else {
            try {
                Files.move(File(source).toPath(), File(destination).toPath())
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                throw AudioStorageFileCollision(destination)
            }
        }
    }

    private fun createExclusive(location: Location, path: String): Uri {
        if (directChild(location.directory, location.name, collisionPath = path) != null) throw AudioStorageFileCollision(path)
        val created = requireNotNull(DocumentsContract.createDocument(contentResolver, location.directory, "application/octet-stream", location.name)) {
            "Could not create audio document"
        }
        try { verifyCreated(location, created, path) } catch (failure: Throwable) {
            cleanupDocument(created, failure)
            throw failure
        }
        return created
    }

    private fun verifyCreated(location: Location, created: Uri, path: String) {
        val actual = directChild(location.directory, location.name, collisionPath = path)
        if (actual?.uri != created || actual.mimeType == Document.MIME_TYPE_DIR) throw AudioStorageFileCollision(path)
    }

    private fun cleanupDocument(document: Uri, failure: Throwable) {
        try {
            check(DocumentsContract.deleteDocument(contentResolver, document)) { "Could not remove created audio document" }
        } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
    }

    private fun resolveDocument(path: String): Uri? {
        val location = decode(path)
        requireGrant(location.directory)
        requireDirectory(location.directory)
        return directChild(location.directory, location.name)?.also {
            check(it.mimeType != Document.MIME_TYPE_DIR) { "Audio document is a directory" }
        }?.uri
    }

    private fun requireGrant(directory: Uri) {
        val tree = DocumentsContract.buildTreeDocumentUri(requireNotNull(directory.authority), DocumentsContract.getTreeDocumentId(directory))
        check(contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission }) {
            "The audio folder no longer has a persisted read/write permission"
        }
    }

    private fun requireDirectory(uri: Uri) {
        requireGrant(uri)
        val cursor = requireNotNull(contentResolver.query(uri, arrayOf(Document.COLUMN_MIME_TYPE), null, null, null)) {
            "Could not query audio directory"
        }
        cursor.use {
            check(it.moveToFirst() && it.getString(0) == Document.MIME_TYPE_DIR && !it.moveToNext()) { "Audio folder is unavailable or is not a directory" }
        }
    }

    private fun directChild(directory: Uri, name: String, collisionPath: String? = null): Child? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(directory, DocumentsContract.getDocumentId(directory))
        val cursor = requireNotNull(contentResolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)) {
            "Could not query audio folder children"
        }
        return cursor.use {
            var found: Child? = null
            while (it.moveToNext()) {
                if (it.getString(1) != name) continue
                if (found != null) {
                    if (collisionPath != null) throw AudioStorageFileCollision(collisionPath)
                    error("Audio folder has ambiguous direct-child names")
                }
                found = Child(DocumentsContract.buildDocumentUriUsingTree(directory, it.getString(0)), it.getString(2))
            }
            found
        }
    }

    private data class Child(val uri: Uri, val mimeType: String)
    private data class Location(val directory: Uri, val name: String)

    private fun decode(path: String): Location {
        val uri = Uri.parse(path)
        require(uri.scheme == "navo-audio" && uri.authority == "document" && uri.query == null && uri.fragment == null)
        val segments = uri.pathSegments
        require(segments.size == 2)
        val token = segments[0]
        val bytes = Base64.getUrlDecoder().decode(token)
        require(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == token)
        val root = bytes.toString(Charsets.UTF_8)
        val directory = directoryUri(root)
        require(directory.toString() == root) { "Locator must identify the selected child document directory" }
        requireOwnedName(segments[1])
        require(path == filePath(root, segments[1])) { "Noncanonical audio document locator" }
        return Location(directory, segments[1])
    }

    private fun directoryUri(value: String): Uri {
        val uri = Uri.parse(value)
        require(uri.scheme == "content" && uri.authority != null && DocumentsContract.isTreeUri(uri) && uri.query == null && uri.fragment == null)
        val id = if (uri.pathSegments.size == 2) DocumentsContract.getTreeDocumentId(uri) else DocumentsContract.getDocumentId(uri)
        return DocumentsContract.buildDocumentUriUsingTree(uri, id)
    }

    private fun requireChildName(name: String) {
        require(name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name && '\u0000' !in name)
    }

    private fun requireOwnedName(name: String) {
        requireChildName(name)
        require(isNaviampOwnedAudioFileName(name)) { "Not a Navo-owned audio filename" }
    }
}

fun isAndroidAudioDocumentLocator(path: String): Boolean = path.startsWith("navo-audio:")

fun androidAudioFileUri(path: String): String =
    if (isAndroidAudioDocumentLocator(path)) path else File(path).toURI().toString()

/** A descriptor stays open until the last pread leaves this monitor; close is idempotent. */
class AndroidAudioDocumentSource internal constructor(private val descriptor: ParcelFileDescriptor) : PlaybackRandomAccessSource, CloseableAudioByteSource {
    private val monitor = Any()
    private var closed = false
    override val lengthBytes: Long

    init {
        try {
            val fd = descriptor.fileDescriptor
            val stat = Os.fstat(fd)
            check(OsConstants.S_ISREG(stat.st_mode) && stat.st_size >= 0L) { "Audio document has no seekable length" }
            check(Os.lseek(fd, 0, OsConstants.SEEK_CUR) >= 0L) { "Audio document is not seekable" }
            Os.pread(fd, ByteArray(1), 0, 1, 0)
            lengthBytes = stat.st_size
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }
    }

    override suspend fun read(offset: Long, count: Int): ByteArray = synchronized(monitor) {
        check(!closed) { "Audio document is closed" }
        require(offset in 0..lengthBytes && count >= 0)
        val size = minOf(count.toLong(), lengthBytes - offset).toInt()
        if (size == 0) return@synchronized byteArrayOf()
        val bytes = ByteArray(size)
        val read = Os.pread(descriptor.fileDescriptor, bytes, 0, size, offset)
        if (read == size) bytes else bytes.copyOf(read.coerceAtLeast(0))
    }

    override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int = synchronized(monitor) {
        check(!closed) { "Audio document is closed" }
        require(position >= 0L && offset >= 0 && count >= 0 && offset <= buffer.size - count)
        if (position >= lengthBytes || count == 0) return@synchronized 0
        Os.pread(descriptor.fileDescriptor, buffer, offset, minOf(count.toLong(), lengthBytes - position).toInt(), position)
    }

    override fun close() = synchronized(monitor) {
        if (!closed) {
            closed = true
            descriptor.close()
        }
    }
}
