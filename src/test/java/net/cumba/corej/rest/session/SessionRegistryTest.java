package net.cumba.corej.rest.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import net.cumba.corej.rest.config.CorejProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Unit tests for {@link SessionRegistry} (no Spring context). */
class SessionRegistryTest
{

    private static InputStream bytes(String s)
    {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }


    private static SessionRegistry newRegistry(CorejProperties props, SessionRunGuard... guards)
        throws IOException
    {
        SessionRegistry registry = new SessionRegistry(props, provider(guards));
        registry.init();
        return registry;
    }


    private static CorejProperties withDir(String dir)
    {
        CorejProperties props = new CorejProperties();
        props.getSessions().setDir(dir);
        return props;
    }


    @Test
    void createAllocatesTempDirAndShutdownRemovesIt() throws IOException
    {
        SessionRegistry registry = newRegistry(new CorejProperties());
        Session session = registry.create();
        Path dir = session.directory();
        assertThat(Files.isDirectory(dir)).isTrue();
        Path base = dir.getParent();

        registry.shutdown();
        assertThat(Files.exists(dir)).isFalse();
        assertThat(Files.exists(base)).isFalse();
    }


    @Test
    void usesConfiguredBaseDirectory(@TempDir Path tmp) throws IOException
    {
        Path base = tmp.resolve("staging");
        SessionRegistry registry = newRegistry(withDir(base.toString()));
        Session session = registry.create();
        assertThat(session.directory().getParent()).isEqualTo(base);
        // A configured (non-temp) base survives shutdown.
        registry.shutdown();
        assertThat(Files.exists(base)).isTrue();
    }


    @Test
    void addFileStoresContentAndReportsSize(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();

        Session.FileEntry entry = registry.addFile(session.id(), "DM.csv", bytes("hello"));

        assertThat(entry.filename()).isEqualTo("DM.csv");
        assertThat(entry.size()).isEqualTo(5L);
        // SHA-256 of "hello", computed once at upload and cached on the entry.
        assertThat(entry.sha256())
                .isEqualTo("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824");
        assertThat(Files.readString(entry.path())).isEqualTo("hello");
        assertThat(session.hasFile("DM.csv")).isTrue();
        assertThat(session.files()).hasSize(1);
    }


    @Test
    void duplicateFilenameIsRejected(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        registry.addFile(session.id(), "DM.csv", bytes("a"));

        assertThatThrownBy(() -> registry.addFile(session.id(), "DM.csv", bytes("b")))
                .isInstanceOf(DuplicateFileException.class);
        // The original content is untouched.
        assertThat(Files.readString(session.directory().resolve("DM.csv"))).isEqualTo("a");
    }


    @Test
    void getUnknownSessionThrows(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        assertThatThrownBy(() -> registry.get("nope")).isInstanceOf(SessionNotFoundException.class);
    }


    @Test
    void allReturnsCreatedSessions(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session a = registry.create();
        Session b = registry.create();
        assertThat(registry.all()).extracting(Session::id).containsExactlyInAnyOrder(a.id(),
                b.id());
    }


    @Test
    void deleteUnknownSessionThrows(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        assertThatThrownBy(() -> registry.delete("nope"))
                .isInstanceOf(SessionNotFoundException.class);
    }


    @Test
    void deleteRemovesSessionAndFiles(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        registry.addFile(session.id(), "DM.csv", bytes("a"));
        Path dir = session.directory();

        registry.delete(session.id());

        assertThat(Files.exists(dir)).isFalse();
        assertThatThrownBy(() -> registry.get(session.id()))
                .isInstanceOf(SessionNotFoundException.class);
    }


    @Test
    void deleteIsVetoedWhileRunsAreInFlight(@TempDir Path tmp) throws IOException
    {
        SessionRunGuard busy = _ -> true;
        SessionRegistry registry = newRegistry(withDir(tmp.toString()), busy);
        Session session = registry.create();

        assertThatThrownBy(() -> registry.delete(session.id()))
                .isInstanceOf(SessionBusyException.class);
        // The session and its directory survive a vetoed delete.
        assertThat(Files.exists(session.directory())).isTrue();
        assertThat(registry.get(session.id())).isSameAs(session);
    }


