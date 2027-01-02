package com.grayvines.roche.media

import androidx.collection.LruCache
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.reader.ParsedArticleDocument
import com.grayvines.roche.reader.toAndroid
import java.io.File
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import uniffi.roche_core.EpubException
import uniffi.roche_core.EpubPackage
import uniffi.roche_core.EpubResource
import uniffi.roche_core.EpubSearchMatch
import uniffi.roche_core_ffi.FfiEpubDocument
import uniffi.roche_core_ffi.epubIsValidFile

internal const val DEFAULT_EPUB_SEARCH_MAX_MATCHES = 50
private const val EPUB_CHAPTER_CACHE_CAPACITY = 4
internal val PREFERRED_EPUB_FILENAMES = listOf(SHARED_EPUB_FILENAME, DIRECT_EPUB_FILENAME)

internal sealed interface EpubOpenResult {
    data class Opened(val session: EpubDocumentSession) : EpubOpenResult

    data object EncryptedDrm : EpubOpenResult

    data object InvalidArchive : EpubOpenResult
}

internal data class CachedEpubCandidate(
    val file: File,
    val canonicalPath: String,
    val fingerprint: String,
)

internal data class RenderedEpubChapter(
    val spineIndex: Int,
    val title: String?,
    val document: ParsedArticleDocument,
    val readingMinutes: Int,
)

/**
 * Resolves cached on-disk EPUB archives under [cacheRoot], tracks live [EpubDocumentSession]
 * instances by canonical file path via weak references, and serves archive-resident raster images
 * to Coil without re-parsing the ZIP central directory when a reading session is already open.
 */
class EpubDocumentStore(val cacheRoot: File?) {
    private val activeSessions = ConcurrentHashMap<String, WeakReference<EpubDocumentSession>>()

    internal fun findCachedEpub(entryId: String): CachedEpubCandidate? =
        findCachedEpubFileForEntry(cacheRoot, entryId)?.let { file ->
            val canonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            val fingerprint = "${file.length()}_${file.lastModified()}"
            CachedEpubCandidate(
                file = file,
                canonicalPath = canonical,
                fingerprint = fingerprint,
            )
        }

    internal fun openSessionResult(candidate: CachedEpubCandidate): EpubOpenResult {
        val canonicalFile =
            resolveContainedFileInItemsDir(
                MediaStorageLayout(cacheRoot).itemsDir,
                File(candidate.canonicalPath),
            ) ?: return EpubOpenResult.InvalidArchive
        return runCatching { FfiEpubDocument.openFile(canonicalFile.path) }
            .fold(
                onSuccess = { doc ->
                    EpubOpenResult.Opened(
                        registerOpenSession(doc, canonicalFile.path, candidate.fingerprint)
                    )
                },
                onFailure = { err ->
                    if (err is EpubException.EncryptedDrm) {
                        EpubOpenResult.EncryptedDrm
                    } else {
                        EpubOpenResult.InvalidArchive
                    }
                },
            )
    }

    internal fun openSession(candidate: CachedEpubCandidate): EpubDocumentSession? =
        (openSessionResult(candidate) as? EpubOpenResult.Opened)?.session

    internal fun evictCachedEpub(entryId: String): Boolean {
        val layout = MediaStorageLayout(cacheRoot)
        val containedItemDir =
            layout.strictItemDir(entryId)?.let { rawDir ->
                resolveContainedDirInParent(layout.itemsDir, rawDir)
            } ?: return false
        val target =
            findCachedEpubFileForEntry(cacheRoot, entryId)
                ?: PREFERRED_EPUB_FILENAMES.map { name -> File(containedItemDir, name) }
                    .firstOrNull { file -> !Files.isSymbolicLink(file.toPath()) && file.isFile }
        val safeFile =
            target
                ?.takeUnless { Files.isSymbolicLink(it.toPath()) }
                ?.let { resolveContainedFileInDir(containedItemDir, it) }
                ?.let { resolveContainedFileInItemsDir(layout.itemsDir, it) }
        return if (safeFile != null) {
            activeSessions.remove(safeFile.path)
            runCatching { safeFile.delete() }.getOrDefault(false)
        } else {
            false
        }
    }

