package hu.due.rewear.fixtures;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.config.SchemaInitializer;

/** Simulates a package row saved before the case-insensitive QR guard existed. */
public final class PackageQrFixture {
    private PackageQrFixture() { }

    public static long addLegacyVariant(DatabaseManager db, long originalId, String alternateQr) {
        db.runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                stmt.execute("DROP TRIGGER IF EXISTS guard_package_qr_insert");
            }
        });
        long id = copyPackage(db, originalId, alternateQr);
        new SchemaInitializer(db).initialize();
        return id;
    }

    public static long copyPackage(DatabaseManager db, long originalId, String qr) {
        return db.executeInTransaction(conn -> {
            try (var insert = conn.prepareStatement("""
                    INSERT INTO inventory_packages(qr_code,target_group_id,garment_type_id,quality_grade_id,
                        package_type_id,location_id,weight_kg,hex_suffix,status,created_by,created_at,updated_at)
                    SELECT ?,target_group_id,garment_type_id,quality_grade_id,
                        package_type_id,location_id,weight_kg,hex_suffix,status,created_by,created_at,updated_at
                    FROM inventory_packages WHERE id=? RETURNING id
                    """)) {
                insert.setString(1, qr);
                insert.setLong(2, originalId);
                try (var row = insert.executeQuery()) {
                    if (!row.next()) throw new IllegalArgumentException("Fixture package is missing.");
                    return row.getLong(1);
                }
            }
        });
    }
}
