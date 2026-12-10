package hu.due.rewear.service;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.config.StationSigningKeys;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.service.LocalPutawayExchange.Move;
import hu.due.rewear.service.LocalPutawayExchange.Outcome;
import hu.due.rewear.service.LocalPutawayExchange.Station;
import hu.due.rewear.service.PutawayTransferFile.Batch;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Supervisor-controlled exchange of signed putaway batches between offline workspaces. */
public final class PutawayTransfer {
    private static final String OWN_KEY = "putaway.exchange.signing-public";

    public record Peer(UUID stationId, long receivedCursor) {
        @Override public String toString() { return stationId.toString(); }
    }

    public record ExportResult(int count, long lastCursor) {}
    public record ImportResult(int applied, int held, long receivedCursor) {}

    /** A checked file kept in memory so the approved operations are the ones that get imported. */
    public static final class Preview {
        private final byte[] bytes;
        private final Batch batch;

        private Preview(byte[] bytes, Batch batch) {
            this.bytes = bytes;
            this.batch = batch;
        }

        public UUID sender() { return batch.sender().stationId(); }
        public List<Move> moves() { return batch.moves().stream().map(LocalPutawayExchange.LocalMove::move).toList(); }
    }

    private record Contact(Station station, PublicKey key) {
        String code() {
            return station.siteId() + ":" + station.stationId() + ":" + encode(key);
        }

        static Contact parse(String code) {
            if (code == null || code.length() > 256) {
                throw UserFacingException.invalidInput("error.putaway.invalid_station", "Invalid station code.");
            }
            var parts = code.strip().split(":", -1);
            if (parts.length != 3) {
                throw UserFacingException.invalidInput("error.putaway.invalid_station", "Invalid station code.");
            }
            return new Contact(new Station(UUID.fromString(parts[0]), UUID.fromString(parts[1])), decode(parts[2]));
        }
    }

    private record Trusted(PublicKey key, long cursor) {}
    private record SignedExport(Batch batch, KeyPair key) {}

    private final DatabaseManager db;
    private final LocalPutawayExchange exchange;
    private final StationSigningKeys keys;

    public PutawayTransfer(DatabaseManager db, LocalPutawayExchange exchange) {
        this.db = db;
        this.exchange = exchange;
        keys = new StationSigningKeys(db.getDatabasePath());
    }

    public String stationCode() {
        exchange.requireSupervisor();
        return db.executeInImmediateTransaction(conn -> {
            Station local = LocalPutawayExchange.enrolledStation(conn);
            return new Contact(local, localKey(conn, local).getPublic()).code();
        });
    }

    public void trust(String code) {
        exchange.requireSupervisor();
        Contact contact = Contact.parse(code);
        db.executeInImmediateTransaction(conn -> {
            Station local = LocalPutawayExchange.enrolledStation(conn);
            checkPeer(local, contact.station());
            var existing = trusted(conn, contact.station());
            if (existing.isPresent()) {
                if (!encode(existing.get().key()).equals(encode(contact.key()))) {
                    throw UserFacingException.invalidInput("error.putaway.peer_key_changed",
                            "The enrolled peer already has a different signing key.");
                }
                return null;
            }
            try (var insert = conn.prepareStatement("""
                    INSERT INTO putaway_peer(site_id, station_id, public_key) VALUES (?,?,?)
                    """)) {
                insert.setString(1, local.siteId().toString());
                insert.setString(2, contact.station().stationId().toString());
                insert.setString(3, encode(contact.key()));
                insert.executeUpdate();
            }
            return null;
        });
    }

    public List<Peer> peers() {
        exchange.requireSupervisor();
        return db.executeInTransaction(conn -> {
            Station local = LocalPutawayExchange.enrolledStation(conn);
            try (var select = conn.prepareStatement("""
                    SELECT station_id, received_cursor FROM putaway_peer WHERE site_id = ? ORDER BY station_id
                    """)) {
                select.setString(1, local.siteId().toString());
                try (var rows = select.executeQuery()) {
                    List<Peer> peers = new ArrayList<>();
                    while (rows.next()) {
                        peers.add(new Peer(UUID.fromString(rows.getString(1)), rows.getLong(2)));
                    }
                    return List.copyOf(peers);
                }
            }
        });
    }

    public ExportResult exportTo(Path path, UUID recipient, long after) throws IOException {
        exchange.requireSupervisor();
        if (after < 0) throw new IllegalArgumentException("Invalid starting position.");
        var data = db.executeInImmediateTransaction(conn -> {
            Station local = LocalPutawayExchange.enrolledStation(conn);
            Station peer = new Station(local.siteId(), recipient);
            checkPeer(local, peer);
            requireTrusted(conn, peer);
            return new SignedExport(new Batch(local, recipient, after, exchange.outgoingAfter(conn, local, after)),
                    localKey(conn, local));
        });
        if (!data.batch().moves().isEmpty()) {
            PutawayTransferFile.write(path, data.batch(), data.key().getPrivate());
        }
        return new ExportResult(data.batch().moves().size(), data.batch().end());
    }