    @Test
    void deleteProceedsWhenGuardReportsIdle(@TempDir Path tmp) throws IOException
    {
        SessionRunGuard idle = _ -> false;
        SessionRegistry registry = newRegistry(withDir(tmp.toString()), idle);
        Session session = registry.create();

        registry.delete(session.id());
        assertThat(Files.exists(session.directory())).isFalse();
    }


    @Test
    void deleteFileRemovesOneFileAndKeepsTheRest(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        registry.addFile(session.id(), "keep.csv", bytes("a"));
        registry.addFile(session.id(), "gone.csv", bytes("b"));

        registry.deleteFile(session.id(), "gone.csv");

        assertThat(session.files()).extracting(Session.FileEntry::filename)
                .containsExactly("keep.csv");
        assertThat(Files.exists(session.directory().resolve("gone.csv"))).isFalse();
        assertThat(Files.exists(session.directory().resolve("keep.csv"))).isTrue();
        // The manifest is rewritten so the removal survives a reload.
        SessionRegistry second = newRegistry(withDir(tmp.toString()));
        assertThat(second.get(session.id()).files()).extracting(Session.FileEntry::filename)
                .containsExactly("keep.csv");
    }


    /** Replaces a staged file by a non-empty directory: {@code Files.deleteIfExists} throws. */
    private static void makeUndeletable(Path aFile) throws IOException
    {
        Files.delete(aFile);
        Files.createDirectories(aFile.resolve("in-use"));
    }


    private static List<String> names(Session aSession)
    {
        return aSession.files().stream().map(Session.FileEntry::filename).sorted().toList();
    }


    /** The file names the session's manifest on disk lists (what a restart starts from). */
    private static List<String> manifestNames(Path aBase, Session aSession) throws IOException
    {
        JsonNode manifest = JsonMapper.builder().build()
                .readTree(Files.readString(aBase.resolve(aSession.id() + ".session.json")));
        List<String> out = new ArrayList<>();
        manifest.path("files").forEach(f -> out.add(f.path("filename").asString()));
        return out.stream().sorted().toList();
    }


    @Test
    void aFileThatCannotBeDeletedStaysListedInMemoryAndInTheManifest(@TempDir Path tmp)
        throws IOException
    {
        // RS16: the entry left the map BEFORE the disk delete; when that threw, writeManifest was
        // skipped — memory said gone, disk and manifest still listed it, and a restart revived it
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        registry.addFile(session.id(), "DM.csv", bytes("a"));
        makeUndeletable(session.directory().resolve("DM.csv"));

        assertThatThrownBy(() -> registry.deleteFile(session.id(), "DM.csv"))
                .isInstanceOf(IOException.class);

        assertThat(names(session)).as("still on disk, so still listed").containsExactly("DM.csv");
        assertThat(manifestNames(tmp, session)).isEqualTo(names(session));
    }


    @Test
    void deleteAllFilesThatFailsHalfWayLeavesMemoryAndManifestAgreeing(@TempDir Path tmp)
        throws IOException
    {
        // RS16 sibling: clearFiles loops removeFile, so the first failure aborted deleteAllFiles
        // with its writeManifest skipped
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        registry.addFile(session.id(), "AE.csv", bytes("a"));
        registry.addFile(session.id(), "DM.csv", bytes("d"));
        registry.addFile(session.id(), "LB.csv", bytes("l"));
        makeUndeletable(session.directory().resolve("DM.csv"));

        assertThatThrownBy(() -> registry.deleteAllFiles(session.id()))
                .isInstanceOf(IOException.class);

        assertThat(names(session)).contains("DM.csv");
        assertThat(manifestNames(tmp, session)).isEqualTo(names(session));
        for (Session.FileEntry f : session.files())
        {
            assertThat(f.path()).exists();
        }
    }


