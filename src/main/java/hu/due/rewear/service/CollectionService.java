package hu.due.rewear.service;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.CollectionDao;
import hu.due.rewear.dao.DaoException;
import hu.due.rewear.dao.UserDao;
import hu.due.rewear.i18n.CsvTranslationLoader;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.CollectionContainer;
import hu.due.rewear.model.CollectionRun;
import hu.due.rewear.model.CollectionStop;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.RunPayment;
import hu.due.rewear.model.RunState;
import hu.due.rewear.model.StopOutcome;
import hu.due.rewear.model.User;
import hu.due.rewear.model.Van;
import hu.due.rewear.util.BusinessClock;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The vans and street containers of collection. Management keeps them; a collection driver sees the containers
 * assigned to them and nothing else.
 */
public final class CollectionService {

    /** What an import changed. */
    public record ImportResult(int added, int updated) { }

    private final DatabaseManager db;
    private final CollectionDao dao;
    private final UserDao users;
    private final SessionContext session;

    public CollectionService(DatabaseManager db, CollectionDao dao, UserDao users, SessionContext session) {
        this.db = db;
        this.dao = dao;
        this.users = users;
        this.session = session;
    }

    public boolean mayManage() {
        return session.getCurrentUser().map(user -> user.roleCode().isManagement()).orElse(false);
    }

    public List<Van> vans() {
        requireManager();
        return read(dao::vans);
    }

    public List<CollectionContainer> containers() {
        User user = session.requireCurrentUser();
        if (user.roleCode() == RoleCode.COLLECTION_DRIVER) {
            return read(conn -> dao.containersOf(conn, user.id()));
        }
        requireManager();
        return read(dao::containers);
    }

    /** The people a container can be given to. */
    public List<User> drivers() {
        requireManager();
        return users.findAll().stream()
                .filter(user -> user.active() && user.roleCode() == RoleCode.COLLECTION_DRIVER)
                .toList();
    }

    /** @param id {@code null} for a new van */
    public long saveVan(Long id, String plate, String name, int payloadKg, boolean active) {
        requireManager();
        String number = required(plate).toUpperCase(Locale.ROOT);
        String label = required(name);
        if (payloadKg <= 0) {
            throw UserFacingException.invalidInput("error.collection.payload", "The payload must be above zero.");
        }
        return db.executeInImmediateTransaction(conn -> {
            boolean taken = dao.vans(conn).stream()
                    .anyMatch(van -> van.plate().equalsIgnoreCase(number) && (id == null || van.id() != id));
            if (taken) {
                throw UserFacingException.invalidState("error.collection.duplicate_plate",
                        "Another van already has the plate " + number + ".", number);
            }
            if (id == null) {
                return dao.insertVan(conn, number, label, payloadKg, active, BusinessClock.now());
            }
            requireOneRow(dao.updateVan(conn, id, number, label, payloadKg, active));
            return id;
        });
    }

    /** @param id {@code null} for a new container */
    public long saveContainer(Long id, String code, String address, BigDecimal latitude, BigDecimal longitude,
                              Long driverId, boolean active, String note) {
        requireManager();
        String number = required(code).toUpperCase(Locale.ROOT);
        String where = required(address);
        if (!validPosition(latitude, longitude)) {
            throw UserFacingException.invalidInput("error.collection.position",
                    "Give both latitude (-90 to 90) and longitude (-180 to 180), or neither.");
        }
        if (driverId != null && drivers().stream().noneMatch(driver -> driver.id() == driverId)) {
            throw UserFacingException.invalidState("error.collection.not_a_driver",
                    "Only an active collection driver can look after a container.");
        }
        return db.executeInImmediateTransaction(conn -> {
            Optional<CollectionContainer> same = dao.containerByCode(conn, number);
            if (same.isPresent() && (id == null || same.get().id() != id)) {
                throw UserFacingException.invalidState("error.collection.duplicate_code",
                        "Another container already has the number " + number + ".", number);
            }
            CollectionContainer container = new CollectionContainer(id == null ? 0 : id, number, where,
                    latitude, longitude, driverId, null, active, blankToNull(note));
            if (id == null) {
                return dao.insertContainer(conn, container, BusinessClock.now());
            }
            requireOneRow(dao.updateContainer(conn, container, BusinessClock.now()));
            return id;
        });
    }

