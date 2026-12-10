package hu.due.rewear.service;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.DaoDateUtil;
import hu.due.rewear.dao.InventoryPackageDao;
import hu.due.rewear.dao.StockMovementDao;
import hu.due.rewear.dao.WarehouseLocationDao;
import hu.due.rewear.i18n.LocalizedError;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.AppModule;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.LocationType;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.model.StockMovement;
import hu.due.rewear.model.User;
import hu.due.rewear.model.WarehouseLocation;
import hu.due.rewear.util.BusinessClock;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * An explicitly enrolled local putaway exchange for workspaces bootstrapped from the same inventory.
 * A caller hands a batch from one authenticated local supervisor to another.
 */
public final class LocalPutawayExchange {

    private static final String SITE = "putaway.exchange.site";
    private static final String STATION = "putaway.exchange.station";
    static final int BATCH_SIZE = 100;
    public static final int MAX_REVIEW_REASON = 500;
    private static final String REVIEW_QUERY = """
            SELECT e.*, r.decision, r.reason, r.reviewer_username, r.resolved_at,
                   r.prior_location, r.prior_status, r.resulting_location
            FROM putaway_exchange e LEFT JOIN putaway_resolution r ON r.receipt_id = e.id
            WHERE e.site_id = ? AND e.outcome = 'HELD'
            """;

    public record Station(UUID siteId, UUID stationId) {
        public Station {
            Objects.requireNonNull(siteId);
            Objects.requireNonNull(stationId);
        }
    }

    public record Move(Station origin, UUID operationId, String packageQr, String fromLocation, String toLocation,
                       String actorUsername, long priorMovements, Instant occurredAt) {
        public Move {
            Objects.requireNonNull(origin);
            Objects.requireNonNull(operationId);
            Objects.requireNonNull(packageQr);
            Objects.requireNonNull(fromLocation);
            Objects.requireNonNull(toLocation);
            Objects.requireNonNull(actorUsername);
            Objects.requireNonNull(occurredAt);
            if (priorMovements < 0 || !occurredAt.equals(occurredAt.truncatedTo(ChronoUnit.SECONDS))) {
                throw new IllegalArgumentException("Invalid putaway history.");
            }
        }
    }

    public record LocalMove(long cursor, Move move) { }

    public enum Outcome { LOCAL, APPLIED, HELD }

    public record Receipt(Move move, Outcome outcome, String observedLocation, String observedStatus) { }

    public enum Decision { KEEP_LOCAL, USE_INCOMING }

    public record Resolution(Decision decision, String reason, String reviewer, Instant resolvedAt,
                             String priorLocation, String priorStatus, String resultingLocation) { }

    public record Review(long id, Receipt receipt, Resolution resolution) { }

    public record CurrentStock(long packageId, long locationId, String location, PackageStatus status,
                               long movementCount, StockMovement lastRelocation) { }

    public record ReviewPreview(Review review, CurrentStock current, boolean canUseIncoming, boolean ambiguousQr) { }

    public static final class ReviewChangedException extends IllegalStateException
            implements LocalizedError {
        private ReviewChangedException() {
            super("The held move or local stock changed. Open the latest review before deciding.");
        }

        @Override
        public String messageKey() {
            return "error.putaway.review_changed";
        }

        @Override
        public Object[] messageArgs() {
            return new Object[0];
        }
    }

    private final DatabaseManager db;
    private final SessionContext session;
    private final InventoryPackageDao packages;
    private final WarehouseLocationDao locations;
    private final StockMovementDao movements;
    private final TransportService transport;

    public LocalPutawayExchange(DatabaseManager db, SessionContext session, InventoryPackageDao packages,
                                WarehouseLocationDao locations, StockMovementDao movements, TransportService transport) {
        this.db = db;
        this.session = session;
        this.packages = packages;
        this.locations = locations;
        this.movements = movements;
        this.transport = transport;
    }