    @Test
    @SuppressWarnings("PMD.CloseResource") // addFile reads the body to its end; nothing to close
    void aDeleteDuringAnUploadNeitherWaitsForItNorLeavesTheSessionBehind(@TempDir Path tmp)
        throws Exception
    {
        // F4 follow-up (RS15's sibling): addFile streamed into the session and rewrote its
        // manifest with no lock against delete, so a delete landing mid-upload removed the
        // session and its directory and the upload then wrote the manifest back — an orphan
        // <id>.session.json for a deleted session, the upload answered as a success. The first
        // fix held the session lock while the content streamed, so the delete (and a rename, a
        // file delete, a run start) waited for the whole body — for a URL download up to
        // download-max-duration (RB8 1). The content now streams to a staging file outside the
        // lock and only the move into the session takes it: the delete returns while the body is
        // still blocked, and the upload then finds the session gone.
        // Forced on the decisive read: the body blocks after its first byte until the test
        // releases it, which it does only after the delete has had its bounded chance to return.
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        InputStream body = new InputStream()
        {

            private int sent;

            @Override
            public int read() throws IOException
            {
                if (sent == 1)
                {
                    reading.countDown();
                    try
                    {
                        release.await(10, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException e)
                    {
                        Thread.currentThread().interrupt();
                    }
                }
                return sent < 2 ? 'a' + sent++ : -1;
            }


            @Override
            public int read(byte[] aBuf, int aOff, int aLen) throws IOException
            {
                if (aLen == 0)
                {
                    return 0;
                }
                int b = read(); // one byte per call: the block happens between the two bytes
                if (b < 0)
                {
                    return -1;
                }
                aBuf[aOff] = (byte) b;
                return 1;
            }
        };
        AtomicReference<Throwable> uploadFailure = new AtomicReference<>();
        Thread upload = new Thread(() ->
        {
            try
            {
                registry.addFile(session.id(), "DM.csv", body);
            }
            catch (IOException | RuntimeException e)
            {
                uploadFailure.set(e);
            }
        });
        upload.start();
        Thread deleter = new Thread(() -> registry.delete(session.id()));
        try
        {
            assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();
            deleter.start();
            deleter.join(3_000);
            assertThat(deleter.isAlive()).as("the delete does not wait for the upload's body")
                    .isFalse();
        }
        finally
        {
            release.countDown();
            upload.join(15_000);
            deleter.join(15_000);
        }
        assertThat(deleter.isAlive() || upload.isAlive()).isFalse();
        assertThat(uploadFailure.get()).as("the upload learns its session is gone")
                .isInstanceOf(SessionNotFoundException.class);

        assertThatThrownBy(() -> registry.get(session.id()))
                .isInstanceOf(SessionNotFoundException.class);
        assertThat(tmp.resolve(session.id() + ".session.json"))
                .as("no manifest written back for the deleted session").doesNotExist();
        assertThat(session.directory()).doesNotExist();
        try (Stream<Path> left = Files.list(tmp))
        {
            assertThat(left).as("the upload's staging file is removed").isEmpty();
        }
    }


    /**
     * A body that blocks after its first byte until {@code aRelease} is counted down, counting
     * {@code aReading} down when it gets there; two bytes in all ("ab").
     */
    private static InputStream blockingBody(CountDownLatch aReading, CountDownLatch aRelease)
    {
        return new InputStream()
        {

            private int sent;

            @Override
            public int read() throws IOException
            {
                if (sent == 1)
                {
                    aReading.countDown();
                    try
                    {
                        aRelease.await(10, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException e)
                    {
                        Thread.currentThread().interrupt();
                    }
                }
                return sent < 2 ? 'a' + sent++ : -1;
            }


            @Override
            public int read(byte[] aBuf, int aOff, int aLen) throws IOException
            {
                if (aLen == 0)
                {
                    return 0;
                }
                int b = read();
                if (b < 0)
                {
                    return -1;
                }
                aBuf[aOff] = (byte) b;
                return 1;
            }
        };
    }


    @Test
    @SuppressWarnings("PMD.CloseResource") // addFile reads the body to its end; nothing to close
    void aSecondUploadOfANameBeingStaged_isRefusedBeforeItsBodyIsRead(@TempDir Path tmp)
        throws Exception
    {
        // RB8 review M1: with the content streaming outside the lock, both uploads of one name
        // passed the "already staged?" check, both streamed their whole body, and the second
        // commit replaced the first file. The name is reserved before the body is read now: the
        // second upload fails at once, unread, and the first one's bytes stay.
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Object> firstOutcome = new AtomicReference<>();
        Thread first = new Thread(() ->
        {
            try
            {
                firstOutcome.set(
                        registry.addFile(session.id(), "DM.csv", blockingBody(reading, release)));
            }
            catch (IOException | RuntimeException e)
            {
                firstOutcome.set(e);
            }
        });
        first.start();
        java.util.concurrent.atomic.AtomicBoolean secondRead = new java.util.concurrent.atomic.AtomicBoolean();
        InputStream second = new InputStream()
        {

            @Override
            public int read()
            {
                secondRead.set(true);
                return -1;
            }


            @Override
            public int read(byte[] aBuf, int aOff, int aLen)
            {
                secondRead.set(true);
                return -1;
            }
        };
        try
        {
            assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> registry.addFile(session.id(), "DM.csv", second))
                    .isInstanceOf(DuplicateFileException.class);
            assertThat(secondRead).as("the second body is never read").isFalse();
        }
        finally
        {
            release.countDown();
            first.join(15_000);
        }
        assertThat(firstOutcome.get()).isInstanceOf(Session.FileEntry.class);
        assertThat(Files.readString(session.directory().resolve("DM.csv"))).isEqualTo("ab");
        try (Stream<Path> left = Files.list(tmp))
        {
            assertThat(left.map(p -> p.getFileName().toString()))
                    .containsExactlyInAnyOrder(session.id(), session.id() + ".session.json");
        }
    }


    @Test
    @SuppressWarnings("PMD.CloseResource") // addFile reads the body to its end; nothing to close
    void anUploadThatFailsMidStreamLeavesNoStagingFileAndNoEntry(@TempDir Path tmp)
        throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        InputStream failing = new InputStream()
        {

            private int sent;

            @Override
            public int read() throws IOException
            {
                if (sent++ > 3)
                {
                    throw new IOException("connection reset");
                }
                return 'x';
            }


            @Override
            public int read(byte[] aBuf, int aOff, int aLen) throws IOException
            {
                if (aLen == 0)
                {
                    return 0;
                }
                aBuf[aOff] = (byte) read();
                return 1;
            }
        };
        assertThatThrownBy(() -> registry.addFile(session.id(), "DM.csv", failing))
                .isInstanceOf(IOException.class).hasMessage("connection reset");
        assertThat(session.hasFile("DM.csv")).isFalse();
        try (Stream<Path> left = Files.list(tmp))
        {
            assertThat(left.map(p -> p.getFileName().toString()))
                    .containsExactlyInAnyOrder(session.id(), session.id() + ".session.json");
        }
        assertThat(session.directory()).isEmptyDirectory();
        // the failed upload gave its name up: the next one of that name is staged
        assertThat(registry.addFile(session.id(), "DM.csv", bytes("ok")).size()).isEqualTo(2L);
    }


