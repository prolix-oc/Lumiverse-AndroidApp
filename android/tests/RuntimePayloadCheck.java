package chat.lumiverse.prototype;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class RuntimePayloadCheck {
    public static void main(String[] args) throws Exception {
        byte[] archive = archive();
        String hash = hash(archive);
        Path files = Paths.get(args[0]);
        Path runtimes = files.resolve("runtimes");
        Path current = runtimes.resolve(hash);
        Path previous = runtimes.resolve(hash(new byte[] {1}));
        Path other = runtimes.resolve("other-files");
        Path abandoned = runtimes.resolve(".extract-12345");
        Path data = Files.createDirectories(files.resolve("lumiverse/data"));
        Path database = Files.write(data.resolve("lumiverse.db"), new byte[] {42});
        Files.createDirectories(previous);
        Files.createFile(previous.resolve(".complete"));
        Files.createSymbolicLink(previous.resolve("linked-data"), data);
        Files.createDirectories(abandoned);
        Files.createDirectories(other);
        Files.createDirectories(current);
        Files.createFile(current.resolve("partial"));

        RuntimePayload.prune(runtimes, hash);
        check(!Files.exists(previous), "previous payload was retained");
        check(!Files.exists(abandoned), "abandoned extraction was retained");
        check(Files.exists(other) && Files.exists(database), "cleanup touched unrelated files");
        check(Files.exists(current.resolve("partial")), "cleanup touched current payload");

        RuntimePayload.install(runtimes, hash, () -> new ByteArrayInputStream(archive));
        check(!Files.exists(current.resolve("partial")), "incomplete payload was reused");
        check(Files.isRegularFile(current.resolve("android/runtime.ts")), "runtime file is missing");
        check(RuntimePayload.install(runtimes, hash, () -> {
            throw new AssertionError("unchanged APK unpacked again");
        }).equals(current), "unchanged APK selected the wrong payload");

        String next = hash(new byte[] {2});
        try {
            RuntimePayload.install(runtimes, next, () -> new ByteArrayInputStream(archive));
            throw new AssertionError("wrong payload checksum was accepted");
        } catch (IOException expected) {
            check(expected.getMessage().contains("checksum"), "unexpected install failure");
        }
        try (DirectoryStream<Path> staging = Files.newDirectoryStream(runtimes, ".extract-*")) {
            check(!staging.iterator().hasNext(), "failed extraction left staging files");
        }
        check(!Files.exists(runtimes.resolve(next)), "failed extraction published a payload");
        check(Files.readAllBytes(database)[0] == 42, "account data changed");
    }

    private static byte[] archive() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry("android/runtime.ts"));
            zip.write("runtime".getBytes(StandardCharsets.UTF_8));
        }
        return output.toByteArray();
    }

    private static String hash(byte[] bytes) throws Exception {
        StringBuilder result = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) {
            result.append(String.format("%02x", value & 255));
        }
        return result.toString();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
