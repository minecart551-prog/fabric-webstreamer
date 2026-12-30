package fr.theorozier.webstreamer.youtube;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import fr.theorozier.webstreamer.WebStreamerMod;
import net.fabricmc.loader.api.FabricLoader;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Lazily provisions the native helper binaries used by the yt-dlp fallback:
 * yt-dlp itself (latest release, verified against the publisher SHA-256
 * sums), a pinned Deno (yt-dlp's JS challenge solver runtime), and
 * rustypipe-botguard (pinned release, for minting YouTube po_tokens).
 *
 * <p>Binaries are downloaded on first use into
 * {@code <gameDir>/webstreamer/binaries/<tool>/<version>/} with SHA-256
 * verification before installation, mirroring the approach of WATERMeDIA's
 * Binaries module. A per-tool {@code current.properties} record
 * (version/origin/archive+executable hashes) makes installs atomic-ish and
 * lets a failed update check keep the verified cached copy.</p>
 */
public final class YtDlpProvisioner {

    private static final String YTDLP_API =
            "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest";
    private static final String DENO_VERSION = "2.9.8";
    private static final String BOTGUARD_VERSION = "v0.1.2";
    private static final String USER_AGENT = "WebStreamer (Minecraft mod)";

    private static final long MAX_DOWNLOAD_BYTES = 256L << 20;
    private static final long MAX_TEXT_BYTES = 4L << 20;

    // SHA-256 of the deno-<target>.zip archives for DENO_VERSION (pinned).
    private static final Map<String, String> DENO_SHA256 = Map.of(
            "aarch64-apple-darwin", "9f0bf660393da2eaff044cdc7444cb08c73f235849b61d224d825a194ce7c98e",
            "aarch64-pc-windows-msvc", "b413b92b735b50c198e8fe3b85af1aa50e29d5f72e229aab701d132286e14cef",
            "aarch64-unknown-linux-gnu", "d49596c20b9788cf8f5d8ddf644103d4bde56ed239753f0bdb92ba9361d51905",
            "x86_64-apple-darwin", "4b2f5edd2639b7470f034238b321d7002d8dfb4726d8558f52c17afac370eb2c",
            "x86_64-pc-windows-msvc", "cba84b26e0df5ae7f74fc66b86a95b866872a86292ebd84fa1e959927edd93bf",
            "x86_64-unknown-linux-gnu", "e890975bc2549807bbcc0b584ffafda72cc7c93349dd99c80483dd784f6c4609");

    // rustypipe-botguard v0.1.2 archives. Upstream publishes no digests, so
    // these pins are local trust anchors (same values WATERMeDIA ships).
    private record Pin(String url, String sha256) {
    }

    private static final Map<String, Pin> BOTGUARD_PINS = Map.of(
            "windows-x86_64", new Pin(
                    "https://codeberg.org/ThetaDev/rustypipe-botguard/releases/download/v0.1.2/rustypipe-botguard-v0.1.2-x86_64-pc-windows-msvc.zip",
                    "edb9e482ca77e3e4ecd4a2d3270f58c9169f03770db1568b3429cc8cf4c4b279"),
            "linux-x86_64", new Pin(
                    "https://codeberg.org/ThetaDev/rustypipe-botguard/releases/download/v0.1.2/rustypipe-botguard-v0.1.2-x86_64-unknown-linux-gnu.tar.xz",
                    "4f2ec561e8f9fadece7deadc6ce0624fbdedd852222c3eb194c22153b1323129"),
            "linux-aarch64", new Pin(
                    "https://codeberg.org/ThetaDev/rustypipe-botguard/releases/download/v0.1.2/rustypipe-botguard-v0.1.2-aarch64-unknown-linux-gnu.tar.xz",
                    "4d038857374a69aea9be8ded981d93a776dc88d4e254f5c6d292746099abf69a"),
            "macos-x86_64", new Pin(
                    "https://codeberg.org/ThetaDev/rustypipe-botguard/releases/download/v0.1.2/rustypipe-botguard-v0.1.2-x86_64-apple-darwin.tar.xz",
                    "8cfb319de5498dee5fb9ce5c88587e7bacab59e0550a38c9ad52dae840249cef"),
            "macos-aarch64", new Pin(
                    "https://codeberg.org/ThetaDev/rustypipe-botguard/releases/download/v0.1.2/rustypipe-botguard-v0.1.2-aarch64-apple-darwin.tar.xz",
                    "472905be9612edec129690d62d4db0321d1f30a548e59f68f89b7374fad9606e"));

    private final Path root;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            // HTTP/1.1: some file hosts (Codeberg) cancel HTTP/2 streams
            // mid-download; these are bulk files, 1.1 is fine and sturdier.
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    private volatile Path resolvedYtDlp;
    private volatile Path resolvedDeno;
    private volatile Path resolvedBotGuard;

    public YtDlpProvisioner() {
        this(FabricLoader.getInstance().getGameDir().resolve("webstreamer").resolve("binaries"));
    }

    YtDlpProvisioner(Path root) {
        this.root = root;
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Return the yt-dlp executable, downloading/verifying the latest release
     * on first use (cached across calls in this JVM). Falls back to the
     * verified cached copy when the update check fails.
     */
    public synchronized Path ytDlpExecutable() throws IOException, InterruptedException {
        if (this.resolvedYtDlp != null) {
            return this.resolvedYtDlp;
        }
        String asset = switch (platformKey()) {
            case "windows-x86_64" -> "yt-dlp.exe";
            case "windows-aarch64" -> "yt-dlp_arm64.exe";
            case "linux-x86_64" -> "yt-dlp_linux";
            case "linux-aarch64" -> "yt-dlp_linux_aarch64";
            case "macos-x86_64", "macos-aarch64" -> "yt-dlp_macos";
            default -> null;
        };
        if (asset == null) {
            throw new IOException("No yt-dlp asset for platform " + platformKey());
        }

        Record cached = loadRecord("yt-dlp");
        Release latest = null;
        Exception latestError = null;
        try {
            latest = fetchLatestYtDlp(asset);
        } catch (Exception e) {
            latestError = e;
        }
        if (latest != null && cached != null
                && latest.version().equals(cached.version)
                && latest.sha256().equals(cached.archiveSha256)) {
            this.resolvedYtDlp = cached.executable;
            return cached.executable;
        }
        if (latest == null) {
            if (cached != null) {
                WebStreamerMod.LOGGER.warn("[yt-dlp] Update check failed ({}), keeping cached {}",
                        latestError == null ? "unknown" : latestError.getMessage(), cached.version);
                this.resolvedYtDlp = cached.executable;
                return cached.executable;
            }
            throw new IOException("Failed to check latest yt-dlp release and no cached copy exists", latestError);
        }

        WebStreamerMod.LOGGER.info("[yt-dlp] Installing {} ...", latest.version());
        Path tmp = downloadVerified(latest.url(), latest.sha256());
        try {
            Path installed = install("yt-dlp", latest.version(), asset, tmp,
                    latest.url().toString(), latest.sha256());
            this.resolvedYtDlp = installed;
            return installed;
        } finally {
            deleteQuietly(tmp);
        }
    }

    /** Return the pinned Deno executable (downloaded/verified on first use). */
    public synchronized Path denoExecutable() throws IOException, InterruptedException {
        if (this.resolvedDeno != null) {
            return this.resolvedDeno;
        }
        String target = switch (platformKey()) {
            case "windows-x86_64" -> "x86_64-pc-windows-msvc";
            case "windows-aarch64" -> "aarch64-pc-windows-msvc";
            case "linux-x86_64" -> "x86_64-unknown-linux-gnu";
            case "linux-aarch64" -> "aarch64-unknown-linux-gnu";
            case "macos-x86_64" -> "x86_64-apple-darwin";
            case "macos-aarch64" -> "aarch64-apple-darwin";
            default -> null;
        };
        String sha = target != null ? DENO_SHA256.get(target) : null;
        if (target == null || sha == null) {
            throw new IOException("No pinned Deno for platform " + platformKey());
        }
        String exeName = platformKey().startsWith("windows") ? "deno.exe" : "deno";
        Record cached = loadRecord("deno");
        if (cached != null && DENO_VERSION.equals(cached.version) && sha.equals(cached.archiveSha256)) {
            this.resolvedDeno = cached.executable;
            return cached.executable;
        }
        URI url = URI.create("https://github.com/denoland/deno/releases/download/v"
                + DENO_VERSION + "/deno-" + target + ".zip");
        WebStreamerMod.LOGGER.info("[deno] Installing {} ...", DENO_VERSION);
        Path tmp = downloadVerified(url, sha);
        Path staged = null;
        try {
            staged = stagingFile();
            extractZipEntry(tmp, exeName, staged);
            Path installed = install("deno", DENO_VERSION, exeName, staged, url.toString(), sha);
            this.resolvedDeno = installed;
            return installed;
        } finally {
            deleteQuietly(tmp);
            deleteQuietly(staged);
        }
    }

    /** Return the pinned rustypipe-botguard executable (downloaded/verified on first use). */
    public synchronized Path botGuardExecutable() throws IOException, InterruptedException {
        if (this.resolvedBotGuard != null) {
            return this.resolvedBotGuard;
        }
        Pin pin = BOTGUARD_PINS.get(platformKey());
        if (pin == null) {
            throw new IOException("No pinned rustypipe-botguard for platform " + platformKey());
        }
        String exeName = platformKey().startsWith("windows")
                ? "rustypipe-botguard.exe" : "rustypipe-botguard";
        Record cached = loadRecord("rustypipe-botguard");
        if (cached != null && BOTGUARD_VERSION.equals(cached.version)
                && pin.sha256().equals(cached.archiveSha256)) {
            this.resolvedBotGuard = cached.executable;
            return cached.executable;
        }
        WebStreamerMod.LOGGER.info("[BotGuard] Installing rustypipe-botguard {} ...", BOTGUARD_VERSION);
        Path tmp = downloadVerified(URI.create(pin.url()), pin.sha256());
        Path staged = null;
        try {
            staged = stagingFile();
            if (pin.url().endsWith(".zip")) {
                extractZipEntry(tmp, exeName, staged);
            } else {
                extractTarXzEntry(tmp, exeName, staged);
            }
            Path installed = install("rustypipe-botguard", BOTGUARD_VERSION, exeName, staged,
                    pin.url(), pin.sha256());
            this.resolvedBotGuard = installed;
            return installed;
        } finally {
            deleteQuietly(tmp);
            deleteQuietly(staged);
        }
    }

    /** Snapshot cache file for a botguard executable (keyed by its SHA-256). */
    public Path botGuardSnapshot(Path exe) throws IOException {
        Path dir = this.root.resolve("rustypipe-botguard").resolve("snapshots");
        Files.createDirectories(dir);
        return dir.resolve(sha256(exe) + ".bin");
    }

    /** yt-dlp's own cache directory (kept hermetic under our binaries root). */
    public Path ytDlpCacheDir() throws IOException {
        Path dir = this.root.resolve("yt-dlp-cache");
        Files.createDirectories(dir);
        return dir;
    }

    // -------------------------------------------------------------------------
    // Platform mapping
    // -------------------------------------------------------------------------

    /** e.g. {@code linux-x86_64}, {@code windows-aarch64}; null when unsupported. */
    static String platformKey() {
        String os = System.getProperty("os.name", "").toLowerCase();
        String arch = System.getProperty("os.arch", "").toLowerCase();
        String osPart;
        if (os.contains("win")) {
            osPart = "windows";
        } else if (os.contains("mac") || os.contains("darwin")) {
            osPart = "macos";
        } else if (os.contains("linux")) {
            osPart = "linux";
        } else {
            return null;
        }
        String archPart;
        if (arch.equals("amd64") || arch.equals("x86_64") || arch.equals("x86-64")) {
            archPart = "x86_64";
        } else if (arch.equals("aarch64") || arch.equals("arm64")) {
            archPart = "aarch64";
        } else {
            return null;
        }
        return osPart + "-" + archPart;
    }

    // -------------------------------------------------------------------------
    // Install records
    // -------------------------------------------------------------------------

    private static final class Record {
        String version;
        String name;
        String origin;
        String archiveSha256;
        String executableSha256;
        Path executable;
    }

    private Record loadRecord(String tool) {
        try {
            Path file = this.root.resolve(tool).resolve("current.properties");
            if (!Files.isRegularFile(file)) {
                return null;
            }
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(file)) {
                props.load(in);
            }
            Record r = new Record();
            r.version = props.getProperty("version", "");
            r.name = props.getProperty("name", "");
            r.origin = props.getProperty("origin", "");
            r.archiveSha256 = props.getProperty("archive.sha256", "");
            r.executableSha256 = props.getProperty("executable.sha256", "");
            if (r.version.isBlank() || r.name.isBlank() || r.executableSha256.isBlank()) {
                return null;
            }
            r.executable = this.root.resolve(tool).resolve(r.version).resolve(r.name);
            if (!Files.isRegularFile(r.executable)
                    || !sha256(r.executable).equalsIgnoreCase(r.executableSha256)) {
                WebStreamerMod.LOGGER.debug("[binaries] Cached {} failed verification, will reinstall", tool);
                return null;
            }
            return r;
        } catch (Exception e) {
            WebStreamerMod.LOGGER.debug("[binaries] Could not load {} record: {}", tool, e.getMessage());
            return null;
        }
    }

    private Path install(String tool, String version, String exeName, Path stagedExe,
                         String origin, String archiveSha256) throws IOException {
        Path dir = this.root.resolve(tool).resolve(version);
        Files.createDirectories(dir);
        Path target = dir.resolve(exeName);
        if (!stagedExe.toAbsolutePath().equals(target.toAbsolutePath())) {
            Files.move(stagedExe, target, StandardCopyOption.REPLACE_EXISTING);
        }
        makeExecutable(target);
        String exeSha = sha256(target);

        Properties props = new Properties();
        props.setProperty("version", version);
        props.setProperty("name", exeName);
        props.setProperty("origin", origin);
        props.setProperty("archive.sha256", archiveSha256);
        props.setProperty("executable.sha256", exeSha);
        Path recordFile = this.root.resolve(tool).resolve("current.properties");
        Path recordTmp = recordFile.resolveSibling("current.properties.tmp");
        try (OutputStream out = Files.newOutputStream(recordTmp)) {
            props.store(out, tool);
        }
        try {
            Files.move(recordTmp, recordFile,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(recordTmp, recordFile, StandardCopyOption.REPLACE_EXISTING);
        }

        cleanupOldVersions(tool, version);
        WebStreamerMod.LOGGER.info("[binaries] Verified install: {} {} -> {}", tool, version, target);
        return target;
    }

    private void cleanupOldVersions(String tool, String keepVersion) {
        Path toolDir = this.root.resolve(tool);
        try (var stream = Files.list(toolDir)) {
            for (Path dir : stream.toList()) {
                if (Files.isDirectory(dir) && !dir.getFileName().toString().equals(keepVersion)
                        && !dir.getFileName().toString().equals("snapshots")) {
                    deleteRecursively(dir);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void deleteRecursively(Path dir) {
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                deleteQuietly(p);
            }
        } catch (Exception ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // Downloads (HTTPS only, SHA-256 verified, size-capped)
    // -------------------------------------------------------------------------

    private record Release(String version, URI url, String sha256) {
    }

    private Release fetchLatestYtDlp(String assetName) throws IOException, InterruptedException {
        String jsonText = fetchText(URI.create(YTDLP_API), MAX_TEXT_BYTES);
        JsonObject release = new com.google.gson.Gson().fromJson(jsonText, JsonObject.class);
        if (release == null || !release.has("tag_name") || !release.has("assets")) {
            throw new IOException("Unexpected GitHub release response");
        }
        String version = release.get("tag_name").getAsString();
        URI assetUrl = null;
        URI sumsUrl = null;
        String assetDigest = null;
        JsonArray assets = release.getAsJsonArray("assets");
        for (JsonElement el : assets) {
            JsonObject a = el.getAsJsonObject();
            String name = a.has("name") ? a.get("name").getAsString() : null;
            String url = a.has("browser_download_url") ? a.get("browser_download_url").getAsString() : null;
            if (url == null) {
                continue;
            }
            if (assetName.equals(name)) {
                assetUrl = URI.create(url);
                if (a.has("digest") && !a.get("digest").isJsonNull()) {
                    assetDigest = a.get("digest").getAsString();
                }
            } else if ("SHA2-256SUMS".equals(name)) {
                sumsUrl = URI.create(url);
            }
        }
        if (assetUrl == null || sumsUrl == null) {
            throw new IOException("Latest yt-dlp release lacks " + assetName + " or SHA2-256SUMS");
        }
        String sums = fetchText(sumsUrl, 1L << 20);
        String expected = null;
        for (String line : sums.split("\\R")) {
            String[] parts = line.trim().split("\\s+", 2);
            if (parts.length < 2) {
                continue;
            }
            String name = parts[1].startsWith("*") ? parts[1].substring(1) : parts[1];
            if (assetName.equals(name)) {
                if (expected != null) {
                    throw new IOException("Duplicate checksum for " + assetName);
                }
                expected = parts[0].toLowerCase();
            }
        }
        if (expected == null || !expected.matches("[0-9a-f]{64}")) {
            throw new IOException("No valid checksum for " + assetName + " in SHA2-256SUMS");
        }
        if (assetDigest != null && !assetDigest.equalsIgnoreCase("sha256:" + expected)) {
            throw new IOException("GitHub asset digest disagrees with SHA2-256SUMS for " + assetName);
        }
        requireHttps(assetUrl);
        return new Release(version, assetUrl, expected);
    }

    private Path downloadVerified(URI url, String expectedSha256) throws IOException, InterruptedException {
        requireHttps(url);
        Path staging = stagingDir();
        Path tmp = Files.createTempFile(staging, "dl-", ".tmp");
        HttpRequest request = HttpRequest.newBuilder(url)
                .header("User-Agent", USER_AGENT)
                .timeout(Duration.ofMinutes(3))
                .GET()
                .build();
        HttpResponse<InputStream> response = this.http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            deleteQuietly(tmp);
            throw new IOException("HTTP " + response.statusCode() + " downloading " + url);
        }
        MessageDigest digest = newDigest();
        long total = 0;
        try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_DOWNLOAD_BYTES) {
                    throw new IOException("Download exceeds size cap: " + url);
                }
                digest.update(buf, 0, n);
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            deleteQuietly(tmp);
            throw e;
        }
        String actual = HexFormat.of().formatHex(digest.digest());
        if (!actual.equalsIgnoreCase(expectedSha256)) {
            deleteQuietly(tmp);
            throw new IOException("SHA-256 mismatch for " + url
                    + " (expected " + expectedSha256 + ", got " + actual + ")");
        }
        return tmp;
    }

    private String fetchText(URI url, long maxBytes) throws IOException, InterruptedException {
        requireHttps(url);
        HttpRequest request = HttpRequest.newBuilder(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/vnd.github+json")
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        HttpResponse<InputStream> response = this.http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode() + " fetching " + url);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = response.body()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > maxBytes) {
                    throw new IOException("Response exceeds size cap: " + url);
                }
                out.write(buf, 0, n);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static void requireHttps(URI url) throws IOException {
        if (url == null || !"https".equalsIgnoreCase(url.getScheme())
                || url.getHost() == null || url.getUserInfo() != null) {
            throw new IOException("Refusing non-HTTPS or credentialed URL: " + url);
        }
    }

    // -------------------------------------------------------------------------
    // Archive extraction (single named entry only)
    // -------------------------------------------------------------------------

    private static void extractZipEntry(Path archive, String exeName, Path dest) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            List<ZipEntry> matches = new ArrayList<>();
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String simple = e.getName().replace('\\', '/');
                int slash = simple.lastIndexOf('/');
                if (slash >= 0) {
                    simple = simple.substring(slash + 1);
                }
                if (!e.isDirectory() && exeName.equals(simple)) {
                    matches.add(e);
                }
            }
            if (matches.size() != 1) {
                throw new IOException("Expected exactly one '" + exeName + "' entry in " + archive
                        + ", found " + matches.size());
            }
            ZipEntry entry = matches.get(0);
            if (entry.getSize() > MAX_DOWNLOAD_BYTES) {
                throw new IOException("Entry '" + exeName + "' exceeds size cap");
            }
            CRC32 crc = new CRC32();
            long total = 0;
            try (InputStream in = zip.getInputStream(entry); OutputStream out = Files.newOutputStream(dest)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_DOWNLOAD_BYTES) {
                        throw new IOException("Entry '" + exeName + "' exceeds size cap");
                    }
                    crc.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            if (entry.getSize() >= 0 && total != entry.getSize()) {
                throw new IOException("Truncated '" + exeName + "' entry in " + archive);
            }
            if (entry.getCrc() != -1 && crc.getValue() != entry.getCrc()) {
                throw new IOException("CRC mismatch for '" + exeName + "' in " + archive);
            }
        }
    }

    private static void extractTarXzEntry(Path archive, String exeName, Path dest) throws IOException {
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(archive));
             XZInputStream in = new XZInputStream(raw)) {
            byte[] header = new byte[512];
            byte[] buf = new byte[64 * 1024];
            while (true) {
                int read = in.readNBytes(header, 0, header.length);
                if (read == 0) {
                    break; // clean EOF without finding the entry
                }
                if (read < header.length) {
                    throw new IOException("Truncated tar.xz archive: " + archive);
                }
                boolean zeroBlock = true;
                for (byte b : header) {
                    if (b != 0) {
                        zeroBlock = false;
                        break;
                    }
                }
                if (zeroBlock) {
                    break;
                }
                verifyTarChecksum(header, archive);
                String name = tarString(header, 0, 100);
                String prefix = tarString(header, 345, 155);
                if (!prefix.isEmpty()) {
                    name = prefix + "/" + name;
                }
                long size = tarOctal(header, 124, 12);
                int type = header[156] & 0xFF;
                String simple = name.replace('\\', '/');
                int slash = simple.lastIndexOf('/');
                if (slash >= 0) {
                    simple = simple.substring(slash + 1);
                }
                boolean regular = type == 0 || type == '0';
                if (regular && exeName.equals(simple)) {
                    if (size <= 0 || size > MAX_DOWNLOAD_BYTES) {
                        throw new IOException("Entry '" + exeName + "' has invalid size " + size);
                    }
                    long remaining = size;
                    try (OutputStream out = Files.newOutputStream(dest)) {
                        while (remaining > 0) {
                            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                            if (n == -1) {
                                throw new IOException("Truncated '" + exeName + "' entry in " + archive);
                            }
                            out.write(buf, 0, n);
                            remaining -= n;
                        }
                    }
                    return; // archive SHA-256 was already verified before extraction
                }
                long padded = ((size + 511) / 512) * 512;
                if (padded > 0) {
                    in.skipNBytes(padded);
                }
            }
            throw new IOException("Entry '" + exeName + "' not found in " + archive);
        }
    }

    private static void verifyTarChecksum(byte[] header, Path archive) throws IOException {
        long sum = 0;
        for (int i = 0; i < 512; i++) {
            sum += (i >= 148 && i < 156) ? 32L : (header[i] & 0xFF);
        }
        long expected = tarOctal(header, 148, 8);
        if (sum != expected) {
            throw new IOException("Tar header checksum mismatch in " + archive);
        }
    }

    private static String tarString(byte[] header, int offset, int length) {
        int end = offset;
        while (end < offset + length && header[end] != 0) {
            end++;
        }
        return new String(header, offset, end - offset, StandardCharsets.UTF_8).trim();
    }

    private static long tarOctal(byte[] header, int offset, int length) {
        String s = new String(header, offset, length, StandardCharsets.US_ASCII)
                .trim().replace("\0", "");
        if (s.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(s, 8);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // -------------------------------------------------------------------------
    // Small helpers
    // -------------------------------------------------------------------------

    private Path stagingDir() throws IOException {
        Path dir = this.root.resolve(".staging");
        Files.createDirectories(dir);
        return dir;
    }

    private Path stagingFile() throws IOException {
        return Files.createTempFile(stagingDir(), "exe-", ".tmp");
    }

    private static void makeExecutable(Path exe) {
        try {
            if (!System.getProperty("os.name", "").toLowerCase().contains("win")) {
                Files.setPosixFilePermissions(exe, EnumSet.of(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_READ,
                        PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ,
                        PosixFilePermission.OTHERS_EXECUTE));
                return;
            }
        } catch (Exception ignored) {
        }
        exe.toFile().setExecutable(true);
    }

    private static String sha256(Path file) throws IOException {
        MessageDigest digest = newDigest();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (Exception ignored) {
        }
    }
}