    @Test
    void aStagingFileACrashLeftBehindIsRemovedAtStartup(@TempDir Path tmp) throws IOException
    {
        Path leftover = Files.writeString(tmp.resolve(".incoming-123.part"), "partial");
        Path unrelated = Files.writeString(tmp.resolve("notes.txt"), "kept");
        newRegistry(withDir(tmp.toString()));
        assertThat(leftover).doesNotExist();
        assertThat(unrelated).exists();
    }


    @Test
    void deleteUnknownFileThrows(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        assertThatThrownBy(() -> registry.deleteFile(session.id(), "nope.csv"))
                .isInstanceOf(SessionFileNotFoundException.class);
    }


    @Test
    void deleteFileFromUnknownSessionThrows(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        assertThatThrownBy(() -> registry.deleteFile("nope", "DM.csv"))
                .isInstanceOf(SessionNotFoundException.class);
    }


    @Test
    void deleteFileRejectsInvalidName(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        assertThatThrownBy(() -> registry.deleteFile(session.id(), "../evil.csv"))
                .isInstanceOf(InvalidFilenameException.class);
    }


    @Test
    void deleteFileIsVetoedWhileRunsAreInFlight(@TempDir Path tmp) throws IOException
    {
        SessionRunGuard busy = _ -> true;
        SessionRegistry registry = newRegistry(withDir(tmp.toString()), busy);
        Session session = registry.create();
        // Stage a file through a non-vetoed registry so the veto only blocks the delete.
        SessionRegistry plain = newRegistry(withDir(tmp.toString()));
        plain.addFile(session.id(), "DM.csv", bytes("a"));

        assertThatThrownBy(() -> registry.deleteFile(session.id(), "DM.csv"))
                .isInstanceOf(SessionBusyException.class);
        assertThat(Files.exists(session.directory().resolve("DM.csv"))).isTrue();
    }