    /**
     * Reads an address list: a header line naming {@code code} and {@code address}, and optionally
     * {@code latitude}, {@code longitude}, {@code driver} (a username) and {@code note}, separated by commas or
     * semicolons. A container whose number is already known is updated. A column left out keeps what is stored;
     * an empty cell clears it. If any row is wrong, nothing is imported.
     */
    public ImportResult importContainers(Path file) throws IOException {
        requireManager();
        List<List<String>> rows = readRows(file);
        if (rows.isEmpty()) {
            throw missingColumns();
        }
        List<String> header = rows.get(0).stream().map(name -> name.strip().toLowerCase(Locale.ROOT)).toList();
        if (!header.contains("code") || !header.contains("address")) {
            throw missingColumns();
        }
        if (header.contains("latitude") != header.contains("longitude")) {
            throw missingColumns();
        }
        List<User> drivers = drivers();
        return db.executeInImmediateTransaction(conn -> {
            Set<String> seen = new HashSet<>();
            int added = 0;
            int updated = 0;
            for (int line = 2; line <= rows.size(); line++) {
                List<String> row = rows.get(line - 1);
                if (row.stream().allMatch(String::isBlank)) {
                    continue;
                }
                String code = cell(header, row, "code").toUpperCase(Locale.ROOT);
                String address = cell(header, row, "address");
                if (code.isEmpty() || address.isEmpty()) {
                    throw rowError("error.collection.import_missing_value", line);
                }
                if (!seen.add(code)) {
                    throw rowError("error.collection.import_duplicate", line);
                }
                Optional<CollectionContainer> known = dao.containerByCode(conn, code);
                BigDecimal latitude = known.map(CollectionContainer::latitude).orElse(null);
                BigDecimal longitude = known.map(CollectionContainer::longitude).orElse(null);
                if (header.contains("latitude")) {
                    latitude = coordinate(cell(header, row, "latitude"), line);
                    longitude = coordinate(cell(header, row, "longitude"), line);
                    if (!validPosition(latitude, longitude)) {
                        throw rowError("error.collection.import_position", line);
                    }
                }
                Long driverId = known.map(CollectionContainer::driverId).orElse(null);
                if (header.contains("driver")) {
                    driverId = driverByName(drivers, cell(header, row, "driver"), line);
                }
                String note = header.contains("note")
                        ? blankToNull(cell(header, row, "note"))
                        : known.map(CollectionContainer::note).orElse(null);
                CollectionContainer container = new CollectionContainer(
                        known.map(CollectionContainer::id).orElse(0L), code, address, latitude, longitude,
                        driverId, null, known.map(CollectionContainer::active).orElse(true), note);
                if (known.isPresent()) {
                    dao.updateContainer(conn, container, BusinessClock.now());
                    updated++;
                } else {
                    dao.insertContainer(conn, container, BusinessClock.now());
                    added++;
                }
            }
            return new ImportResult(added, updated);
        });
    }

    // ------------------------------------------------------------------ runs

    /** One run with its stops and the money paid on it, for the detail screen and the printed sheet. */
    public record RunDetail(CollectionRun run, List<CollectionStop> stops, List<RunPayment> payments) { }

    /** Recent runs: every one for management, only their own for a driver. */
    public List<CollectionRun> runs() {
        User user = session.requireCurrentUser();
        if (user.roleCode() == RoleCode.COLLECTION_DRIVER) {
            return read(conn -> dao.runsOf(conn, user.id()));
        }
        requireManager();
        return read(dao::runs);
    }

    /** The active vans a run can use. */
    public List<Van> activeVans() {
        return vans().stream().filter(Van::active).toList();
    }

