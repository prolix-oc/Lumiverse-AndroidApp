package chat.lumiverse.prototype;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;
import android.net.Uri;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;
import org.json.JSONObject;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.Map;

/** Shared launcher for the Java diagnostic host and the Tauri mobile plugin. */
public final class RuntimeHost {
    public interface Listener {
        void ready(String url);
        default void backendReady(String url) { ready(url); }
        default void importActivity(JSONObject activity) { }
        void failed(String message);
    }
    private final Context context;
    private final String host;
    private final Listener listener;
    private final int listenPort;
    private final String trustedOrigins;
    private volatile Process runtime;
    private volatile boolean destroyed;
    private volatile String diagnosticsUrl;
    private final StringBuilder output = new StringBuilder();
    public RuntimeHost(Context context, String host, Listener listener) {
        this(context, host, listener, 0, "");
    }
    public RuntimeHost(Context context, String host, Listener listener, int listenPort, String trustedOrigins) {
        this.context = context.getApplicationContext(); this.host = host; this.listener = listener;
        this.listenPort = listenPort; this.trustedOrigins = trustedOrigins;
    }
    public static boolean hasConfiguredOwner(Context context) {
        File data = new File(context.getFilesDir(), "lumiverse/data");
        if (new File(data, "owner.credentials").isFile()) return true;
        File database = new File(data, "lumiverse.db");
        if (!database.isFile()) return false;
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(database.getPath(), null, SQLiteDatabase.OPEN_READONLY);
             android.database.Cursor rows = db.rawQuery("SELECT 1 FROM user LIMIT 1", null)) {
            return rows.moveToFirst();
        } catch (android.database.sqlite.SQLiteException error) { return false; }
    }
    public void start() { new Thread(this::startRuntime, "lumiverse-runtime").start(); }
    public synchronized void stop() { destroyed = true; if (runtime != null) runtime.destroy(); }
    public String diagnosticsUrl() { return diagnosticsUrl; }
    public synchronized void cancelImport(String jobId) {
        if (runtime == null || destroyed || !jobId.matches("[\\w-]{1,128}")) return;
        try {
            JSONObject command = new JSONObject();
            command.put("action", "cancel-import"); command.put("jobId", jobId);
            runtime.getOutputStream().write((command.toString() + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            runtime.getOutputStream().flush();
        } catch (Exception error) { if (!destroyed) listener.failed("Could not cancel import: " + error.getMessage()); }
    }
    private File getFilesDir() { return context.getFilesDir(); }
    private File getCacheDir() { return context.getCacheDir(); }
    private AssetManager getAssets() { return context.getAssets(); }
    private ApplicationInfo getApplicationInfo() { return context.getApplicationInfo(); }

    /** A changing origin loses WebView localStorage/IndexedDB even though account data survives. */
    private int localPort() throws IOException {
        android.content.SharedPreferences preferences = context.getSharedPreferences("lumiverse-runtime", Context.MODE_PRIVATE);
        int port = preferences.getInt("local-port", 0);
        if (port >= 1024 && port <= 65535) return port;
        try (java.net.ServerSocket reservation = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            port = reservation.getLocalPort();
        }
        if (!preferences.edit().putInt("local-port", port).commit()) throw new IOException("Could not save the local server address.");
        return port;
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte value : bytes) result.append(String.format("%02x", value & 255));
        return result.toString();
    }

    private static String payloadHash(AssetManager assets) throws Exception {
        try (InputStream input = assets.open("prototype.json")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return new JSONObject(bytes.toString("UTF-8")).getString("payloadSha256");
        }
    }

    public static void pruneOldPayloads(Context context) {
        Context app = context.getApplicationContext();
        File runtimes = new File(app.getFilesDir(), "runtimes");
        if (!runtimes.exists()) return;
        // Reclaim space even when this launch connects to an external server.
        new Thread(() -> {
            try {
                RuntimePayload.prune(runtimes.toPath(), payloadHash(app.getAssets()));
            } catch (Exception error) {
                Log.w("LumiverseRuntime", "Could not clean up previous runtime payloads", error);
            }
        }, "lumiverse-runtime-cleanup").start();
    }

    private static void refreshToolLink(Path link, Path target) throws IOException {
        if (!Files.isRegularFile(target)) {
            Files.deleteIfExists(link);
            return;
        }
        // Stage the link beside its destination so a running backend never sees a gap.
        Path staging = Files.createTempDirectory(link.getParent(), ".link-");
        Path replacement = staging.resolve(link.getFileName());
        try {
            Files.createSymbolicLink(replacement, target);
            Files.move(replacement, link, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(replacement);
            Files.deleteIfExists(staging);
        }
    }

    private void startRuntime() {
        try {
            File debugAddress = new File(getCacheDir(), "lumiverse-runtime-url");
            Files.deleteIfExists(debugAddress.toPath());
            String payloadHash = payloadHash(getAssets());
            Path runtimes = new File(getFilesDir(), "runtimes").toPath();
            File root = RuntimePayload.install(runtimes, payloadHash, () -> getAssets().open("payload.zip")).toFile();
            File data = new File(getFilesDir(), "lumiverse/data"); data.mkdirs();
            File temp = new File(getCacheDir(), "tmp"); temp.mkdirs();
            File nativeDir = new File(getApplicationInfo().nativeLibraryDir);
            File executable = new File(nativeDir, "libbun.so");
            if (!executable.canExecute()) throw new IOException("Android did not install executable libbun.so");
            // libvips discovers codec plugins under VIPSHOME/lib. These are symlinks to
            // installed APK libraries; native code remains in Android's executable directory.
            File vipsHome = new File(getCacheDir(), "vips");
            File modules = new File(vipsHome, "lib/vips-modules-8.18"); modules.mkdirs();
            for (String codec : new String[] { "heif", "jxl" }) {
                File target = new File(getApplicationInfo().nativeLibraryDir, "libvips-" + codec + ".so");
                File link = new File(modules, "vips-" + codec + ".so");
                Files.deleteIfExists(link.toPath());
                if (target.isFile()) Files.createSymbolicLink(link.toPath(), target.toPath());
            }
            // Android can evict cache files while the backend is running. Keep the command
            // names in app files and refresh their targets after APK upgrades.
            Path toolsBin = Files.createDirectories(new File(getFilesDir(), "tools-bin").toPath());
            for (String[] tool : new String[][] {
                { "git", "libgit.so" },
                { "git-remote-http", "libgitremotehttp.so" },
                { "git-remote-https", "libgitremotehttp.so" },
                { "bun", "libbun.so" },
                { "node", "libbun.so" },
            }) {
                refreshToolLink(toolsBin.resolve(tool[0]), nativeDir.toPath().resolve(tool[1]));
            }
            Path gitTemplates = Files.createDirectories(new File(getFilesDir(), "git-templates").toPath());
            byte[] secret = new byte[32]; new SecureRandom().nextBytes(secret);
            ProcessBuilder builder = new ProcessBuilder(executable.getAbsolutePath(), "--no-env-file", "--smol",
                new File(root, "android/runtime.ts").getAbsolutePath());
            builder.directory(root).redirectErrorStream(true);
            Map<String, String> env = builder.environment();
            env.put("DATA_DIR", data.getAbsolutePath());
            env.put("LUMIVERSE_ANDROID_HOST", host);
            env.put("LUMIVERSE_ANDROID_LOCAL_PORT", Integer.toString(localPort()));
            if (listenPort != 0) {
                env.put("LUMIVERSE_ANDROID_LISTEN_PORT", Integer.toString(listenPort));
                // Android can deny Bun's getifaddrs(); native LinkProperties supplies exact origins.
                env.put("TRUSTED_ORIGINS", trustedOrigins);
            }
            env.put("LUMIVERSE_FFMPEG_PATH", new File(getApplicationInfo().nativeLibraryDir, "libffmpeg.so").getAbsolutePath());
            env.put("LUMIVERSE_FFPROBE_PATH", new File(getApplicationInfo().nativeLibraryDir, "libffprobe.so").getAbsolutePath());
            env.put("LUMIVERSE_ANDROID_TOKEN", hex(secret));
            env.put("LUMIVERSE_BUNDLE_ID", payloadHash);
            env.put("LUMIVERSE_BUN_METHOD", "direct");
            env.put("LUMIVERSE_BUN_PATH", executable.getAbsolutePath());
            env.put("LUMIVERSE_BUN_EXECUTABLE", executable.getAbsolutePath());
            env.put("LUMIVERSE_ANDROID_INSTALL_COMPAT", new File(getApplicationInfo().nativeLibraryDir, "libbuninstallcompat.so").getAbsolutePath());
            env.put("LUMIVERSE_NATIVE_DIR", getApplicationInfo().nativeLibraryDir);
            env.put("LD_LIBRARY_PATH", getApplicationInfo().nativeLibraryDir);
            env.put("VIPSHOME", vipsHome.getAbsolutePath());
            env.put("FONTCONFIG_FILE", new File(root, "android/fonts.conf").getAbsolutePath());
            env.put("XDG_CACHE_HOME", getCacheDir().getAbsolutePath());
            env.put("BUN_RUNTIME_TRANSPILER_CACHE_PATH", new File(getCacheDir(), "transpiler").getAbsolutePath());
            env.put("TMPDIR", temp.getAbsolutePath());
            env.put("GIT_EXEC_PATH", toolsBin.toString());
            env.put("GIT_TEMPLATE_DIR", gitTemplates.toString());
            env.put("GIT_CONFIG_NOSYSTEM", "1");
            env.put("GIT_CONFIG_GLOBAL", new File(data, "gitconfig").getAbsolutePath());
            env.put("GIT_SSL_CAINFO", new File(root, "android/git-ca-bundle.pem").getAbsolutePath());
            env.put("GIT_TERMINAL_PROMPT", "0");
            env.put("GIT_PAGER", "cat");
            env.put("NODE_ENV", "production");
            env.put("PATH", toolsBin + ":" + nativeDir + ":/system/bin");
            synchronized (this) {
                if (destroyed) return;
                runtime = builder.start();
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(runtime.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("LUMIVERSE_ANDROID_READY ")) {
                        String url = line.substring("LUMIVERSE_ANDROID_READY ".length());
                        Uri uri = Uri.parse(url);
                        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()))
                            throw new IOException("Invalid local runtime address");
                        if (!destroyed) {
                            diagnosticsUrl = url;
                            // Debug automation can inspect diagnostics without changing the visible page.
                            if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                                Files.write(debugAddress.toPath(), url.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            listener.ready(url);
                        }
                    } else if (line.startsWith("LUMIVERSE_ANDROID_BACKEND_READY ")) {
                        String url = line.substring("LUMIVERSE_ANDROID_BACKEND_READY ".length());
                        Uri uri = Uri.parse(url);
                        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() <= 0
                            || uri.getPort() > 65535 || !url.equals("http://127.0.0.1:" + uri.getPort() + "/"))
                            throw new IOException("Invalid local backend address");
                        if (!destroyed) listener.backendReady(url);
                    } else if (line.startsWith("LUMIVERSE_ANDROID_IMPORT ")) {
                        if (!destroyed) listener.importActivity(new JSONObject(line.substring("LUMIVERSE_ANDROID_IMPORT ".length())));
                    } else if (line.startsWith("LUMIVERSE_ANDROID_BACKEND_EXITED ")) {
                        if (!destroyed) listener.failed("Local server stopped. Reopen Lumiverse to resume any interrupted restore.");
                    } else if (line.startsWith("LUMIVERSE_ANDROID_BACKEND_FAILED ")) {
                        if (!destroyed) listener.failed(line.substring("LUMIVERSE_ANDROID_BACKEND_FAILED ".length()));
                    } else {
                        synchronized (output) {
                            output.append(line).append('\n');
                            if (output.length() > 12000) output.delete(0, output.length() - 12000);
                        }
                    }
                }
            }
            int exit = runtime.waitFor();
            if (!destroyed) listener.failed("Runtime exited (" + exit + ")\n" + output);
        } catch (Exception error) {
            if (!destroyed) listener.failed("Prototype could not start: " + error + "\n" + output);
        }
    }

}
