package net.cumba.corej.rest.session;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import net.cumba.corej.rest.config.CorejProperties;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * In-memory registry of upload sessions. Each session owns a private staging directory under a
 * configurable base ({@code corej.sessions.dir}, or a fresh OS temp dir when unset). Deletion is
 * vetoed while the session has in-flight runs, consulted through an optional
 * {@link SessionRunGuard} (absent in Phase 2, supplied by the run registry later).
 */
@Component
public class SessionRegistry
{

    private static final Logger LOG = LoggerFactory.getLogger(SessionRegistry.class);

    /** Maximum length of a session display name. */
    static final int MAX_NAME_LENGTH = 200;

    /**
     * Prefix of an upload's staging file in the base directory (RB8 1). Never a manifest, so the
     * reload ignores it; one a crash left behind is removed at start-up.
     */
    static final String STAGING_PREFIX = ".incoming-";

    /** Suffix of an upload's staging file. */
    static final String STAGING_SUFFIX = ".part";

    private final CorejProperties properties;

    private final ObjectProvider<SessionRunGuard> runGuard;

    private final JsonMapper mapper = JsonMapper.builder().build();

    private final ConcurrentMap<String, Session> sessions = new ConcurrentHashMap<>();

    // volatile as in ReportStore: written once at @PostConstruct, read by request threads (the
    // per-session monitor of withSessionLocked made SpotBugs see the class as shared, rightly)
    private volatile Path baseDir;

    private volatile boolean baseDirIsTemp;

    /**
     * Spring constructor; stores the collaborators and validates nothing. The staging base
     * directory is resolved, and persisted sessions are reloaded, at {@code @PostConstruct}.
     *
     * @param properties
     *            the service configuration (session directory, upload limits, rehydration switch)
     * @param runGuard
     *            every {@link SessionRunGuard} bean, consulted lazily on deletion; with none,
     *            deletion is never vetoed
     */
    public SessionRegistry(CorejProperties properties, ObjectProvider<SessionRunGuard> runGuard)
    {
        this.properties = properties;
        this.runGuard = runGuard;
    }


    @PostConstruct
    void init() throws IOException
    {
        String configured = properties.getSessions().getDir();
        if (configured != null && !configured.isBlank())
        {
            baseDir = Path.of(configured);
            Files.createDirectories(baseDir);
            baseDirIsTemp = false;
        }
        else
        {
            baseDir = Files.createTempDirectory("corej-sessions");
            baseDirIsTemp = true;
        }
        LOG.info("Session staging base directory: {}", baseDir);
        removeLeftoverStagingFiles();
        // A temp base dir is always freshly created, so there is nothing to rehydrate.
        if (!baseDirIsTemp && properties.getPersistence().isRehydrateOnStartup())
        {
            reload();
        }
    }


    /**
     * Rebuild sessions from their sibling {@code *.session.json} manifests under {@link #baseDir}.
     */
    private void reload()
    {
        try (var entries = Files.list(baseDir))
        {
            entries.filter(SessionRegistry::isManifest).forEach(this::reloadOne);
        }
        catch (IOException e)
        {
            LOG.warn("Failed to scan {} for session manifests", baseDir, e);
        }
        if (!sessions.isEmpty())
        {
            LOG.info("Rehydrated {} session(s) from {}", sessions.size(), baseDir);
        }
    }


    /**
     * Removes the staging files of uploads a crash interrupted: the service owns its sessions
     * directory (the reload takes every manifest in it), so no other process is writing one.
     */
    private void removeLeftoverStagingFiles()
    {
        try (var entries = Files.list(baseDir))
        {
            entries.filter(SessionRegistry::isStagingFile).forEach(p ->
            {
                try
                {
                    Files.deleteIfExists(p);
                }
                catch (IOException e)
                {
                    LOG.warn("Failed to remove the interrupted upload {}", p, e);
                }
            });
        }
        catch (IOException e)
        {
            LOG.warn("Failed to scan {} for interrupted uploads", baseDir, e);
        }
    }