    /** Assigns an explicit identity. An existing station must keep its identity to preserve replay history. */
    public Station enrol(Station station) {
        requireSupervisor();
        Objects.requireNonNull(station);
        return db.executeInImmediateTransaction(conn -> {
            Optional<Station> existing = station(conn);
            if (existing.isPresent()) {
                if (!existing.get().equals(station)) {
                    throw UserFacingException.invalidState("error.putaway.already_enrolled",
                            "This workspace is already enrolled.");
                }
                return existing.get();
            }
            try (var ps = conn.prepareStatement("INSERT INTO app_settings(setting_key, setting_value) VALUES (?, ?), (?, ?)")) {
                ps.setString(1, SITE);
                ps.setString(2, station.siteId().toString());
                ps.setString(3, STATION);
                ps.setString(4, station.stationId().toString());
                ps.executeUpdate();
            }
            return station;
        });
    }

    public Optional<Station> stationIdentity() {
        requireSupervisor();
        return db.executeInTransaction(LocalPutawayExchange::station);
    }

    /** Records a scan and its durable outgoing operation in one SQLite transaction. */
    public Move putaway(String rawQr, String shelfCode) {
        User actor = requirePutawayOperator();
        return db.executeInImmediateTransaction(conn -> {
            Station origin = enrolledStation(conn);
            return moveFromStation(conn, Optional.of(origin), scannedPackage(conn, rawQr),
                    selectedShelf(conn, shelfCode), actor).orElseThrow();
        });
    }

    /** Handles scanner input in both standalone and enrolled workspaces. */
    public String scanPutaway(String rawQr, String shelfCode) {
        User actor = requirePutawayOperator();
        return db.executeInImmediateTransaction(conn -> {
            var shelf = selectedShelf(conn, shelfCode);
            moveFromStation(conn, station(conn), scannedPackage(conn, rawQr), shelf, actor);
            return shelf.code();
        });
    }

    /** Keeps table-based putaway and scanner-based putaway in the same outbox. */
    public int putawaySelected(List<Long> packageIds, long shelfId) {
        User actor = requirePutawayOperator();
        return db.executeInImmediateTransaction(conn -> {
            var origin = station(conn);
            if (origin.isEmpty()) {
                return transport.putawayToStorage(conn, packageIds, shelfId, actor.id());
            }
            var shelf = locations.findById(conn, shelfId).filter(LocalPutawayExchange::isStorageShelf)
                    .orElseThrow(() -> UserFacingException.invalidInput("error.putaway.shelf_required",
                        "Choose an active storage shelf."));
            var selected = new LinkedHashSet<>(packageIds);
            for (long packageId : selected) {
                var pkg = packages.findById(conn, packageId)
                        .orElseThrow(() -> new IllegalArgumentException("Unknown package."));
                moveFromStation(conn, origin, pkg, shelf, actor);
            }
            return selected.size();
        });
    }

    private InventoryPackage scannedPackage(Connection conn, String rawQr) throws SQLException {
        if (rawQr == null || rawQr.isBlank()) {
            throw UserFacingException.invalidInput("error.order.scan_qr_required", "Scan or enter a package QR code.");
        }
        String qr = rawQr.strip();
        return packages.findByQrCode(conn, qr)
                .orElseThrow(() -> UserFacingException.invalidInput("error.package.unknown_code",
                        "No package has the code " + qr + ".", qr));
    }

    private WarehouseLocation selectedShelf(Connection conn, String code) throws SQLException {
        return storageShelf(conn, code)
                .orElseThrow(() -> UserFacingException.invalidInput("error.putaway.shelf_required",
                        "Choose an active storage shelf."));
    }

    private Optional<Move> moveFromStation(Connection conn, Optional<Station> origin, InventoryPackage pkg,
                                           WarehouseLocation shelf, User actor) throws SQLException {
        long priorMovements = origin.isPresent() ? movements.countForPackage(conn, pkg.id()) : 0;
        transport.putawayToStorage(conn, List.of(pkg.id()), shelf.id(), actor.id());
        if (origin.isEmpty()) {
            return Optional.empty();
        }
        var move = new Move(origin.orElseThrow(), UUID.randomUUID(), pkg.qrCode(), pkg.locationCode(), shelf.code(),
                actor.username(), priorMovements, BusinessClock.clock().instant().truncatedTo(ChronoUnit.SECONDS));
        store(conn, new Receipt(move, Outcome.LOCAL, null, null), null);
        return Optional.of(move);
    }

    private User requirePutawayOperator() {
        User actor = session.requireCurrentUser();
        if (!session.canAccessModule(AppModule.PUTAWAY)) {
            throw UserFacingException.accessDenied("error.access_denied", "This user cannot put packages away.");
        }
        return actor;
    }

