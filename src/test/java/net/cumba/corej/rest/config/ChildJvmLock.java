package net.cumba.corej.rest.config;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URISyntaxException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

/**
 * A file lock held by a CHILD JVM, as a concurrent run in another process holds its staging lock
 * (RV-SEEDFOLD-confirm L-c): a probe from this JVM then takes the cross-process path
 * ({@code tryLock} answering {@code null}), never the {@code OverlappingFileLockException} a lock
 * held by this JVM raises. The child locks the file, prints {@code locked} and holds the lock until
 * its standard input closes ({@link #close}).
 */
final class ChildJvmLock implements AutoCloseable
{

    private static final String LOCKED = "locked";

    private final Process process;

    private ChildJvmLock(Process aProcess)
    {
        process = aProcess;
    }


    /** Starts a child JVM that locks the existing {@code aFile}; returns once it holds the lock. */
    static ChildJvmLock hold(Path aFile) throws IOException
    {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath;
        try
        {
            classpath = Path.of(
                    ChildJvmLock.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toString();
        }
        catch (URISyntaxException e)
        {
            throw new IOException(e);
        }
        Process child = new ProcessBuilder(java, "-cp", classpath, ChildJvmLock.class.getName(),
                aFile.toAbsolutePath().toString()).redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
        String line;
        try (BufferedReader out = new BufferedReader(
                new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8)))
        {
            line = out.readLine();
        }
        if (!LOCKED.equals(line))
        {
            child.destroyForcibly();
            throw new IOException("the child JVM did not lock " + aFile + ": " + line);
        }
        return new ChildJvmLock(child);
    }


    /** Whether the child still runs, so still holds the lock. */
    boolean isAlive()
    {
        return process.isAlive();
    }


    /** Closes the child's standard input, so it releases the lock and exits. */
    @Override
    public void close() throws IOException, InterruptedException
    {
        process.getOutputStream().close();
        if (!process.waitFor(30, TimeUnit.SECONDS))
        {
            process.destroyForcibly();
        }
    }


    /**
     * The child: locks {@code aArgs[0]} (it must exist: opening it never changes its mtime), prints
     * {@code locked}, holds the lock until standard input closes.
     */
    public static void main(String[] aArgs) throws IOException
    {
        try (FileChannel channel = FileChannel.open(Path.of(aArgs[0]), StandardOpenOption.WRITE);
                FileLock lock = channel.lock())
        {
            System.out.println(LOCKED + (lock.isValid() ? "" : " (invalid)"));
            System.out.flush();
            // hold until the parent closes our standard input
            System.in.transferTo(java.io.OutputStream.nullOutputStream());
        }
    }
}