    public RunDetail runDetail(long runId) {
        User user = session.requireCurrentUser();
        boolean driver = user.roleCode() == RoleCode.COLLECTION_DRIVER;
        if (!driver) {
            requireManager();
        }
        return read(conn -> {
            CollectionRun run = dao.runById(conn, runId).orElseThrow(() -> UserFacingException.invalidState(
                    "error.collection.run_gone", "That run no longer exists."));
            if (driver && run.driverId() != user.id()) {
                throw UserFacingException.invalidState("error.collection.denied",
                        "Only management keeps the vans and containers.");
            }
            return new RunDetail(run, dao.stopsOf(conn, runId), dao.paymentsOf(conn, runId));
        });
    }

    /** Opens a planned run for a driver and van: its stops are that driver's active containers, in code order. */
    public long planRun(long driverId, long vanId, LocalDate day) {
        requireManager();
        if (day == null) {
            throw UserFacingException.invalidInput("error.collection.run_day", "Choose the day for the run.");
        }
        if (drivers().stream().noneMatch(driver -> driver.id() == driverId)) {
            throw UserFacingException.invalidState("error.collection.not_a_driver",
                    "Only an active collection driver can look after a container.");
        }
        if (activeVans().stream().noneMatch(van -> van.id() == vanId)) {
            throw UserFacingException.invalidState("error.collection.van_inactive",
                    "Choose an active van for the run.");
        }
        return db.executeInImmediateTransaction(conn -> {
            if (dao.hasOpenRun(conn, driverId, vanId)) {
                throw UserFacingException.invalidState("error.collection.run_open",
                        "The driver or the van already has a run on the road.");
            }
            List<CollectionContainer> containers = dao.containersOf(conn, driverId);
            if (containers.isEmpty()) {
                throw UserFacingException.invalidState("error.collection.no_containers",
                        "This driver has no containers to collect from yet.");
            }
            LocalDateTime now = BusinessClock.now();
            long runId = dao.insertRun(conn, day, driverId, vanId, now);
            int order = 1;
            for (CollectionContainer container : containers) {
                dao.insertStop(conn, runId, container.id(), order++);
            }
            return runId;
        });
    }

    public void startRun(long runId) {
        moveRun(runId, RunState.PLANNED, RunState.OUT, null);
    }

    /** @param distanceKm the round's distance, or {@code null} if it was not recorded */
    public void finishRun(long runId, BigDecimal distanceKm) {
        if (distanceKm != null && distanceKm.signum() < 0) {
            throw UserFacingException.invalidInput("error.collection.distance",
                    "The distance cannot be negative.");
        }
        moveRun(runId, RunState.OUT, RunState.RETURNED, distanceKm);
    }

    public void cancelRun(long runId) {
        moveRun(runId, RunState.PLANNED, RunState.CANCELLED, null);
    }

    private void moveRun(long runId, RunState from, RunState to, BigDecimal distanceKm) {
        requireManager();
        db.executeInImmediateTransaction(conn -> {
            CollectionRun run = requireRun(conn, runId);
            if (run.state() != from) {
                throw wrongState();
            }
            LocalDateTime now = BusinessClock.now();
            LocalDateTime departed = to == RunState.OUT ? now : run.departedAt();
            LocalDateTime returned = to == RunState.RETURNED ? now : run.returnedAt();
            BigDecimal distance = to == RunState.RETURNED ? distanceKm : run.distanceKm();
            requireOneRow(dao.updateRunState(conn, runId, to, departed, returned, distance, now));
            return null;
        });
    }

    public void markStop(long stopId, StopOutcome outcome, Integer bags, String note) {
        requireManager();
        if (outcome == null) {
            throw UserFacingException.invalidInput("error.collection.outcome", "Choose what the driver found.");
        }
        if (bags != null && bags < 0) {
            throw UserFacingException.invalidInput("error.collection.bags", "The bag count cannot be negative.");
        }
        db.executeInImmediateTransaction(conn -> {
            long runId = dao.runOfStop(conn, stopId).orElseThrow(this::stopGone);
            if (requireRun(conn, runId).state() != RunState.OUT) {
                throw wrongState();
            }
            requireOneRow(dao.markStop(conn, stopId, outcome, bags, blankToNull(note), BusinessClock.now()));
            return null;
        });
    }