    /** Reads source operations in stable cursor order, including ones saved before a restart. */
    public List<LocalMove> outgoingAfter(long cursor) {
        requireSupervisor();
        return db.executeInTransaction(conn -> outgoingAfter(conn, enrolledStation(conn), cursor));
    }

    List<LocalMove> outgoingAfter(Connection conn, Station local, long cursor) throws SQLException {
        try (var ps = conn.prepareStatement("""
                SELECT * FROM putaway_exchange
                WHERE id > ? AND site_id = ? AND station_id = ? AND outcome = 'LOCAL'
                ORDER BY id LIMIT ?
                """)) {
            ps.setLong(1, cursor);
            ps.setString(2, local.siteId().toString());
            ps.setString(3, local.stationId().toString());
            ps.setInt(4, BATCH_SIZE);
            try (var rows = ps.executeQuery()) {
                List<LocalMove> result = new ArrayList<>();
                while (rows.next()) {
                    result.add(new LocalMove(rows.getLong("id"), readMove(rows)));
                }
                return List.copyOf(result);
            }
        }
    }

    /** Imports a move from the station selected by the receiving supervisor. */
    public Receipt receive(UUID selectedStation, Move move) {
        User receiver = requireSupervisor();
        return db.executeInImmediateTransaction(conn -> receive(conn, selectedStation, move, receiver, false));
    }

    Receipt receive(Connection conn, UUID selectedStation, Move move, User receiver, boolean recordedCursor)
            throws SQLException {
        Station local = enrolledStation(conn);
        if (!move.origin().siteId().equals(local.siteId()) || !move.origin().stationId().equals(selectedStation)
                || selectedStation.equals(local.stationId())) {
            throw UserFacingException.invalidInput("error.putaway.wrong_origin",
                    "This putaway did not come from the selected station at this site.");
        }
        Optional<Receipt> existing = receipt(conn, move);
        if (existing.isPresent()) {
            if (!existing.get().move().equals(move)) {
                throw UserFacingException.invalidInput("error.putaway.reference_reused",
                        "An operation reference was reused with different putaway details.");
            }
            return existing.get();
        }
        if (recordedCursor) {
            throw UserFacingException.invalidInput("error.putaway.position_reused",
                    "The sending station reused a processed position.");
        }
        var match = packages.matchQrCode(conn, move.packageQr());
        var pkg = match.item();
        var shelf = storageShelf(conn, move.toLocation());
        boolean canApply = pkg != null && shelf.isPresent() && pkg.status() == PackageStatus.IN_STOCK
                && pkg.locationCode().equals(move.fromLocation())
                && locations.findById(conn, pkg.locationId())
                        .filter(location -> location.active() && location.locationType() == LocationType.OPERATOR_STATION).isPresent()
                && movements.countForPackage(conn, pkg.id()) == move.priorMovements();

        if (canApply) {
            transport.putawayToStorage(conn, List.of(pkg.id()), shelf.orElseThrow().id(), receiver.id());
        }
        String observedStatus = pkg == null ? null : pkg.status().name();
        if (match.ambiguous()) observedStatus = "AMBIGUOUS_QR";
        var result = new Receipt(move, canApply ? Outcome.APPLIED : Outcome.HELD,
                pkg == null ? null : pkg.locationCode(), observedStatus);
        store(conn, result, receiver.id());
        return result;
    }

    /** Lists the unresolved receipts for the enrolled site. */
    public List<Receipt> heldForReview() {
        return reviews().stream().filter(review -> review.resolution() == null).map(Review::receipt).toList();
    }

    /** Returns the original receipts and any signed-in supervisor decisions. */
    public List<Review> reviews() {
        requireSupervisor();
        return db.executeInTransaction(conn -> {
            Station local = enrolledStation(conn);
            try (var ps = conn.prepareStatement(REVIEW_QUERY + " ORDER BY r.receipt_id IS NOT NULL, e.id")) {
                ps.setString(1, local.siteId().toString());
                try (var rows = ps.executeQuery()) {
                    List<Review> held = new ArrayList<>();
                    while (rows.next()) {
                        held.add(readReview(rows));
                    }
                    return List.copyOf(held);
                }
            }
        });
    }