    internal fun readImageResource(canonicalPath: String, archivePath: String): EpubResource? {
        if (canonicalPath.isBlank() || archivePath.isBlank()) return null
        val contained =
            resolveContainedFileInItemsDir(
                MediaStorageLayout(cacheRoot).itemsDir,
                File(canonicalPath),
            )
        return contained?.let { safeFile ->
            readContainedImageResource(safeFile.path, archivePath)
        }
    }

    private fun registerOpenSession(
        doc: FfiEpubDocument,
        canonicalPath: String,
        fingerprint: String,
    ): EpubDocumentSession {
        var sessionRef: WeakReference<EpubDocumentSession>? = null
        val session =
            EpubDocumentSession(
                document = doc,
                canonicalPath = canonicalPath,
                fingerprint = fingerprint,
                onClosed = {
                    val ref = sessionRef
                    if (ref != null) {
                        activeSessions.remove(canonicalPath, ref)
                    }
                },
            )
        val ref = WeakReference(session)
        sessionRef = ref
        activeSessions[canonicalPath] = ref
        return session
    }

    private fun readContainedImageResource(
        safeCanonicalPath: String,
        archivePath: String,
    ): EpubResource? {
        val active = activeSessions[safeCanonicalPath]?.get()?.takeIf { !it.isClosed }
        val fromActive = active?.readImageResource(archivePath)
        val activeRemainedOpen = active != null && !active.isClosed
        return when {
            fromActive != null -> fromActive
            activeRemainedOpen -> null
            else -> readImageResourceShortLived(safeCanonicalPath, archivePath)
        }
    }

    private fun readImageResourceShortLived(
        canonicalPath: String,
        archivePath: String,
    ): EpubResource? = runCatching {
        FfiEpubDocument.openFile(canonicalPath).use { doc -> doc.readImageResource(archivePath) }
    }
        .getOrNull()
}

/**
 * Thread-safe wrapper around a native [FfiEpubDocument] handle. Serializes all native FFI calls and
 * [close] under an internal lock with an [AtomicBoolean] closed guard so concurrent chapter turns,
 * image reads, searches, and session teardown can never invoke a freed UniFFI handle.
 */
internal class EpubDocumentSession(
    private val document: FfiEpubDocument,
    val canonicalPath: String,
    val fingerprint: String,
    private val onClosed: () -> Unit = {},
) : AutoCloseable {
    private val ioLock = Any()
    private val closed = AtomicBoolean(false)
    private val chapterCache = LruCache<Int, RenderedEpubChapter>(EPUB_CHAPTER_CACHE_CAPACITY)
    private var cachedPackage: EpubPackage? = null
    private var cachedSpineWeights: List<Double>? = null

    val isClosed: Boolean
        get() = closed.get()

    fun loadPackage(): EpubPackage? {
        if (closed.get()) return null
        return synchronized(ioLock) {
            if (closed.get()) {
                null
            } else {
                cachedPackage
                    ?: runCatching { document.`package`() }.getOrNull()?.also { cachedPackage = it }
            }
        }
    }

    fun computeSpineWeights(): List<Double> {
        if (closed.get()) return emptyList()
        return synchronized(ioLock) {
            if (closed.get()) {
                emptyList()
            } else {
                cachedSpineWeights
                    ?: runCatching { document.computeSpineWeights().map { it.toDouble() } }
                        .getOrNull()
                        ?.also { cachedSpineWeights = it }
                    ?: emptyList()
            }
        }
    }

    fun renderChapter(spineIndex: Int): RenderedEpubChapter? {
        if (closed.get() || spineIndex < 0) return null
        val cached = synchronized(chapterCache) { chapterCache[spineIndex] }
        return cached ?: renderChapterUncached(spineIndex)
    }

    fun readImageResource(archivePath: String): EpubResource? {
        if (archivePath.isBlank()) return null
        return withOpenDocument { doc -> doc.readImageResource(archivePath) }
    }

    fun searchText(
        query: String,
        maxMatches: Int = DEFAULT_EPUB_SEARCH_MAX_MATCHES,
    ): List<EpubSearchMatch> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty() || maxMatches <= 0) return emptyList()
        return withOpenDocument { doc -> doc.searchText(cleanQuery, maxMatches.toUInt()) }.orEmpty()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(chapterCache) { chapterCache.evictAll() }
        runCatchingIgnoring { onClosed() }
        synchronized(ioLock) {
            cachedPackage = null
            cachedSpineWeights = null
            runCatchingIgnoring { document.close() }
        }
    }

    private fun renderChapterUncached(spineIndex: Int): RenderedEpubChapter? {
        val rendered = withOpenDocument { doc ->
            val blocks = doc.renderChapterBlocks(spineIndex.toUInt())
            RenderedEpubChapter(
                spineIndex = blocks.spineIndex.toInt(),
                title = blocks.title,
                document = blocks.document.toAndroid(),
                readingMinutes = blocks.readingMinutes?.toInt() ?: 0,
            )
        }
        if (rendered != null) {
            synchronized(chapterCache) {
                if (!closed.get()) {
                    chapterCache.put(spineIndex, rendered)
                }
            }
        }
        return rendered
    }

    private inline fun <T> withOpenDocument(block: (FfiEpubDocument) -> T): T? {
        if (closed.get()) return null
        return synchronized(ioLock) {
            if (closed.get()) {
                null
            } else {
                runCatching { block(document) }.getOrNull()
            }
        }
    }
}

