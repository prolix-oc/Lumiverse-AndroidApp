package chat.lumiverse.prototype;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Installs and reclaims copies of the APK's bundled runtime. */
final class RuntimePayload {
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    private static final String STAGING_PREFIX = ".extract-";
    private static final String COMPLETE = ".complete";
    private static final Logger LOG = Logger.getLogger(RuntimePayload.class.getName());

    interface Asset {
        InputStream open() throws IOException;
    }

    static void prune(Path runtimes, String hash) throws IOException {
        prepare(runtimes, hash, null);
    }

    static Path install(Path runtimes, String hash, Asset asset) throws IOException {
        return prepare(runtimes, hash, asset);
    }

    private static synchronized Path prepare(Path runtimes, String hash, Asset asset) throws IOException {
        if (!HASH.matcher(hash).matches()) throw new IOException("Invalid payload identifier");
        if (asset != null) Files.createDirectories(runtimes);
        if (!Files.isDirectory(runtimes, NOFOLLOW_LINKS)) {
            throw new IOException("Invalid runtime storage directory");
        }

        // Android stops the old APK on upgrade. The activity and runtime service
        // of the current APK share the same hash, but run in separate processes.
        try (FileChannel channel = FileChannel.open(runtimes.resolve(".install.lock"),
                 StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
             FileLock ignored = channel.lock()) {
            Path destination = runtimes.resolve(hash);
            // Free stale copies before allocating space for the new payload.
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(runtimes)) {
                for (Path entry : entries) {
                    String name = entry.getFileName().toString();
                    if (!name.equals(hash) && (HASH.matcher(name).matches() || name.startsWith(STAGING_PREFIX))) {
                        tryDeleteTree(entry);
                    }
                }
            }
            if (asset == null || (Files.isDirectory(destination, NOFOLLOW_LINKS)
                    && Files.isRegularFile(destination.resolve(COMPLETE), NOFOLLOW_LINKS))) {
                return destination;
            }

            deleteTree(destination);
            Path staging = Files.createTempDirectory(runtimes, STAGING_PREFIX);
            try {
                extract(asset, staging, hash);
                Files.createFile(staging.resolve(COMPLETE));
                return Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                tryDeleteTree(staging);
            }
        }
    }

    private static void extract(Asset asset, Path staging, String hash) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IOException("SHA-256 unavailable", error);
        }
        try (DigestInputStream checked = new DigestInputStream(asset.open(), digest);
             ZipInputStream zip = new ZipInputStream(checked)) {
            byte[] buffer = new byte[65536];
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                Path file = staging.resolve(entry.getName()).normalize();
                if (!file.startsWith(staging) || file.equals(staging)) throw new IOException("Unsafe archive path");
                if (entry.isDirectory()) {
                    Files.createDirectories(file);
                } else {
                    Files.createDirectories(file.getParent());
                    try (OutputStream out = Files.newOutputStream(file)) {
                        int count;
                        while ((count = zip.read(buffer)) != -1) out.write(buffer, 0, count);
                    }
                }
            }
            // ZipInputStream stops at the central directory; hash the remaining bytes too.
            while (checked.read(buffer) != -1) { }
        }
        byte[] bytes = digest.digest();
        for (int i = 0; i < bytes.length; i++) {
            int expected = Integer.parseInt(hash.substring(i * 2, i * 2 + 2), 16);
            if ((bytes[i] & 255) != expected) throw new IOException("Packaged payload checksum failed");
        }
    }

    private static void tryDeleteTree(Path path) {
        try {
            deleteTree(path);
        } catch (IOException error) {
            LOG.log(Level.WARNING, "Could not clean up runtime path " + path, error);
        }
    }

    private static void deleteTree(Path path) throws IOException {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return;
        // walkFileTree does not follow symlinks by default.
        Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