    @Test
    void deleteAllFilesRemovesEveryFileButKeepsSession(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        registry.addFile(session.id(), "a.csv", bytes("a"));
        registry.addFile(session.id(), "b.csv", bytes("b"));

        int removed = registry.deleteAllFiles(session.id());

        assertThat(removed).isEqualTo(2);
        assertThat(session.files()).isEmpty();
        assertThat(registry.get(session.id())).isSameAs(session);
        assertThat(Files.isDirectory(session.directory())).isTrue();
        assertThat(Files.exists(session.directory().resolve("a.csv"))).isFalse();
        assertThat(Files.exists(session.directory().resolve("b.csv"))).isFalse();
    }


    @Test
    void deleteAllFilesOnEmptySessionReturnsZero(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        assertThat(registry.deleteAllFiles(session.id())).isZero();
    }


    @Test
    void deleteAllFilesIsVetoedWhileRunsAreInFlight(@TempDir Path tmp) throws IOException
    {
        SessionRunGuard busy = _ -> true;
        SessionRegistry registry = newRegistry(withDir(tmp.toString()), busy);
        Session session = registry.create();
        SessionRegistry plain = newRegistry(withDir(tmp.toString()));
        plain.addFile(session.id(), "DM.csv", bytes("a"));

        assertThatThrownBy(() -> registry.deleteAllFiles(session.id()))
                .isInstanceOf(SessionBusyException.class);
        assertThat(Files.exists(session.directory().resolve("DM.csv"))).isTrue();
    }


    @ParameterizedTest
    @ValueSource(strings =
    {
            "", "   ", "a/b.csv", "a\\b.csv", ".", "..", "sub/DM.csv"
    })
    void invalidFilenamesAreRejected(String name, @TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        assertThatThrownBy(() -> registry.addFile(session.id(), name, bytes("x")))
                .isInstanceOf(InvalidFilenameException.class);
    }


    @Test
    void nullFilenameIsRejected(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        assertThatThrownBy(() -> registry.addFile(session.id(), null, bytes("x")))
                .isInstanceOf(InvalidFilenameException.class);
    }


    @Test
    void sessionsRehydrateFromManifestsOverSameDir(@TempDir Path tmp) throws IOException
    {
        SessionRegistry first = newRegistry(withDir(tmp.toString()));
        Session session = first.create();
        Session.FileEntry entry = first.addFile(session.id(), "DM.csv", bytes("hello"));
        first.shutdown(); // persistent base dir survives

        SessionRegistry second = newRegistry(withDir(tmp.toString()));
        Session reloaded = second.get(session.id());
        assertThat(reloaded.createdAt()).isEqualTo(session.createdAt());
        assertThat(reloaded.files()).hasSize(1);
        Session.FileEntry reEntry = reloaded.files().get(0);
        assertThat(reEntry.filename()).isEqualTo("DM.csv");
        assertThat(reEntry.size()).isEqualTo(5L);
        assertThat(reEntry.sha256()).isEqualTo(entry.sha256());
        assertThat(reEntry.uploadedAt()).isEqualTo(entry.uploadedAt());
        // The manifest sidecar lives next to the staging dir, not inside it (the data library).
        assertThat(Files.exists(tmp.resolve(session.id() + ".session.json"))).isTrue();
        assertThat(Files.exists(session.directory().resolve(session.id() + ".session.json")))
                .isFalse();
    }


