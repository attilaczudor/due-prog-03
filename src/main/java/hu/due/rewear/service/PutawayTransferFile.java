package hu.due.rewear.service;

import hu.due.rewear.dao.DaoDateUtil;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.service.LocalPutawayExchange.LocalMove;
import hu.due.rewear.service.LocalPutawayExchange.Move;
import hu.due.rewear.service.LocalPutawayExchange.Station;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

final class PutawayTransferFile {
    private static final String VERSION = "REWEAR PUTAWAY 1";
    private static final int SIGNATURE_BYTES = 64;
    private static final int MAX_FILE_BYTES = 400_000;
    private static final int MAX_FIELD_LENGTH = 256;

    record Batch(Station sender, UUID recipient, long after, List<LocalMove> moves) {
        Batch {
            moves = List.copyOf(moves);
        }

        long end() {
            return moves.isEmpty() ? after : moves.get(moves.size() - 1).cursor();
        }
    }

    private PutawayTransferFile() {}

    static void write(Path path, Batch batch, PrivateKey key) throws IOException {
        var output = new ByteArrayOutputStream();
        try (var fields = new DataOutputStream(output)) {
            fields.writeUTF(VERSION);
            fields.writeUTF(batch.sender().siteId().toString());
            fields.writeUTF(batch.sender().stationId().toString());
            fields.writeUTF(batch.recipient().toString());
            fields.writeLong(batch.after());
            fields.writeInt(batch.moves().size());
            for (var entry : batch.moves()) {
                Move move = entry.move();
                fields.writeLong(entry.cursor());
                fields.writeUTF(move.operationId().toString());
                fields.writeUTF(checkedField(move.packageQr()));
                fields.writeUTF(checkedField(move.fromLocation()));
                fields.writeUTF(checkedField(move.toLocation()));
                fields.writeUTF(checkedField(move.actorUsername()));
                fields.writeLong(move.priorMovements());
                fields.writeUTF(DaoDateUtil.format(move.occurredAt()));
            }
        }
        byte[] payload = output.toByteArray();
        byte[] signature;
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(payload);
            signature = signer.sign();
        } catch (GeneralSecurityException ex) {
            throw new IOException("Could not sign the putaway transfer.", ex);
        }
        if (payload.length + signature.length > MAX_FILE_BYTES) {
            throw new IOException("Putaway transfer is too large.");
        }
        Path target = path.toAbsolutePath();
        Path staged = Files.createTempFile(target.getParent(), ".putaway-", ".tmp");
        try {
            try (var file = Files.newOutputStream(staged)) {
                file.write(payload);
                file.write(signature);
            }
            Files.move(staged, target);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    static byte[] read(Path path) throws IOException {
        try (var input = Files.newInputStream(path)) {
            byte[] contents = input.readNBytes(MAX_FILE_BYTES + 1);
            if (contents.length > MAX_FILE_BYTES || contents.length <= SIGNATURE_BYTES) {
                throw new IOException("Invalid putaway transfer size.");
            }
            return contents;
        }
    }

    static Station sender(byte[] contents) throws IOException {
        try (var fields = payload(contents)) {
            return consumeSender(fields);
        }
    }

    static Batch verify(byte[] contents, PublicKey key) throws IOException {
        int length = contents.length - SIGNATURE_BYTES;
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(contents, 0, length);
            if (!verifier.verify(Arrays.copyOfRange(contents, length, contents.length))) {
                throw UserFacingException.io("error.putaway.signature_mismatch",
                        "Putaway transfer signature does not match the trusted station.");
            }
        } catch (GeneralSecurityException ex) {
            throw new IOException("Could not verify the putaway transfer.", ex);
        }
        try (var fields = payload(contents)) {
            Station sender = consumeSender(fields);
            UUID recipient = UUID.fromString(fields.readUTF());
            long after = fields.readLong();
            int count = fields.readInt();
            if (after < 0 || count < 1 || count > LocalPutawayExchange.BATCH_SIZE) {
                throw new IOException("Invalid putaway transfer range.");
            }
            List<LocalMove> moves = new ArrayList<>();
            long last = after;
            for (int i = 0; i < count; i++) {
                long cursor = fields.readLong();
                if (cursor <= last) {
                    throw new IOException("Putaway operations are out of sequence.");
                }
                var move = new Move(sender, UUID.fromString(fields.readUTF()), checkedField(fields.readUTF()),
                        checkedField(fields.readUTF()), checkedField(fields.readUTF()), checkedField(fields.readUTF()),
                        fields.readLong(), Instant.parse(fields.readUTF()));
                moves.add(new LocalMove(cursor, move));
                last = cursor;
            }
            if (fields.read() != -1) {
                throw new IOException("Unexpected data after the putaway operations.");
            }
            return new Batch(sender, recipient, after, moves);
        } catch (RuntimeException ex) {
            throw new IOException("Invalid putaway transfer data.", ex);
        }
    }

    private static DataInputStream payload(byte[] contents) {
        return new DataInputStream(new ByteArrayInputStream(contents, 0, contents.length - SIGNATURE_BYTES));
    }

    private static Station consumeSender(DataInputStream fields) throws IOException {
        if (!VERSION.equals(fields.readUTF())) {
            throw new IOException("Unsupported putaway transfer version.");
        }
        try {
            return new Station(UUID.fromString(fields.readUTF()), UUID.fromString(fields.readUTF()));
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid putaway transfer station.", ex);
        }
    }

    private static String checkedField(String field) throws IOException {
        if (field.isBlank() || field.length() > MAX_FIELD_LENGTH
                || field.chars().anyMatch(Character::isISOControl)) {
            throw new IOException("Invalid putaway transfer field.");
        }
        return field;
    }
}