    private static boolean isStagingFile(Path path)
    {
        Path name = path.getFileName();
        return name != null && name.toString().startsWith(STAGING_PREFIX)
                && name.toString().endsWith(STAGING_SUFFIX);
    }


    private static boolean isManifest(Path path)
    {
        Path name = path.getFileName();
        return name != null && name.toString().endsWith(".session.json");
    }


    private void reloadOne(Path manifestPath)
    {
        try
        {
            SessionManifest manifest = mapper.readValue(
                    Files.readString(manifestPath, StandardCharsets.UTF_8), SessionManifest.class);
            Path dir = baseDir.resolve(manifest.id());
            if (!Files.isDirectory(dir))
            {
                LOG.warn("Dropping session manifest {}: staging directory is missing",
                        manifest.id());
                Files.deleteIfExists(manifestPath);
                return;
            }
            List<Session.FileEntry> entries = new ArrayList<>(manifest.files().size());
            for (SessionManifest.FileRecord fr : manifest.files())
            {
                Path filePath = dir.resolve(fr.filename());
                if (!Files.isRegularFile(filePath))
                {
                    LOG.warn("Session {}: staged file {} missing on disk; dropping from manifest",
                            manifest.id(), fr.filename());
                    continue;
                }
                entries.add(new Session.FileEntry(fr.filename(), filePath, fr.size(),
                        Instant.parse(fr.uploadedAt()), fr.sha256()));
            }
            Session session = Session.restore(manifest.id(), dir, manifest.name(),
                    Instant.parse(manifest.createdAt()), entries);
            sessions.put(manifest.id(), session);
            // If files vanished under us, rewrite the manifest so it stays consistent with disk.
            if (entries.size() != manifest.files().size())
            {
                writeManifest(session);
            }
        }
        catch (IOException | RuntimeException e)
        {
            LOG.warn("Failed to reload session manifest {}", manifestPath, e);
        }
    }


    private Path manifestFor(String sessionId)
    {
        return baseDir.resolve(sessionId + ".session.json");
    }