    @Test
    void reloadDropsManifestWhenStagingDirMissing(@TempDir Path tmp) throws IOException
    {
        SessionRegistry first = newRegistry(withDir(tmp.toString()));
        Session session = first.create();
        // Remove the staging dir but leave the manifest behind.
        Files.delete(session.directory());

        SessionRegistry second = newRegistry(withDir(tmp.toString()));
        assertThatThrownBy(() -> second.get(session.id()))
                .isInstanceOf(SessionNotFoundException.class);
        assertThat(Files.exists(tmp.resolve(session.id() + ".session.json"))).isFalse();
    }


    @Test
    void reloadDropsVanishedFileButKeepsSession(@TempDir Path tmp) throws IOException
    {
        SessionRegistry first = newRegistry(withDir(tmp.toString()));
        Session session = first.create();
        first.addFile(session.id(), "keep.csv", bytes("a"));
        first.addFile(session.id(), "gone.csv", bytes("b"));
        Files.delete(session.directory().resolve("gone.csv"));

        SessionRegistry second = newRegistry(withDir(tmp.toString()));
        Session reloaded = second.get(session.id());
        assertThat(reloaded.files()).extracting(Session.FileEntry::filename)
                .containsExactly("keep.csv");
    }


    @Test
    void corruptManifestIsSkippedOnReload(@TempDir Path tmp) throws IOException
    {
        SessionRegistry first = newRegistry(withDir(tmp.toString()));
        Session good = first.create();
        Files.writeString(tmp.resolve("bad.session.json"), "{ not json", StandardCharsets.UTF_8);

        SessionRegistry second = newRegistry(withDir(tmp.toString()));
        assertThat(second.get(good.id())).isNotNull();
        assertThatThrownBy(() -> second.get("bad")).isInstanceOf(SessionNotFoundException.class);
    }


    @Test
    void rehydrationCanBeDisabled(@TempDir Path tmp) throws IOException
    {
        SessionRegistry first = newRegistry(withDir(tmp.toString()));
        Session session = first.create();

        CorejProperties props = withDir(tmp.toString());
        props.getPersistence().setRehydrateOnStartup(false);
        SessionRegistry second = newRegistry(props);
        assertThatThrownBy(() -> second.get(session.id()))
                .isInstanceOf(SessionNotFoundException.class);
    }

    // ------------------------------------------------------------------
    // Session naming
    // ------------------------------------------------------------------


    @Test
    void createStoresTrimmedName(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create("  My study  ");
        assertThat(session.name()).isEqualTo("My study");
        assertThat(registry.findName(session.id())).isEqualTo("My study");
    }


    @ParameterizedTest
    @ValueSource(strings =
    {
            "", "   ", "\t\n"
    })
    void createWithBlankNameIsUnnamed(String name, @TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        assertThat(registry.create(name).name()).isNull();
    }


    @Test
    void createWithNullNameIsUnnamed(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        assertThat(registry.create((String) null).name()).isNull();
        // The no-arg overload is equivalent.
        assertThat(registry.create().name()).isNull();
    }


    @Test
    void createRejectsTooLongName(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        String tooLong = "x".repeat(SessionRegistry.MAX_NAME_LENGTH + 1);
        assertThatThrownBy(() -> registry.create(tooLong))
                .isInstanceOf(InvalidSessionNameException.class);
    }


    @Test
    void createRejectsControlCharacterName(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        assertThatThrownBy(() -> registry.create("bad\u0001name"))
                .isInstanceOf(InvalidSessionNameException.class);
    }


    @Test
    void renameSetsChangesAndClearsTheName(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        assertThat(session.name()).isNull();

        assertThat(registry.rename(session.id(), "First").name()).isEqualTo("First");
        assertThat(registry.rename(session.id(), "Second").name()).isEqualTo("Second");
        // Blank clears the name back to unnamed.
        assertThat(registry.rename(session.id(), "   ").name()).isNull();
        assertThat(registry.rename(session.id(), "Third").name()).isEqualTo("Third");
        assertThat(registry.rename(session.id(), null).name()).isNull();
    }