internal fun resolveContainedFileInItemsDir(itemsDir: File?, candidate: File): File? =
    resolveContainedFileInDir(itemsDir, candidate)

internal fun resolveContainedFileInDir(parentDir: File?, candidate: File): File? {
    val root = parentDir ?: return null
    return runCatching {
        val canonicalParent = root.canonicalFile
        val canonicalFile = candidate.canonicalFile
        val prefix = canonicalParent.path.trimEnd(File.separatorChar) + File.separator
        canonicalFile.takeIf { it.path.startsWith(prefix) && it.isFile }
    }
        .getOrNull()
}

internal fun resolveContainedDirInParent(parentDir: File?, candidateDir: File): File? {
    val root = parentDir ?: return null
    return runCatching {
        val canonicalParent = root.canonicalFile
        val canonicalChild = candidateDir.canonicalFile
        val prefix = canonicalParent.path.trimEnd(File.separatorChar) + File.separator
        canonicalChild.takeIf { it.path.startsWith(prefix) && it.isDirectory }
    }
        .getOrNull()
}

internal fun findCachedEpubFileForEntry(cacheRoot: File?, entryId: String): File? {
    val layout = MediaStorageLayout(cacheRoot)
    val containedItemDir =
        layout.strictItemDir(entryId)?.let { rawDir ->
            resolveContainedDirInParent(layout.itemsDir, rawDir)
        } ?: return null
    val preferred =
        PREFERRED_EPUB_FILENAMES.mapNotNull { name ->
                resolveContainedFileInDir(containedItemDir, File(containedItemDir, name))
            }
            .firstOrNull(::isValidCachedEpubFile)
    return preferred ?: findFallbackEpubInItemDir(containedItemDir)
}

internal fun isValidCachedEpubFile(file: File): Boolean =
    file.isFile &&
        file.length() > 0L &&
        runCatching { epubIsValidFile(file.absolutePath) }.getOrDefault(false)

private fun findFallbackEpubInItemDir(containedItemDir: File): File? =
    containedItemDir
        .listFiles()
        .orEmpty()
        .filter { file ->
            !file.name.endsWith(MEDIA_TMP_SUFFIX, ignoreCase = true) &&
                file.name !in PREFERRED_EPUB_FILENAMES
        }
        .mapNotNull { file -> resolveContainedFileInDir(containedItemDir, file) }
        .firstOrNull(::isValidCachedEpubFile)
