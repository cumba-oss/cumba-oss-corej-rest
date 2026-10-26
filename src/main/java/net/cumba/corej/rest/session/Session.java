package net.cumba.corej.rest.session;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.jspecify.annotations.Nullable;

/**
 * One upload session: an id, a private staging directory, and the set of files uploaded into it.
 * Files are keyed by their (bare) name; a name may be added at most once. Thread-safe: the file set
 * changes only under the session's lock ({@link SessionRegistry#withSessionLocked}), and the
 * concurrent map lets the lock-free readers ({@link #files()}, {@link #hasFile}) see it whole.
 */
public final class Session
{

    private final String id;

    private final Path directory;

    private final Instant createdAt;

    /** Optional human-readable display name; {@code null} when the session is unnamed. */
    private volatile @Nullable String name;

    private final ConcurrentMap<String, FileEntry> files = new ConcurrentHashMap<>();

    /** The names an upload is streaming in under right now ({@link #reserve}). */
    private final Set<String> reserved = ConcurrentHashMap.newKeySet();

    /**
     * The monitor {@link SessionRegistry#withSessionLocked} holds: a run start, a rename, an
     * upload's move into the session and the deletion of the session or of its files never
     * interleave (RS15). It is never held while content streams (RB8 1), so a hold is short.
     */
    private final Object lifecycle = new Object();

    Session(String id, Path directory, @Nullable String name)
    {
        this(id, directory, name, Instant.now());
    }


    private Session(String id, Path directory, @Nullable String name, Instant createdAt)
    {
        this.id = id;
        this.directory = directory;
        this.name = name;
        this.createdAt = createdAt;
    }


    /**
     * Rebuild a session from its persisted manifest: its original id, staging directory, name and
     * creation time, pre-populated with the given (already-known) file entries — no content is read
     * or re-hashed.
     */
    static Session restore(String id, Path directory, @Nullable String name, Instant createdAt,
            List<FileEntry> entries)
    {
        Session session = new Session(id, directory, name, createdAt);
        for (FileEntry entry : entries)
        {
            session.files.put(entry.filename(), entry);
        }
        return session;
    }


    public String id()
    {
        return id;
    }


    /** The session's private staging directory; the data library a run reads from. */
    public Path directory()
    {
        return directory;
    }


    public Instant createdAt()
    {
        return createdAt;
    }


    /** The session's optional display name; {@code null} when unnamed. */
    public @Nullable String name()
    {
        return name;
    }


    /** Set or clear (when {@code null}) the session's display name. */
    void setName(@Nullable String name)
    {
        this.name = name;
    }


    /** Snapshot of the files currently in this session. */
    public List<FileEntry> files()
    {
        return List.copyOf(files.values());
    }


    /**
     * Reserve a validated bare name for one upload, before its content is read: of two uploads of
     * one name only the first gets it, and a name already in the session is refused. Held until
     * {@link #release}; the holder alone can commit the name, because the entry is put
     * ({@link #commitFile}) before the reservation is released.
     *
     * @throws DuplicateFileException
     *             if the name is in the session or another upload holds it
     */
    void reserve(String filename)
    {
        if (!reserved.add(filename))
        {
            throw new DuplicateFileException(id, filename);
        }
        if (files.containsKey(filename))
        {
            reserved.remove(filename);
            throw new DuplicateFileException(id, filename);
        }
    }


    /** Give up the reservation of {@link #reserve}, committed or not. */
    void release(String filename)
    {
        reserved.remove(filename);
    }


    /**
     * Move a fully written, hashed upload into the session under {@code filename}, which the caller
     * holds the reservation of ({@link #reserve}), so no other entry of that name can appear
     * meanwhile. Called under the session's lock ({@link SessionRegistry#withSessionLocked}) as
     * every other change of the file set is. The entry is listed only once the file is in place.
     *
     * @throws IOException
     *             if the move fails; nothing is listed
     */
    FileEntry commitFile(String filename, Path staged, long size, Instant uploadedAt, String sha256)
        throws IOException
    {
        Path target = directory.resolve(filename);
        try
        {
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        }
        catch (AtomicMoveNotSupportedException e)
        {
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        }
        FileEntry stored = new FileEntry(filename, target, size, uploadedAt, sha256);
        files.put(filename, stored);
        return stored;
    }


    /** Whether a file with this exact name is already present. */
    public boolean hasFile(String filename)
    {
        return files.containsKey(filename);
    }


    /**
     * Delete the file with this (bare) name from disk, then remove it from the session — in that
     * order (RS16): a delete that fails leaves the entry listed, as it still is on disk and in the
     * manifest.
     *
     * @return {@code true} if the file was present and removed; {@code false} if no such file
     *         existed.
     * @throws IOException
     *             if deleting the file from disk fails; the entry then stays
     */
    boolean removeFile(String filename) throws IOException
    {
        FileEntry entry = files.get(filename);
        if (entry == null)
        {
            return false;
        }
        Files.deleteIfExists(entry.path());
        files.remove(filename, entry);
        return true;
    }


    /**
     * Remove every file from the session and delete them from disk.
     *
     * @return the number of files removed.
     * @throws IOException
     *             if deleting any file from disk fails; the files removed before it stay removed,
     *             that one and the rest stay listed
     */
    int clearFiles() throws IOException
    {
        int count = 0;
        for (String name : List.copyOf(files.keySet()))
        {
            if (removeFile(name))
            {
                count++;
            }
        }
        return count;
    }


    Object lifecycleLock()
    {
        return lifecycle;
    }


    Map<String, FileEntry> fileMap()
    {
        return files;
    }

    /**
     * A single uploaded file's metadata. {@code size} is {@code -1} and {@code sha256} is
     * {@code null} only for a transient reservation (before the content has been written).
     */
    public record FileEntry(String filename, Path path, long size, Instant uploadedAt,
            @Nullable String sha256)
    {
    }
}