    @Test
    void renamePersistsAcrossReload(@TempDir Path tmp) throws IOException
    {
        SessionRegistry first = newRegistry(withDir(tmp.toString()));
        Session session = first.create("Original");
        first.rename(session.id(), "Renamed");
        first.shutdown();

        SessionRegistry second = newRegistry(withDir(tmp.toString()));
        assertThat(second.get(session.id()).name()).isEqualTo("Renamed");
    }


    @Test
    void renameUnknownSessionThrows(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        assertThatThrownBy(() -> registry.rename("nope", "x"))
                .isInstanceOf(SessionNotFoundException.class);
    }


    @Test
    void renameRejectsInvalidName(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        assertThatThrownBy(() -> registry.rename(session.id(),
                "x".repeat(SessionRegistry.MAX_NAME_LENGTH + 1)))
                        .isInstanceOf(InvalidSessionNameException.class);
    }


    @Test
    void nameRoundTripsAcrossReload(@TempDir Path tmp) throws IOException
    {
        SessionRegistry first = newRegistry(withDir(tmp.toString()));
        Session named = first.create("Named study");
        Session unnamed = first.create();
        first.shutdown();

        SessionRegistry second = newRegistry(withDir(tmp.toString()));
        assertThat(second.get(named.id()).name()).isEqualTo("Named study");
        assertThat(second.get(unnamed.id()).name()).isNull();
    }


    @Test
    void legacyManifestWithoutNameRehydratesAsUnnamed(@TempDir Path tmp) throws IOException
    {
        SessionRegistry first = newRegistry(withDir(tmp.toString()));
        Session session = first.create("Will be stripped");
        first.shutdown();

        // Simulate a manifest written before the naming feature: no `name` field.
        Path manifest = tmp.resolve(session.id() + ".session.json");
        String legacy = "{\"id\":\"" + session.id() + "\",\"createdAt\":\""
                + session.createdAt().toString() + "\",\"files\":[]}";
        Files.writeString(manifest, legacy, StandardCharsets.UTF_8);

        SessionRegistry second = newRegistry(withDir(tmp.toString()));
        assertThat(second.get(session.id()).name()).isNull();
    }


    @Test
    void findNameReturnsNullForUnknownSession(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        assertThat(registry.findName("nope")).isNull();
    }

    // ------------------------------------------------------------------
    // The manifest on disk follows every change
    // ------------------------------------------------------------------


    @Test
    void deleteFileRewritesTheManifest(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        registry.addFile(session.id(), "a.csv", bytes("a"));
        registry.addFile(session.id(), "b.csv", bytes("b"));
        assertThat(manifestNames(tmp, session)).containsExactlyInAnyOrder("a.csv", "b.csv");

        registry.deleteFile(session.id(), "a.csv");

        assertThat(manifestNames(tmp, session)).containsExactly("b.csv");
    }


    @Test
    void deleteAllFilesRewritesTheManifest(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        registry.addFile(session.id(), "a.csv", bytes("a"));

        registry.deleteAllFiles(session.id());

        assertThat(manifestNames(tmp, session)).isEmpty();
    }


    /** A reload that dropped a vanished file rewrites the manifest to agree with the disk. */
    @Test
    void aReloadThatDropsAVanishedFileRewritesTheManifest(@TempDir Path tmp) throws IOException
    {
        SessionRegistry first = newRegistry(withDir(tmp.toString()));
        Session session = first.create();
        first.addFile(session.id(), "keep.csv", bytes("a"));
        first.addFile(session.id(), "gone.csv", bytes("b"));
        Files.delete(session.directory().resolve("gone.csv"));

        newRegistry(withDir(tmp.toString()));

        assertThat(manifestNames(tmp, session)).containsExactly("keep.csv");
    }


