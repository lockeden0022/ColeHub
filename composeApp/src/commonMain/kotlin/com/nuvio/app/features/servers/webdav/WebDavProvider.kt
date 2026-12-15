package com.nuvio.app.features.servers.webdav

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.servers.ServerCandidate
import com.nuvio.app.features.servers.ServerCapability
import com.nuvio.app.features.servers.ServerEpisode
import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerIndexEntry
import com.nuvio.app.features.servers.ServerItemDetails
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerLibrary
import com.nuvio.app.features.servers.ServerMediaKind
import com.nuvio.app.features.servers.ServerPage
import com.nuvio.app.features.servers.ServerPlayMethod
import com.nuvio.app.features.servers.ServerPlaybackRequest
import com.nuvio.app.features.servers.ServerPlaybackSession
import com.nuvio.app.features.servers.ServerProvider
import com.nuvio.app.features.servers.ServerSession
import com.nuvio.app.features.servers.ServerSignIn
import com.nuvio.app.features.servers.ServerTitle
import com.nuvio.app.features.servers.ServerTitleQuery
import com.nuvio.app.features.tracking.TrackingExternalIds
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock

/**
 * WebDAV shares as media libraries. The share is plain files, so titles come out of the
 * file and folder names (`Name (Year)` folders or scene-style file names) and matching
 * against the catalog is by normalized title + year — there are no external ids on a share.
 *
 * itemId is the share-relative decoded path, no leading slash:
 *   series  -> `Series/Tây Du Ký (1996)`
 *   episode -> `Series/Tây Du Ký (1996)/Season 01/Tây Du Ký - S01E01.mp4`
 *   movie   -> `Movies/Name (2024)` or `Movies/Name.2024.1080p.mkv`
 */
internal class WebDavProvider : ServerProvider {
    override val id: String = ID
    override val displayName: String = "WebDAV"
    override val minimumVersion: String = ""
    override val capabilities: Set<ServerCapability> = setOf(
        // No external ids exist on a share, but claiming lookup participation lets the
        // catalog matcher call lookupTitle, where we match by title + year instead.
        ServerCapability.EXTERNAL_ID_LOOKUP,
    )

    private val scanCacheLock = SynchronizedObject()
    private val scanCache = mutableMapOf<String, Pair<Long, List<WebDavIndexItem>>>()

    // -- Sign-in ---------------------------------------------------------------

    override suspend fun signIn(address: String, username: String, password: String): ServerSignIn {
        val root = normalizeAddress(address)
        val client = WebDavClient(root, username, password)
        client.probe()
        return ServerSignIn(
            address = root,
            serverName = "WebDAV",
            serverId = hostOf(root),
            userId = username,
            userName = username,
            token = tokenOf(username, password),
        )
    }

    // -- Libraries -------------------------------------------------------------

    override suspend fun libraries(session: ServerSession): List<ServerLibrary> {
        val client = client(session)
        val entries = client.list("")
        return entries.filter { it.isCollection }.map { entry ->
            ServerLibrary(
                id = relativePath(client, entry.path),
                name = entry.name,
                kind = guessKind(entry.name),
            )
        }
    }