    public ReviewPreview previewReview(long receiptId) {
        requireSupervisor();
        return db.executeInTransaction(conn -> {
            Review review = review(conn, receiptId);
            var match = packages.matchQrCode(conn, review.receipt().move().packageQr());
            CurrentStock stock = currentStock(conn, match.item());
            boolean available = review.resolution() == null
                    && eligibleForCorrection(conn, stock) && storageShelf(conn, review.receipt().move().toLocation()).isPresent();
            return new ReviewPreview(review, stock, available, match.ambiguous());
        });
    }

    public void resolve(ReviewPreview preview, Decision decision, String reason) {
        User actor = requireSupervisor();
        Objects.requireNonNull(decision);
        String text = reason == null ? "" : reason.strip();
        if (text.isBlank() || text.length() > MAX_REVIEW_REASON) {
            throw UserFacingException.invalidInput("error.putaway.reason_required",
                    "Enter a reason for the putaway decision.");
        }
        db.executeInImmediateTransaction(conn -> {
            Review latest = review(conn, preview.review().id());
            Move move = latest.receipt().move();
            var match = packages.matchQrCode(conn, move.packageQr());
            CurrentStock stock = currentStock(conn, match.item());
            if (latest.resolution() != null || !latest.equals(preview.review()) || match.ambiguous() != preview.ambiguousQr()
                    || !Objects.equals(stock, preview.current())) {
                throw new ReviewChangedException();
            }
            String resultingLocation = stock == null ? null : stock.location();
            if (decision == Decision.USE_INCOMING) {
                if (!eligibleForCorrection(conn, stock)) {
                    throw new ReviewChangedException();
                }
                var shelf = storageShelf(conn, move.toLocation()).orElseThrow(ReviewChangedException::new);
                transport.correctPutaway(conn, stock.packageId(), shelf.id(), actor.id(), latest.id());
                resultingLocation = shelf.code();
            }
            storeResolution(conn, latest.id(), decision, text, actor, stock, resultingLocation);
            return null;
        });
    }

    private static Review review(Connection conn, long receiptId) throws SQLException {
        Station local = enrolledStation(conn);
        try (var ps = conn.prepareStatement(REVIEW_QUERY + " AND e.id = ?")) {
            ps.setString(1, local.siteId().toString());
            ps.setLong(2, receiptId);
            try (var row = ps.executeQuery()) {
                if (!row.next()) throw new ReviewChangedException();
                return readReview(row);
            }
        }
    }

    private static Review readReview(ResultSet row) throws SQLException {
        String decision = row.getString("decision");
        Resolution resolution = decision == null ? null : new Resolution(Decision.valueOf(decision), row.getString("reason"),
                row.getString("reviewer_username"), DaoDateUtil.parseInstant(row.getString("resolved_at")),
                row.getString("prior_location"), row.getString("prior_status"), row.getString("resulting_location"));
        return new Review(row.getLong("id"), readReceipt(row), resolution);
    }

    private CurrentStock currentStock(Connection conn, InventoryPackage pkg) throws SQLException {
        return pkg == null ? null : new CurrentStock(pkg.id(), pkg.locationId(), pkg.locationCode(), pkg.status(),
                movements.countForPackage(conn, pkg.id()), movements.findLastRelocation(conn, pkg.id()).orElse(null));
    }

    private boolean eligibleForCorrection(Connection conn, CurrentStock stock) throws SQLException {
        return stock != null && stock.status() == PackageStatus.IN_STOCK && locations.findById(conn, stock.locationId())
                .filter(location -> location.active() && (location.locationType() == LocationType.STORAGE
                        || location.locationType() == LocationType.OPERATOR_STATION)).isPresent();
    }

    private static void storeResolution(Connection conn, long receiptId, Decision decision, String reason,
                                        User actor, CurrentStock stock, String resultingLocation) throws SQLException {
        try (var ps = conn.prepareStatement("""
                INSERT INTO putaway_resolution(receipt_id, decision, reason, resolved_by, reviewer_username, resolved_at,
                    prior_location, prior_status, resulting_location) VALUES (?,?,?,?,?,?,?,?,?)
                """)) {
            ps.setLong(1, receiptId);
            ps.setString(2, decision.name());
            ps.setString(3, reason);
            ps.setLong(4, actor.id());
            ps.setString(5, actor.username());
            ps.setString(6, DaoDateUtil.now());
            ps.setString(7, stock == null ? null : stock.location());
            ps.setString(8, stock == null ? null : stock.status().name());
            ps.setString(9, resultingLocation);
            ps.executeUpdate();
        }
    }