    public void addPayment(long stopId, BigDecimal amount, String currency, String paidTo, String receiptNumber) {
        requireManager();
        BigDecimal money = amount == null ? BigDecimal.ZERO : amount;
        if (money.signum() == 0) {
            throw UserFacingException.invalidInput("error.collection.payment_amount",
                    "Enter the amount that was paid.");
        }
        String code = required(currency).toUpperCase(Locale.ROOT);
        if (!code.matches("[A-Z]{3}")) {
            throw UserFacingException.invalidInput("error.collection.currency",
                    "Use a three-letter currency code, such as HUF.");
        }
        String payee = required(paidTo);
        db.executeInImmediateTransaction(conn -> {
            long runId = dao.runOfStop(conn, stopId).orElseThrow(this::stopGone);
            if (requireRun(conn, runId).state() != RunState.OUT) {
                throw wrongState();
            }
            dao.insertPayment(conn, stopId, money, code, payee, blankToNull(receiptNumber), BusinessClock.now());
            return null;
        });
    }

    private CollectionRun requireRun(Connection conn, long runId) throws SQLException {
        return dao.runById(conn, runId).orElseThrow(() -> UserFacingException.invalidState(
                "error.collection.run_gone", "That run no longer exists."));
    }

    private IllegalStateException wrongState() {
        return UserFacingException.invalidState("error.collection.run_state",
                "The run is not in the right state for that.");
    }

    private IllegalStateException stopGone() {
        return UserFacingException.invalidState("error.collection.run_gone", "That stop no longer exists.");
    }

    private static List<List<String>> readRows(Path file) throws IOException {
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (CharacterCodingException ex) {
            throw UserFacingException.invalidInput("error.collection.import_encoding",
                    "Save the file as UTF-8 and try again.");
        }
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        // Spreadsheets in Hungarian settings separate with semicolons.
        String firstLine = text.lines().findFirst().orElse("");
        return CsvTranslationLoader.parseCsvRows(new StringReader(text), firstLine.indexOf(';') >= 0 ? ';' : ',');
    }

    private static String cell(List<String> header, List<String> row, String column) {
        int index = header.indexOf(column);
        return index < 0 || index >= row.size() ? "" : row.get(index).strip();
    }

    private static BigDecimal coordinate(String raw, int line) {
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(raw.replace(',', '.'));
        } catch (NumberFormatException ex) {
            throw rowError("error.collection.import_position", line);
        }
    }

    private static Long driverByName(List<User> drivers, String username, int line) {
        if (username.isEmpty()) {
            return null;
        }
        return drivers.stream()
                .filter(driver -> driver.username().equalsIgnoreCase(username))
                .map(User::id)
                .findFirst()
                .orElseThrow(() -> rowError("error.collection.import_driver", line));
    }

    private static boolean validPosition(BigDecimal latitude, BigDecimal longitude) {
        if (latitude == null || longitude == null) {
            return latitude == null && longitude == null;
        }
        return latitude.abs().compareTo(BigDecimal.valueOf(90)) <= 0
                && longitude.abs().compareTo(BigDecimal.valueOf(180)) <= 0;
    }

    private static IllegalArgumentException missingColumns() {
        return UserFacingException.invalidInput("error.collection.import_columns",
                "The first line must name the columns code and address.");
    }

    private static IllegalArgumentException rowError(String key, int line) {
        return UserFacingException.invalidInput(key, "Line " + line + " could not be imported.", line);
    }

    private static String required(String value) {
        if (value == null || value.isBlank()) {
            throw UserFacingException.invalidInput("error.collection.required", "Fill in every required field.");
        }
        return value.strip();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static void requireOneRow(int changed) {
        if (changed != 1) {
            throw UserFacingException.invalidState("error.collection.gone", "That entry no longer exists.");
        }
    }

    private void requireManager() {
        if (!mayManage()) {
            throw UserFacingException.invalidState("error.collection.denied",
                    "Only management keeps the vans and containers.");
        }
    }

    private interface Query<T> {
        T read(Connection conn) throws SQLException;
    }

    private <T> T read(Query<T> query) {
        try (Connection conn = db.getConnection()) {
            return query.read(conn);
        } catch (SQLException e) {
            throw new DaoException("Failed to read the collection records", e);
        }
    }
}