    override suspend fun libraryPage(
        session: ServerSession,
        library: ServerLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerTitle> {
        val items = scanLibrary(session, library.id)
        val page = items.drop(start).take(limit)
        return ServerPage(
            items = page.map { item -> ServerTitle(preview = previewOf(session, item)) },
            totalCount = items.size,
        )
    }

    // -- Details ---------------------------------------------------------------

    override suspend fun details(session: ServerSession, itemId: String): ServerItemDetails {
        val client = client(session)
        val index = scanAll(session)
        val item = index.firstOrNull { it.itemId == itemId }
        val kind = item?.kind ?: ServerMediaKind.MOVIE
        val parsed = item?.parsed ?: WebDavFileNameParser.parseTitleYear(itemId.substringAfterLast('/'))

        val videos = if (kind == ServerMediaKind.SERIES) {
            episodeFiles(client, itemId).map { episode ->
                MetaVideo(
                    id = ServerItemRef(session.connection.id, episode.itemId).encode(),
                    title = episode.fileName,
                    season = episode.season,
                    episode = episode.episode,
                )
            }
        } else {
            emptyList()
        }

        val meta = MetaDetails(
            id = ServerItemRef(session.connection.id, itemId).encode(),
            type = kind.contentType,
            name = parsed.title,
            releaseInfo = parsed.year?.toString(),
            videos = videos,
        )
        return ServerItemDetails(meta = meta, externalIds = TrackingExternalIds())
    }

    // -- Candidates / playback ---------------------------------------------------

    override suspend fun candidates(session: ServerSession, itemId: String): List<ServerCandidate> {
        val client = client(session)
        val files: List<WebDavEpisodeFile> = when {
            itemId.substringAfterLast('.').lowercase() in WebDavFileNameParser.videoExtensions -> {
                // Episode or direct movie file: offer variant copies of the same video too.
                val folder = itemId.substringBeforeLast('/', "")
                val base = itemId.substringAfterLast('/')
                val episode = WebDavFileNameParser.parseEpisode(base)
                val siblings = if (episode != null && folder.isNotBlank()) {
                    episodeFiles(client, folder.substringBeforeLast('/').takeIf { it.isNotBlank() } ?: folder)
                        .filter { it.season == episode.season && it.episode == episode.episode }
                } else {
                    emptyList()
                }
                val self = listOf(
                    WebDavEpisodeFile(itemId, base, episode?.season, episode?.episode, sizeOf(client, itemId)),
                )
                (self + siblings).distinctBy { it.itemId }
            }
            else -> {
                // Movie folder or series folder: every video inside, one level of season folders deep.
                videoFilesIn(client, itemId)
            }
        }
        return files.map { file ->
            ServerCandidate(
                target = com.nuvio.app.features.servers.ServerPlaybackTarget(
                    item = ServerItemRef(session.connection.id, file.itemId),
                    mediaSourceId = null,
                ),
                title = file.fileName,
                description = null,
                filename = file.fileName,
                sizeBytes = file.sizeBytes,
            )
        }
    }

    override suspend fun preparePlayback(session: ServerSession, request: ServerPlaybackRequest): ServerPlaybackSession {
        val client = client(session)
        val path = request.target.item.itemId
        return ServerPlaybackSession(
            target = request.target,
            mediaSourceId = path,
            url = client.urlForPath(client.rootPath.trimEnd('/') + "/" + path),
            headers = client.authorizationHeader(),
            subtitles = emptyList(),
            playSessionId = null,
            playMethod = ServerPlayMethod.DIRECT_PLAY,
        )
    }

    // -- Catalog matching --------------------------------------------------------

    override suspend fun lookupTitle(
        session: ServerSession,
        library: ServerLibrary,
        query: ServerTitleQuery,
    ): List<ServerIndexEntry> {
        val items = scanLibrary(session, library.id)
        val candidates = listOfNotNull(query.name, query.originalName)
        return items.filter { item ->
            val yearOk = query.year == null || item.parsed.year == null ||
                kotlin.math.abs(query.year - item.parsed.year) <= 1
            yearOk && candidates.any { WebDavFileNameParser.titlesMatch(it, item.parsed.title) }
        }.map { item ->
            ServerIndexEntry(itemId = item.itemId, ids = query.ids, year = item.parsed.year)
        }
    }

    override suspend fun findEpisode(
        session: ServerSession,
        seriesItemId: String,
        season: Int,
        episode: Int,
    ): ServerEpisode? {
        val client = client(session)
        return episodeFiles(client, seriesItemId)
            .firstOrNull { it.season == season && it.episode == episode }
            ?.let { ServerEpisode(itemId = it.itemId, premiereDate = null) }
    }

    // -- Internals ---------------------------------------------------------------

    private data class WebDavIndexItem(
        val itemId: String,
        val kind: ServerMediaKind,
        val parsed: WebDavFileNameParser.ParsedTitle,
    )

    private data class WebDavEpisodeFile(
        val itemId: String,
        val fileName: String,
        val season: Int?,
        val episode: Int?,
        val sizeBytes: Long?,
    )

    private fun client(session: ServerSession): WebDavClient {
        val decoded = credentialsOf(session.token)
        return WebDavClient(session.connection.address, decoded.first, decoded.second)
    }

    private fun relativePath(client: WebDavClient, absolutePath: String): String {
        val root = client.rootPath.trimEnd('/')
        val clean = absolutePath.trimEnd('/')
        return if (clean.startsWith(root)) clean.removePrefix(root).trimStart('/') else clean.trimStart('/')
    }

    private fun guessKind(name: String): ServerMediaKind {
        val normalized = WebDavFileNameParser.normalizeTitle(name)
        return when {
            normalized.contains("movie") || normalized.contains("film") || normalized.contains("phim le") -> ServerMediaKind.MOVIE
            normalized.contains("series") || normalized.contains("tv") || normalized.contains("show") ||
                normalized.contains("anime") || normalized.contains("phim bo") -> ServerMediaKind.SERIES
            else -> ServerMediaKind.MIXED
        }
    }

    /** One-level scan of a library folder, cached briefly — titles don't change often. */
    private suspend fun scanLibrary(session: ServerSession, libraryId: String): List<WebDavIndexItem> {
        val key = session.connection.id + "|" + libraryId
        val now = Clock.System.now().toEpochMilliseconds()
        val cached = synchronized(scanCacheLock) {
            scanCache[key]?.takeIf { now - it.first < SCAN_TTL_MS }?.second
        }
        if (cached != null) return cached
        val client = client(session)
        val entries = client.list(libraryId)
        val libraryKind = session.connection.libraries.firstOrNull { it.id == libraryId }?.kind ?: ServerMediaKind.MIXED
        val items = mutableListOf<WebDavIndexItem>()
        for (entry in entries) {
            val path = relativePath(client, entry.path)
            if (entry.isCollection) {
                val kind = if (libraryKind == ServerMediaKind.MOVIE) ServerMediaKind.MOVIE else ServerMediaKind.SERIES
                items += WebDavIndexItem(path, kind, WebDavFileNameParser.parseTitleYear(entry.name))
            } else if (WebDavFileNameParser.isVideo(entry.name)) {
                val kind = if (libraryKind == ServerMediaKind.SERIES) ServerMediaKind.SERIES else ServerMediaKind.MOVIE
                items += WebDavIndexItem(path, kind, WebDavFileNameParser.parseTitleYear(entry.name))
            }
        }
        synchronized(scanCacheLock) { scanCache[key] = now to items }
        return items
    }

    private suspend fun scanAll(session: ServerSession): List<WebDavIndexItem> =
        session.connection.selectedLibraries.flatMap { scanLibrary(session, it.id) }

    /** Every episode video file of a series folder, descending into season folders. */
    private suspend fun episodeFiles(client: WebDavClient, seriesPath: String): List<WebDavEpisodeFile> {
        val out = mutableListOf<WebDavEpisodeFile>()
        val top = try { client.list(seriesPath) } catch (error: ServerException) { return out }
        for (entry in top) {
            val path = relativePath(client, entry.path)
            if (entry.isCollection) {
                val seasonHint = WebDavFileNameParser.parseSeasonFolder(entry.name)
                val inner = try { client.list(path) } catch (error: ServerException) { continue }
                for (file in inner) {
                    if (!file.isCollection && WebDavFileNameParser.isVideo(file.name)) {
                        val parsed = WebDavFileNameParser.parseEpisode(file.name)
                        out += WebDavEpisodeFile(
                            itemId = relativePath(client, file.path),
                            fileName = file.name,
                            season = parsed?.season ?: seasonHint,
                            episode = parsed?.episode,
                            sizeBytes = file.sizeBytes,
                        )
                    }
                }
            } else if (WebDavFileNameParser.isVideo(entry.name)) {
                val parsed = WebDavFileNameParser.parseEpisode(entry.name)
                out += WebDavEpisodeFile(
                    itemId = path,
                    fileName = entry.name,
                    season = parsed?.season,
                    episode = parsed?.episode,
                    sizeBytes = entry.sizeBytes,
                )
            }
        }
        return out
    }

    /** Video files directly usable as candidates for a folder item (movie folder). */
    private suspend fun videoFilesIn(client: WebDavClient, path: String): List<WebDavEpisodeFile> {
        val top = try { client.list(path) } catch (error: ServerException) { return emptyList() }
        val direct = top.filter { !it.isCollection && WebDavFileNameParser.isVideo(it.name) }
        if (direct.isNotEmpty()) {
            return direct.map {
                WebDavEpisodeFile(relativePath(client, it.path), it.name, null, null, it.sizeBytes)
            }
        }
        // Series folder picked as a candidate target — gather episodes one level deep.
        return episodeFiles(client, path)
    }

    private suspend fun sizeOf(client: WebDavClient, itemId: String): Long? = null

    private fun previewOf(session: ServerSession, item: WebDavIndexItem): MetaPreview =
        MetaPreview(
            id = ServerItemRef(session.connection.id, item.itemId).encode(),
            type = item.kind.contentType,
            name = item.parsed.title,
            releaseInfo = item.parsed.year?.toString(),
        )

    companion object {
        const val ID = "webdav"
        private const val SCAN_TTL_MS = 5 * 60 * 1000L

        fun normalizeAddress(typed: String): String {
            var address = typed.trim()
            if (!address.contains("://")) address = "https://$address"
            return address.trimEnd('/')
        }

        private fun hostOf(url: String): String {
            val schemeEnd = url.indexOf("://") + 3
            return url.substring(schemeEnd).substringBefore('/')
        }

        @OptIn(ExperimentalEncodingApi::class)
        fun tokenOf(username: String, password: String): String =
            Base64.encode("$username:$password".encodeToByteArray())

        @OptIn(ExperimentalEncodingApi::class)
        fun credentialsOf(token: String): Pair<String, String> {
            val decoded = Base64.decode(token).decodeToString()
            return decoded.substringBefore(':') to decoded.substringAfter(':', "")
        }
    }
}