    private Optional<WarehouseLocation> storageShelf(Connection conn, String code) throws SQLException {
        return locations.findByCode(conn, Objects.requireNonNull(code).strip())
                .filter(LocalPutawayExchange::isStorageShelf);
    }

    private static boolean isStorageShelf(WarehouseLocation location) {
        return location.active() && location.locationType() == LocationType.STORAGE;
    }

    static Station enrolledStation(Connection conn) throws SQLException {
        return station(conn).orElseThrow(() -> UserFacingException.invalidState("error.putaway.not_enrolled",
                "This workspace has not been enrolled."));
    }

    private static Optional<Station> station(Connection conn) throws SQLException {
        try (var ps = conn.prepareStatement("""
                SELECT site.setting_value, station.setting_value
                FROM app_settings site JOIN app_settings station
                WHERE site.setting_key = ? AND station.setting_key = ?
                """)) {
            ps.setString(1, SITE);
            ps.setString(2, STATION);
            try (var rows = ps.executeQuery()) {
                return rows.next()
                        ? Optional.of(new Station(UUID.fromString(rows.getString(1)), UUID.fromString(rows.getString(2))))
                        : Optional.empty();
            }
        }
    }

    private static Optional<Receipt> receipt(Connection conn, Move move) throws SQLException {
        try (var ps = conn.prepareStatement("""
                SELECT * FROM putaway_exchange WHERE site_id = ? AND station_id = ? AND operation_id = ?
                """)) {
            setIdentity(ps, move);
            try (var row = ps.executeQuery()) {
                return row.next() ? Optional.of(readReceipt(row)) : Optional.empty();
            }
        }
    }

    private static Receipt readReceipt(ResultSet row) throws SQLException {
        return new Receipt(readMove(row), Outcome.valueOf(row.getString("outcome")),
                row.getString("observed_location"), row.getString("observed_status"));
    }

    private static Move readMove(ResultSet row) throws SQLException {
        return new Move(new Station(UUID.fromString(row.getString("site_id")), UUID.fromString(row.getString("station_id"))),
                UUID.fromString(row.getString("operation_id")), row.getString("package_qr"), row.getString("from_location"),
                row.getString("to_location"), row.getString("actor_username"), row.getLong("prior_movements"),
                DaoDateUtil.parseInstant(row.getString("occurred_at")));
    }

    private static void setIdentity(PreparedStatement ps, Move move) throws SQLException {
        ps.setString(1, move.origin().siteId().toString());
        ps.setString(2, move.origin().stationId().toString());
        ps.setString(3, move.operationId().toString());
    }

    private static void store(Connection conn, Receipt receipt, Long receiverId) throws SQLException {
        Move move = receipt.move();
        try (var ps = conn.prepareStatement("""
                INSERT INTO putaway_exchange(site_id, station_id, operation_id, package_qr, from_location,
                    to_location, actor_username, prior_movements, occurred_at, outcome, observed_location,
                    observed_status, received_by, received_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """)) {
            setIdentity(ps, move);
            ps.setString(4, move.packageQr());
            ps.setString(5, move.fromLocation());
            ps.setString(6, move.toLocation());
            ps.setString(7, move.actorUsername());
            ps.setLong(8, move.priorMovements());
            ps.setString(9, DaoDateUtil.format(move.occurredAt()));
            ps.setString(10, receipt.outcome().name());
            ps.setString(11, receipt.observedLocation());
            ps.setString(12, receipt.observedStatus());
            if (receiverId == null) {
                ps.setNull(13, Types.INTEGER);
                ps.setNull(14, Types.VARCHAR);
            } else {
                ps.setLong(13, receiverId);
                ps.setString(14, DaoDateUtil.now());
            }
            ps.executeUpdate();
        }
    }

    User requireSupervisor() {
        User actor = session.requireCurrentUser();
        if (!actor.roleCode().runsProduction()) {
            throw new SecurityException("Production leadership must approve the station exchange.");
        }
        return actor;
    }
}
