package hu.due.rewear.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Properties;
import java.util.UUID;

/** Station private keys live beside the database, outside the restorable backup bundle. */
public final class StationSigningKeys {
    private final Path directory;

    public StationSigningKeys(Path database) {
        directory = database.resolveSibling("." + database.getFileName() + "-station-keys");
    }

    /** The caller holds the workspace database writer reservation when creating a key. */
    public KeyPair loadOrCreate(UUID station, boolean createIfMissing) {
        try {
            Files.createDirectories(directory);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Station key directory must be a regular directory.");
            }
            OwnerOnlyFiles.restrictToOwner(directory, "rwx------");
            Path file = directory.resolve(station + ".properties");
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                if (!createIfMissing) {
                    throw new IOException("Restore the signing key for this station.");
                }
                write(file, KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Station key must be a regular file.");
            }
            OwnerOnlyFiles.restrictToOwner(file, "rw-------");
            var properties = new Properties();
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                properties.load(input);
            }
            var decoder = Base64.getDecoder();
            var factory = KeyFactory.getInstance("Ed25519");
            return new KeyPair(
                    factory.generatePublic(new X509EncodedKeySpec(decoder.decode(properties.getProperty("public", "")))),
                    factory.generatePrivate(new PKCS8EncodedKeySpec(decoder.decode(properties.getProperty("private", "")))));
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not access the station signing key.", ex);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalStateException("Could not read the station signing key.", ex);
        }
    }

    private void write(Path file, KeyPair key) throws IOException {
        var encoder = Base64.getEncoder();
        var properties = new Properties();
        properties.setProperty("public", encoder.encodeToString(key.getPublic().getEncoded()));
        properties.setProperty("private", encoder.encodeToString(key.getPrivate().getEncoded()));
        Path staged = Files.createTempFile(directory, ".station-", ".tmp");
        try {
            OwnerOnlyFiles.restrictToOwner(staged, "rw-------");
            try (var output = Files.newOutputStream(staged)) {
                properties.store(output, "ReWear WMS local station signing key");
            }
            try {
                Files.move(staged, file, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(staged, file);
            }
        } finally {
            Files.deleteIfExists(staged);
        }
    }
}