    public Preview preview(Path path) throws IOException {
        exchange.requireSupervisor();
        byte[] bytes = PutawayTransferFile.read(path);
        Station sender = PutawayTransferFile.sender(bytes);
        return db.executeInTransaction(conn -> {
            Station local = LocalPutawayExchange.enrolledStation(conn);
            checkPeer(local, sender);
            return new Preview(bytes, checkedBatch(bytes, local, requireTrusted(conn, sender)));
        });
    }

    public ImportResult receive(Preview preview) {
        var actor = exchange.requireSupervisor();
        return db.executeInImmediateTransaction(conn -> {
            Station local = LocalPutawayExchange.enrolledStation(conn);
            Station sender = preview.batch.sender();
            checkPeer(local, sender);
            Trusted peer = requireTrusted(conn, sender);
            Batch batch = checkedBatch(preview.bytes, local, peer);
            int applied = 0;
            int held = 0;
            for (var entry : batch.moves()) {
                var receipt = exchange.receive(conn, sender.stationId(), entry.move(), actor,
                        entry.cursor() <= peer.cursor());
                if (receipt.outcome() == Outcome.APPLIED) {
                    applied++;
                } else {
                    held++;
                }
            }
            long cursor = Math.max(peer.cursor(), batch.end());
            try (var update = conn.prepareStatement("""
                    UPDATE putaway_peer SET received_cursor = ? WHERE site_id = ? AND station_id = ?
                    """)) {
                update.setLong(1, cursor);
                update.setString(2, sender.siteId().toString());
                update.setString(3, sender.stationId().toString());
                update.executeUpdate();
            }
            return new ImportResult(applied, held, cursor);
        });
    }

    private static Batch checkedBatch(byte[] bytes, Station local, Trusted peer) {
        Batch batch;
        try {
            batch = PutawayTransferFile.verify(bytes, peer.key());
        } catch (IOException ex) {
            throw UserFacingException.invalidInput("error.putaway.invalid_file",
                    "The signed putaway file is invalid.", ex);
        }
        if (!local.stationId().equals(batch.recipient())) {
            throw UserFacingException.invalidInput("error.putaway.wrong_station",
                    "This file is addressed to a different station.");
        }
        if (batch.after() > peer.cursor()) {
            throw UserFacingException.invalidInput("error.putaway.earlier_transfer_required",
                    "An earlier putaway transfer is required.");
        }
        return batch;
    }

    private KeyPair localKey(Connection conn, Station local) throws SQLException {
        String pinned = null;
        try (var ps = conn.prepareStatement("SELECT setting_value FROM app_settings WHERE setting_key = ?")) {
            ps.setString(1, OWN_KEY);
            try (var row = ps.executeQuery()) {
                if (row.next()) pinned = row.getString(1);
            }
        }
        KeyPair key = keys.loadOrCreate(local.stationId(), pinned == null);
        String current = encode(key.getPublic());
        if (pinned != null) {
            if (!pinned.equals(current)) {
                throw UserFacingException.invalidState("error.putaway.restore_signing_key",
                        "Restore the signing key for this station.");
            }
        } else {
            try (var insert = conn.prepareStatement("INSERT INTO app_settings(setting_key, setting_value) VALUES (?,?)")) {
                insert.setString(1, OWN_KEY);
                insert.setString(2, current);
                insert.executeUpdate();
            }
        }
        return key;
    }

    private static void checkPeer(Station local, Station peer) {
        if (!local.siteId().equals(peer.siteId()) || local.stationId().equals(peer.stationId())) {
            throw UserFacingException.invalidInput("error.putaway.choose_other_station",
                    "Choose a different station at this site.");
        }
    }

    private static Trusted requireTrusted(Connection conn, Station sender) throws SQLException {
        return trusted(conn, sender).orElseThrow(() -> UserFacingException.invalidInput("error.putaway.station_not_trusted",
                "This warehouse station is not trusted."));
    }

    private static Optional<Trusted> trusted(Connection conn, Station station) throws SQLException {
        try (var select = conn.prepareStatement("""
                SELECT public_key, received_cursor FROM putaway_peer WHERE site_id = ? AND station_id = ?
                """)) {
            select.setString(1, station.siteId().toString());
            select.setString(2, station.stationId().toString());
            try (var rows = select.executeQuery()) {
                return rows.next() ? Optional.of(new Trusted(decode(rows.getString(1)), rows.getLong(2))) : Optional.empty();
            }
        }
    }

    private static PublicKey decode(String key) {
        try {
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(key)));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid station public key.", ex);
        }
    }

    private static String encode(PublicKey key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }
}