    /**
     * Only {@code *.session.json} files are read as manifests on reload: a staging directory or any
     * other entry of the base directory is not a manifest that failed to load.
     */
    @Test
    void aReloadReadsOnlyManifests(@TempDir Path tmp) throws IOException
    {
        SessionRegistry first = newRegistry(withDir(tmp.toString()));
        Session session = first.create();
        first.addFile(session.id(), "DM.csv", bytes("a"));
        Files.writeString(tmp.resolve("notes.txt"), "not a manifest");

        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
                .getLogger(SessionRegistry.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender = new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try
        {
            SessionRegistry second = newRegistry(withDir(tmp.toString()));
            assertThat(second.get(session.id()).files()).extracting(Session.FileEntry::filename)
                    .containsExactly("DM.csv");
        }
        finally
        {
            logger.detachAppender(appender);
        }
        assertThat(appender.list).extracting(e -> e.getLevel().toString())
                .as("a clean reload warns about nothing: %s", appender.list)
                .doesNotContain("WARN", "ERROR");
    }


    /**
     * A partial staging file that cannot be removed after a failed upload is reported beside the
     * failure, as a suppressed exception, not instead of it.
     */
    @Test
    void aStagingFileThatCannotBeRemovedIsReportedBesideTheUploadFailure(@TempDir Path tmp)
        throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        IOException broken = new IOException("planted: the body broke off");
        InputStream breaking = new InputStream()
        {

            @Override
            public int read() throws IOException
            {
                return read(new byte[1], 0, 1);
            }


            @Override
            public int read(byte[] aBuffer, int aOffset, int aLength) throws IOException
            {
                // The partial file is being written now; make it one the cleanup cannot delete.
                try (Stream<Path> entries = Files.list(tmp))
                {
                    for (Path staging : entries.filter(p -> p.getFileName().toString()
                            .startsWith(SessionRegistry.STAGING_PREFIX)).toList())
                    {
                        makeUndeletable(staging);
                    }
                }
                throw broken;
            }
        };

        try (breaking)
        {
            assertThatThrownBy(() -> registry.addFile(session.id(), "DM.csv", breaking))
                    .isSameAs(broken);
        }
        assertThat(broken.getSuppressed()).singleElement()
                .isInstanceOf(java.nio.file.DirectoryNotEmptyException.class);
        assertThat(session.hasFile("DM.csv")).isFalse();
    }


    @Test
    void filePathFindsTheNamedFileAmongSeveral(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        Session session = registry.create();
        registry.addFile(session.id(), "a.csv", bytes("a"));
        registry.addFile(session.id(), "b.csv", bytes("b"));

        assertThat(registry.filePath(session.id(), "b.csv"))
                .isEqualTo(session.directory().resolve("b.csv"));
        assertThat(registry.filePath(session.id(), "a.csv"))
                .isEqualTo(session.directory().resolve("a.csv"));
    }


    @Test
    void aNameOfExactlyTheMaximumLengthIsAccepted(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        String longest = "x".repeat(SessionRegistry.MAX_NAME_LENGTH);
        assertThat(registry.create(longest).name()).isEqualTo(longest);
    }


    @Test
    void shutdownForgetsEverySession(@TempDir Path tmp) throws IOException
    {
        SessionRegistry registry = newRegistry(withDir(tmp.toString()));
        registry.create();

        registry.shutdown();

        assertThat(registry.all()).isEmpty();
    }


    /** Minimal {@link ObjectProvider} over a fixed set of guards (Spring not on the test path). */
    private static ObjectProvider<SessionRunGuard> provider(SessionRunGuard... guards)
    {
        List<SessionRunGuard> list = List.of(guards);
        return new ObjectProvider<>()
        {

            @Override
            public SessionRunGuard getObject()
            {
                throw new UnsupportedOperationException();
            }


            @Override
            public SessionRunGuard getObject(Object... args)
            {
                throw new UnsupportedOperationException();
            }


            @Override
            public SessionRunGuard getIfAvailable()
            {
                return list.isEmpty() ? null : list.get(0);
            }


            @Override
            public SessionRunGuard getIfUnique()
            {
                return list.size() == 1 ? list.get(0) : null;
            }


            @Override
            public Iterator<SessionRunGuard> iterator()
            {
                return list.iterator();
            }


            @Override
            public Stream<SessionRunGuard> stream()
            {
                return list.stream();
            }
        };
    }
}
