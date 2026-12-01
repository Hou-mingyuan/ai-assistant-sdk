import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** Installs only the Spring Framework modules from the verified public ltslab release. */
class InstallSpringLts {
    private static final String VERSION = "6.2.19-ltslab.1";
    private static final String RELEASE = "3.5.16-ltslab.2";
    private static final String URL = "https://github.com/ltslab/lts-for-spring/releases/download/"
            + RELEASE + "/lts-for-spring-" + RELEASE + ".zip";
    private static final String SHA256 =
            "6beea4140d21d02c9d1962fb642bd11cccabc6bf458b0e9286937275b5f58e2a";
    private static final Pattern MODULE = Pattern.compile("repository/org/springframework/"
            + "(spring-[a-z0-9-]+)/" + Pattern.quote(VERSION) + "/\\1-" + Pattern.quote(VERSION)
            + "(?:-sources)?\\.(?:jar|pom|module)");

    public static void main(String[] args) throws Exception {
        if (args.length > 2) {
            throw new IllegalArgumentException("Usage: java scripts/InstallSpringLts.java [local-repository [release.zip]]");
        }
        var temp = Files.createTempDirectory("spring-lts-");
        var download = temp.resolve("release.zip");
        var settingsOutput = temp.resolve("repository.txt");
        try {
            Path repository;
            if (args.length > 0) {
                repository = Path.of(args[0]).toAbsolutePath();
            } else {
                // Resolve user/global settings outside the project, before Maven needs its BOM.
                var maven = System.getProperty("os.name").startsWith("Windows") ? "mvn.cmd" : "mvn";
                run(temp, maven, "-q", "-N", "org.apache.maven.plugins:maven-help-plugin:3.5.1:evaluate",
                        "-Dexpression=settings.localRepository", "-Doutput=" + settingsOutput);
                repository = Path.of(Files.readString(settingsOutput).trim());
            }
            var archive = args.length == 2 ? Path.of(args[1]) : download;
            if (archive.equals(download)) {
                run(temp, "curl", "--fail", "--location", "--silent", "--show-error", "--retry", "3",
                        "--proto", "=https", "--proto-redir", "=https", "--output", download.toString(), URL);
            }
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(archive), digest)) {
                input.transferTo(java.io.OutputStream.nullOutputStream());
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(SHA256)) {
                throw new IOException("SHA-256 mismatch for the Spring LTS release");
            }
            try (var zip = new ZipFile(archive.toFile())) {
                for (var entry : java.util.Collections.list(zip.entries())) {
                    if (!MODULE.matcher(entry.getName()).matches()) continue;
                    var target = repository.resolve(entry.getName().substring("repository/".length()));
                    Files.createDirectories(target.getParent());
                    var staging = Files.createTempFile(target.getParent(), ".spring-lts-", ".tmp");
                    try (var in = zip.getInputStream(entry)) {
                        Files.copy(in, staging, StandardCopyOption.REPLACE_EXISTING);
                        Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(staging);
                    }
                }
            }
            System.out.println("Verified Spring Framework " + VERSION + " in " + repository);
        } finally {
            Files.deleteIfExists(settingsOutput);
            Files.deleteIfExists(download);
            Files.deleteIfExists(temp);
        }
    }

    private static void run(Path directory, String... command) throws Exception {
        var process = new ProcessBuilder(command).directory(directory.toFile()).inheritIO().start();
        if (process.waitFor() != 0) throw new IOException(command[0] + " failed");
    }
}