    /**
     * Write {@code content} to {@code target} via a sibling {@code .tmp} file and an atomic move,
     * so a crash mid-write never leaves a half-written manifest (which would drop the session on
     * reload). The {@code .tmp} sibling is ignored by the manifest scan.
     */
    private static void writeAtomically(Path target, String content) throws IOException
    {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try
        {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
        }
        catch (AtomicMoveNotSupportedException e)
        {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }


    /** Persist (or refresh) a session's manifest. Best-effort: failures are logged, not thrown. */
    private void writeManifest(Session session)
    {
        List<SessionManifest.FileRecord> files = session.files().stream()
                .map(f -> new SessionManifest.FileRecord(f.filename(), f.size(),
                        f.uploadedAt().toString(), f.sha256()))
                .toList();
        try
        {
            String json = mapper.writeValueAsString(new SessionManifest(session.id(),
                    session.name(), session.createdAt().toString(), files));
            writeAtomically(manifestFor(session.id()), json);
        }
        catch (IOException | RuntimeException e)
        {
            LOG.warn("Failed to persist session manifest for {}", session.id(), e);
        }
    }


    /** Create a new unnamed session with a fresh id and an empty staging directory. */
    public Session create()
    {
        return create(null);
    }


    /**
     * Create a new session with a fresh id, an empty staging directory and an optional display name
     * (blank/null leaves it unnamed).
     *
     * @throws InvalidSessionNameException
     *             the name is too long or carries control characters
     */
    public Session create(@Nullable String name)
    {
        String normalized = normalizeName(name);
        String id = UUID.randomUUID().toString();
        try
        {
            Path dir = Files.createDirectories(baseDir.resolve(id));
            Session session = new Session(id, dir, normalized);
            sessions.put(id, session);
            writeManifest(session);
            return session;
        }
        catch (IOException e)
        {
            throw new UncheckedIOException("Failed to create session directory for " + id, e);
        }
    }


    /**
     * Set or clear a session's display name (blank/null clears it) and refresh its manifest.
     * Touches only metadata, so it is not gated by in-flight runs.
     *
     * @throws SessionNotFoundException
     *             unknown session
     * @throws InvalidSessionNameException
     *             the name is too long or carries control characters
     */
    public Session rename(String sessionId, @Nullable String name)
    {
        // under the session's lock: a rename racing a delete must not write the manifest back
        return withSessionLocked(sessionId, session ->
        {
            session.setName(normalizeName(name));
            writeManifest(session);
            return session;
        });
    }


    /** Current name of a session, or {@code null} if it is unnamed or unknown (non-throwing). */
    public @Nullable String findName(String sessionId)
    {
        Session session = sessions.get(sessionId);
        return session == null ? null : session.name();
    }


    /**
     * Normalise a session name: a blank/null name becomes {@code null} (unnamed); otherwise it is
     * trimmed and validated for length and control characters.
     */
    private static @Nullable String normalizeName(@Nullable String name)
    {
        if (name == null || name.isBlank())
        {
            return null;
        }
        String trimmed = name.trim();
        if (trimmed.length() > MAX_NAME_LENGTH)
        {
            throw new InvalidSessionNameException(
                    "must be at most " + MAX_NAME_LENGTH + " characters");
        }
        if (trimmed.chars().anyMatch(c -> c < 0x20 || c == 0x7f))
        {
            throw new InvalidSessionNameException("must not contain control characters");
        }
        return trimmed;
    }


    /**
     * Every live session.
     *
     * @return a live view, not a copy: it reflects later creations and deletions and is safe to
     *         iterate concurrently with them
     */
    public Collection<Session> all()
    {
        return sessions.values();
    }


    /**
     * Returns the live session with the given id.
     *
     * @throws SessionNotFoundException
     *             if the id is unknown.
     */
    public Session get(String sessionId)
    {
        Session session = sessions.get(sessionId);
        if (session == null)
        {
            throw new SessionNotFoundException(sessionId);
        }
        return session;
    }


    /**
     * Add an uploaded file to a session under a bare {@code filename}. The content streams, with no
     * lock held, into a staging file in the base directory (its SHA-256 computed on the way); only
     * the move into the session and the manifest refresh run under the session's lock (see
     * {@link #withSessionLocked}). So a slow upload or URL download never holds up the session's
     * delete, file deletion, rename or run start, nor a second upload into it (RB8 1: a second URL
     * fetch, its stall watchdog armed, used to wait out the first one's whole body and fail as
     * "stalled"). A delete that lands mid-upload removes the session at once; the upload then finds
     * it gone under the lock, removes its staging file and fails with
     * {@link SessionNotFoundException} — it never writes the manifest of a deleted session back.
     * The name is reserved before the content is read ({@link Session#reserve}): a name already
     * staged, or being staged by another upload, is refused at once, so of two concurrent uploads
     * of one name exactly one streams its body and wins.
     *
     * @throws SessionNotFoundException
     *             unknown session, or one deleted while the content streamed
     * @throws InvalidFilenameException
     *             blank name or one carrying a path component
     * @throws DuplicateFileException
     *             the name already exists in the session
     */
    public Session.FileEntry addFile(String sessionId, String filename, InputStream content)
        throws IOException
    {
        Session target = get(sessionId);
        String bare = validateFilename(filename);
        // the name is this upload's from here until it is committed or given up: a second upload
        // of it fails now, before its body is read (RB8 review M1)
        target.reserve(bare);
        try
        {
            Instant uploadedAt = Instant.now();
            Staged staged = stage(content);
            try
            {
                return withSessionLocked(sessionId, session ->
                {
                    Session.FileEntry entry = session.commitFile(bare, staged.path(), staged.size(),
                            uploadedAt, staged.sha256());
                    // Refresh the manifest only after the file is in place, so a failed move
                    // never rewrites it.
                    writeManifest(session);
                    return entry;
                });
            }
            finally
            {
                // gone after a successful move; otherwise the staged copy is the only trace left
                deleteStagingFile(staged.path());
            }
        }
        finally
        {
            target.release(bare);
        }
    }


    private static void deleteStagingFile(Path aFile)
    {
        try
        {
            Files.deleteIfExists(aFile);
        }
        catch (IOException e)
        {
            LOG.warn("Failed to remove the staging file {}", aFile, e);
        }
    }

    /** An upload's content written to its staging file, with its size and SHA-256. */
    private record Staged(Path path, long size, String sha256)
    {
    }

    /**
     * Streams {@code content} into a fresh staging file in the base directory, hashing it on the
     * way; the partial file is removed when the copy fails (a size cap, a stall, a reset).
     */
    private Staged stage(InputStream content) throws IOException
    {
        MessageDigest digest;
        try
        {
            digest = MessageDigest.getInstance("SHA-256");
        }
        catch (NoSuchAlgorithmException e)
        {
            throw new IOException("SHA-256 algorithm not available", e);
        }
        Path file = Files.createTempFile(baseDir, STAGING_PREFIX, STAGING_SUFFIX);
        try
        {
            long size;
            try (DigestInputStream digesting = new DigestInputStream(content, digest))
            {
                size = Files.copy(digesting, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return new Staged(file, size, HexFormat.of().formatHex(digest.digest()));
        }
        catch (IOException | RuntimeException e)
        {
            try
            {
                Files.deleteIfExists(file);
            }
            catch (IOException cleanup)
            {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    /**
     * An action on a live session.
     *
     * @param <T>
     *            what the action answers
     * @param <X>
     *            the checked exception it may throw
     */
    @FunctionalInterface
    public interface SessionAction<T, X extends Exception>
    {

        /**
         * Runs the action on the session while its lock is held.
         *
         * @param session
         *            the live session
         * @return the action's result
         * @throws X
         *             when the action fails
         */
        T apply(Session session) throws X;
    }

    /**
     * Runs {@code action} on the live session under the session's lock (RS15). Starting a run,
     * adding a file, renaming, and deleting the session or its files take this lock, so the
     * in-flight check of a delete and its removal are never split by a run start, and no upload or
     * rename writes the manifest of a session a delete removed: the other side either completes
     * first or waits and finds the session gone.
     *
     * @throws SessionNotFoundException
     *             unknown session, or one deleted while this call waited for the lock
     */
    public <T, X extends Exception> T withSessionLocked(String sessionId,
            SessionAction<T, X> action)
        throws X
    {
        Session session = get(sessionId);
        synchronized (session.lifecycleLock())
        {
            if (sessions.get(sessionId) != session)
            {
                throw new SessionNotFoundException(sessionId);
            }
            return action.apply(session);
        }
    }

    /**
     * An action on a live session that answers nothing.
     *
     * @param <X>
     *            the checked exception it may throw
     */
    @FunctionalInterface
    public interface SessionTask<X extends Exception>
    {

        /**
         * Runs the task on the session while its lock is held.
         *
         * @param session
         *            the live session
         * @throws X
         *             when the task fails
         */
        void run(Session session) throws X;
    }

    /**
     * {@link #withSessionLocked} for a task that answers nothing.
     *
     * @throws SessionNotFoundException
     *             unknown session, or one deleted while this call waited for the lock
     */
    public <X extends Exception> void runWithSessionLocked(String sessionId, SessionTask<X> task)
        throws X
    {
        withSessionLocked(sessionId, session ->
        {
            task.run(session);
            return session;
        });
    }


    /**
     * Delete a session and its staging directory.
     *
     * @throws SessionNotFoundException
     *             unknown session
     * @throws SessionBusyException
     *             the session still has {@code PENDING}/{@code RUNNING} runs
     */
    public void delete(String sessionId)
    {
        runWithSessionLocked(sessionId, session ->
        {
            ensureNoInFlightRuns(sessionId);
            sessions.remove(sessionId);
            deleteRecursively(session.directory());
            try
            {
                Files.deleteIfExists(manifestFor(sessionId));
            }
            catch (IOException e)
            {
                LOG.warn("Failed to delete session manifest for {}", sessionId, e);
            }
        });
    }


    /**
     * Delete one staged file from a session and refresh its manifest.
     *
     * @throws SessionNotFoundException
     *             unknown session
     * @throws SessionBusyException
     *             the session still has {@code PENDING}/{@code RUNNING} runs
     * @throws InvalidFilenameException
     *             blank name or one carrying a path component
     * @throws SessionFileNotFoundException
     *             no file with that name exists in the session
     */
    public void deleteFile(String sessionId, String filename) throws IOException
    {
        runWithSessionLocked(sessionId, session ->
        {
            ensureNoInFlightRuns(sessionId);
            String bare = validateFilename(filename);
            if (!session.removeFile(bare))
            {
                throw new SessionFileNotFoundException(sessionId, bare);
            }
            writeManifest(session);
        });
    }


    /**
     * Resolve the on-disk path of a staged file (read-only; does not touch run state).
     *
     * @throws SessionNotFoundException
     *             unknown session
     * @throws InvalidFilenameException
     *             blank name or one carrying a path component
     * @throws SessionFileNotFoundException
     *             no file with that name exists in the session
     */
    public Path filePath(String sessionId, String filename)
    {
        Session session = get(sessionId);
        String bare = validateFilename(filename);
        return session.files().stream().filter(f -> f.filename().equals(bare))
                .map(Session.FileEntry::path).findFirst()
                .orElseThrow(() -> new SessionFileNotFoundException(sessionId, bare));
    }


    /**
     * Delete every staged file from a session (the session itself remains) and refresh its
     * manifest.
     *
     * @return the number of files removed.
     * @throws SessionNotFoundException
     *             unknown session
     * @throws SessionBusyException
     *             the session still has {@code PENDING}/{@code RUNNING} runs
     */
    public int deleteAllFiles(String sessionId) throws IOException
    {
        return withSessionLocked(sessionId, session ->
        {
            ensureNoInFlightRuns(sessionId);
            int removed;
            try
            {
                removed = session.clearFiles();
            }
            catch (IOException e)
            {
                // RS16: the files removed before the failure are gone from disk and memory —
                // the manifest must say so too, or a restart revives them
                writeManifest(session);
                throw e;
            }
            writeManifest(session);
            return removed;
        });
    }


    private void ensureNoInFlightRuns(String sessionId)
    {
        if (runGuard.stream().anyMatch(g -> g.hasInFlightRuns(sessionId)))
        {
            throw new SessionBusyException(sessionId);
        }
    }


    private static String validateFilename(String filename)
    {
        // F-rest-04: the rule itself lives in SessionFilenames, shared with the check-run side.
        String violation = SessionFilenames.violation(filename);
        if (violation != null)
        {
            throw new InvalidFilenameException(String.valueOf(filename), violation);
        }
        return filename;
    }


    private static void deleteRecursively(Path dir)
    {
        if (!Files.exists(dir))
        {
            return;
        }
        try (var paths = Files.walk(dir))
        {
            paths.sorted(Comparator.reverseOrder()).forEach(p ->
            {
                try
                {
                    Files.deleteIfExists(p);
                }
                catch (IOException e)
                {
                    LOG.warn("Failed to delete {}", p, e);
                }
            });
        }
        catch (IOException e)
        {
            LOG.warn("Failed to walk {} for deletion", dir, e);
        }
    }


    @PreDestroy
    void shutdown()
    {
        // Persistent staging dirs (and their manifests) are intentionally left in place so sessions
        // survive a restart; only a temp base dir — always freshly allocated at startup — is wiped.
        sessions.clear();
        if (baseDirIsTemp && baseDir != null)
        {
            deleteRecursively(baseDir);
        }
    }
}
