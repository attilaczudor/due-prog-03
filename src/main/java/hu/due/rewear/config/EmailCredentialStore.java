package hu.due.rewear.config;

import hu.due.rewear.model.EmailSettings;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

/** Stores workspace-only mail passwords under the revision referenced by the database. */
public final class EmailCredentialStore {
    private final Path directory;

    public EmailCredentialStore(Path databasePath) {
        this.directory = databasePath.resolveSibling("." + databasePath.getFileName() + "-mail-credentials");
    }

    /** Publishes a new revision before the database starts referring to it. */
    public String publish(EmailSettings settings) {
        String revision = UUID.randomUUID().toString();
        Properties properties = new Properties();
        Gateway.smtp(settings).write(properties, "smtp", settings.smtpPassword());
        Gateway.imap(settings).write(properties, "imap", settings.imapPassword());
        try {
            Files.createDirectories(directory);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("The local mail credential folder must be a regular directory.");
            }
            restrictToOwner(directory, "rwx------");
            Path staged = Files.createTempFile(directory, ".mail-", ".tmp");
            try {
                restrictToOwner(staged, "rw-------");
                try (var channel = FileChannel.open(staged, StandardOpenOption.WRITE);
                     var output = Channels.newOutputStream(channel)) {
                    properties.store(output, "ReWear WMS local mail credentials");
                    channel.force(true);
                }
                try {
                    Files.move(staged, file(revision), StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(staged, file(revision));
                }
            } finally {
                Files.deleteIfExists(staged);
            }
            return revision;
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not save mail credentials with owner-only access.", ex);
        }
    }

    public EmailSettings read(String revision, EmailSettings settings) {
        if (!isRevision(revision) || !Files.isRegularFile(file(revision), LinkOption.NOFOLLOW_LINKS)) {
            return settings.withPasswords("", "");
        }
        Properties properties = new Properties();
        try (var input = Files.newInputStream(file(revision), LinkOption.NOFOLLOW_LINKS)) {
            properties.load(input);
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not read local mail credentials.", ex);
        }
        return settings.withPasswords(Gateway.smtp(settings).read(properties, "smtp"),
                Gateway.imap(settings).read(properties, "imap"));
    }

    /** The caller holds the database write reservation, so a save cannot publish another revision here. */
    public void discardUnused(String activeRevision) {
        if (!Files.isDirectory(directory)) return;
        try (var files = Files.list(directory)) {
            for (Path candidate : files.toList()) {
                String name = candidate.getFileName().toString();
                if (name.endsWith(".properties") && isRevision(name.substring(0, name.length() - ".properties".length()))
                        && !name.equals(activeRevision + ".properties")) {
                    Files.deleteIfExists(candidate);
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not discard old local mail credentials.", ex);
        }
    }

    private Path file(String revision) {
        return directory.resolve(revision + ".properties");
    }

    private static boolean isRevision(String value) {
        if (value == null) return false;
        try {
            return UUID.fromString(value).toString().equals(value);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static void restrictToOwner(Path path, String posixMode) throws IOException {
        var posix = Files.getFileAttributeView(path, PosixFileAttributeView.class);
        if (posix != null) {
            posix.setPermissions(PosixFilePermissions.fromString(posixMode));
            return;
        }
        var acl = Files.getFileAttributeView(path, AclFileAttributeView.class);
        if (acl == null) throw new IOException("Owner-only file permissions are unavailable.");
        acl.setAcl(List.of(AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(acl.getOwner())
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .build()));
    }

    private record Gateway(String host, int port, String security, String username) {
        static Gateway smtp(EmailSettings settings) {
            return new Gateway(settings.smtpHost(), settings.smtpPort(), settings.smtpSecurity(), settings.smtpUsername());
        }

        static Gateway imap(EmailSettings settings) {
            return new Gateway(settings.imapHost(), settings.imapPort(), settings.imapSecurity(), settings.imapUsername());
        }

        void write(Properties p, String protocol, String password) {
            p.setProperty(protocol + ".host", host);
            p.setProperty(protocol + ".port", Integer.toString(port));
            p.setProperty(protocol + ".security", security);
            p.setProperty(protocol + ".user", username);
            p.setProperty(protocol + ".password", password);
        }

        String read(Properties p, String protocol) {
            if (host.equals(p.getProperty(protocol + ".host"))
                    && Integer.toString(port).equals(p.getProperty(protocol + ".port"))
                    && security.equals(p.getProperty(protocol + ".security"))
                    && username.equals(p.getProperty(protocol + ".user"))) {
                return p.getProperty(protocol + ".password", "");
            }
            return "";
        }
    }
}
