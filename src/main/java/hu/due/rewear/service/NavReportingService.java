package hu.due.rewear.service;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.InvoiceDao;
import hu.due.rewear.dao.NavReportDao;
import hu.due.rewear.dao.SettingsDao;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.CompanyProfile;
import hu.due.rewear.model.CurrencyDef;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceItem;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.NavOperation;
import hu.due.rewear.model.NavReport;
import hu.due.rewear.model.NavReportState;
import hu.due.rewear.model.NavSettings;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.nav.NavClient;
import hu.due.rewear.nav.NavCredentialStore;
import hu.due.rewear.nav.NavCredentials;
import hu.due.rewear.nav.NavException;
import hu.due.rewear.nav.NavHttpClient;
import hu.due.rewear.nav.NavInvoiceXmlWriter;
import hu.due.rewear.nav.NavResponses;
import hu.due.rewear.nav.NavRequestSigner;
import hu.due.rewear.nav.ReportableInvoice;
import hu.due.rewear.util.BusinessClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import hu.due.rewear.model.InvoiceCategory;
import java.util.Map;
import java.util.HashMap;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.LongPredicate;

/**
 * Keeps the tax authority's picture of the company's outgoing invoices in step with the company's own.
 *
 * <p>Two facts shape everything here. The obligation is discharged only when NAV has <em>processed</em> the
 * report, so an accepted submission is a promise and not yet compliance — which is why a report moves to
 * {@code SUBMITTED} and stays there until a status query says what became of it. And a report that fails on
 * its content will fail again identically. A failure before transmission can be retried. After transmission
 * begins, the saved request reference prevents another submission: the queue asks NAV whether it holds the
 * invoice, and where NAV does not show it, a person decides whether to send it again.
 *
 * <p>Nothing leaves this machine unless an administrator has entered a technical user and switched reporting
 * on. Until then the queue still fills, so that when it is switched on the backlog is visible rather than
 * lost.
 */
public final class NavReportingService implements InvoiceReportingHook {
    private static final Logger LOG = LoggerFactory.getLogger(NavReportingService.class);

    /** Preparation failures the queue tolerates before asking for review. */
    private static final int MAX_ATTEMPTS = 6;
    /**
     * How long the queue owns an unsent report while it prepares the invoice and obtains an exchange token.
     */
    static final int CLAIM_MINUTES = 10;
    /** A request this recent may still be on its way: longer than the connect and request timeouts together. */
    private static final int ANSWER_MINUTES = 2;

    /** One run of the queue at a time in this process: a second click finds the first one still running. */
    private final java.util.concurrent.atomic.AtomicBoolean running =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private final DatabaseManager db;
    private final NavReportDao reports;
    private final InvoiceDao invoices;
    private final SettingsDao settings;
    private final NavCredentialStore credentialStore;
    private final NotificationService notifications;
    private final SessionContext session;
    private final LongPredicate operatorAccess;
    private final Function<NavSettings, NavClient> clientFactory;

    public NavReportingService(DatabaseManager db, NavReportDao reports, InvoiceDao invoices,
                               SettingsDao settings, NavCredentialStore credentialStore,
                               NotificationService notifications, SessionContext session, LongPredicate operatorAccess) {
        this(db, reports, invoices, settings, credentialStore, notifications, session, operatorAccess, null);
    }

    /**
     * @param clientFactory how to build a client for the current settings; null means the real HTTPS client.
     *                      The tests pass a factory pointing at a server on this machine.
     */
    public NavReportingService(DatabaseManager db, NavReportDao reports, InvoiceDao invoices,
                               SettingsDao settings, NavCredentialStore credentialStore,
                               NotificationService notifications, SessionContext session, LongPredicate operatorAccess,
                               Function<NavSettings, NavClient> clientFactory) {
        this.db = db;
        this.reports = reports;
        this.invoices = invoices;
        this.settings = settings;
        this.credentialStore = credentialStore;
        this.notifications = notifications;
        this.session = java.util.Objects.requireNonNull(session, "session");
        this.operatorAccess = java.util.Objects.requireNonNull(operatorAccess, "operatorAccess");
        this.clientFactory = clientFactory != null ? clientFactory
                : navSettings -> new NavHttpClient(navSettings.endpoint(), navSettings, credentialStore.load());
    }

    // ---------------------------------------------------------------- queueing

    @Override
    public void onInvoiceIssued(Connection conn, long invoiceId, long userId) throws SQLException {
        Invoice invoice = invoices.findById(conn, invoiceId).orElse(null);
        if (invoice == null || !isReportable(invoice)) {
            return;
        }
        queue(conn, invoiceId, NavOperation.CREATE, userId);
    }

    @Override
    public void onCreditNoteIssued(Connection conn, long creditNoteId, long originalInvoiceId, long userId)
            throws SQLException {
        Invoice original = invoices.findById(conn, originalInvoiceId).orElse(null);
        // The credit note follows the original: a cancellation is reportable exactly when the invoice it
        // cancels was, and a credit note against a purchase invoice is somebody else's report to file.
        if (original == null || original.direction() != InvoiceDirection.OUTGOING) {
            return;
        }
        // NAV can only cancel what it was told about. A draft, or an invoice whose report failed, was never
        // registered there, and a cancellation naming it would be rejected and raise a false alarm.
        if (!reports.hasLiveReport(conn, originalInvoiceId, NavOperation.CREATE)) {
            return;
        }
        queue(conn, creditNoteId, NavOperation.STORNO, userId);
    }

    private void queue(Connection conn, long invoiceId, NavOperation operation, long userId) throws SQLException {
        if (reports.hasLiveReport(conn, invoiceId, operation)) {
            return;
        }
        LocalDateTime now = BusinessClock.now();
        long reportId = reports.insert(conn, invoiceId, operation, now);
        reports.addEvent(conn, reportId, null, NavReportState.PENDING, "Queued on issue", userId, now);
    }

    private static boolean isReportable(Invoice invoice) {
        // A draft is not an invoice yet, and one recorded as already cancelled never was one to report: its
        // cancellation is a credit note, which follows the original through onCreditNoteIssued.
        return invoice.direction() == InvoiceDirection.OUTGOING && invoice.status() != InvoiceStatus.DRAFT
                && invoice.status() != InvoiceStatus.CANCELLED;
    }

    // ---------------------------------------------------------------- the queue

    /** What one run of the queue did. */
    public record QueueRun(int submitted, int confirmed, int failed, int deferred, int needsReview) {
        public boolean didSomething() {
            return submitted + confirmed + failed + deferred + needsReview > 0;
        }
    }

    /** True when an administrator has switched reporting on and the credentials are present and usable. */
    public boolean isReady() {
        NavSettings navSettings = settings.getNavSettings();
        if (!navSettings.enabled()) {
            return false;
        }
        NavCredentials credentials = credentialStore.load();
        return credentials.isComplete() && credentials.hasUsableExchangeKey()
                && !navSettings.value(NavSettings.Field.LOGIN).isBlank()
                && !navSettings.value(NavSettings.Field.TAX_NUMBER).isBlank();
    }

    /**
     * An administrator starts a run from the reporting panel. Each report is handled independently.
     */
    public QueueRun runQueue(long userId) {
        requireOperator(userId);
        if (!isReady() || !running.compareAndSet(false, true)) {
            return new QueueRun(0, 0, 0, 0, 0);
        }
        try {
            return runQueueOnce();
        } finally {
            running.set(false);
        }
    }

    private QueueRun runQueueOnce() {
        NavSettings navSettings = settings.getNavSettings();
        NavClient client = clientFactory.apply(navSettings);
        int submitted = 0;
        int confirmed = 0;
        int failed = 0;
        int deferred = 0;
        int needsReview = 0;
        // Reports sent on this pass are not asked after on the same pass: NAV has had no time to process
        // them, so the answer would be "still working" and the round trip would be spent for nothing.
        java.util.Set<Long> sentJustNow = new java.util.HashSet<>();

        for (NavReport report : reports.findUnacknowledged()) {
            if (mayStillBeAnswered(report)) {
                continue;
            }
            try {
                if (client.queryInvoiceCheck(report.invoiceNumber())) {
                    if (confirmHeld(report, null)) {
                        confirmed++;
                    }
                } else {
                    flagUnsettled(report);
                    needsReview++;
                }
            } catch (NavException ex) {
                LOG.info("NAV could not be asked about invoice {}: {}", report.invoiceNumber(), ex.getMessage());
                needsReview++;
            }
        }

        for (NavReport report : reports.findDue(BusinessClock.now())) {
            LocalDateTime claimedAt = BusinessClock.now();
            LocalDateTime leaseUntil = claimedAt.plusMinutes(CLAIM_MINUTES);
            if (!db.executeInTransaction(conn -> reports.claim(conn, report.id(), claimedAt, leaseUntil))) {
                continue;
            }

            String xml;
            String token;
            try {
                xml = NavInvoiceXmlWriter.toXml(assemble(report));
                token = client.tokenExchange();
            } catch (NavException ex) {
                if (ex.retryable() && report.attemptCount() + 1 < MAX_ATTEMPTS) {
                    if (defer(report, leaseUntil, ex.getMessage())) {
                        deferred++;
                    }
                } else if (fail(report, leaseUntil, ex.errorCode(), ex.getMessage())) {
                    failed++;
                }
                continue;
            } catch (RuntimeException ex) {
                LOG.warn("Report {} could not be prepared: {}", report.id(), ex.getMessage());
                if (fail(report, leaseUntil, null, ex.getMessage())) {
                    failed++;
                }
                continue;
            }

            String requestId = NavRequestSigner.newRequestId();
            if (!recordOutgoingRequest(report, requestId, leaseUntil)) {
                continue;
            }
            if (submitOne(client, report, requestId, token, xml)) {
                sentJustNow.add(report.id());
                submitted++;
            } else {
                needsReview++;
            }
        }

        for (NavReport report : reports.findByState(NavReportState.SUBMITTED)) {
            if (sentJustNow.contains(report.id())) {
                continue;
            }
            try {
                if (pollOne(client, report)) {
                    confirmed++;
                }
            } catch (NavException ex) {
                // A status query that fails leaves the report where it is. The transaction id is already
                // stored, so asking again later costs nothing and loses nothing.
                LOG.info("Status of transaction {} is not available yet: {}", report.transactionId(), ex.getMessage());
            }
        }
        return new QueueRun(submitted, confirmed, failed, deferred, needsReview);
    }

    private static boolean mayStillBeAnswered(NavReport report) {
        return report.updatedAt().isAfter(BusinessClock.now().minusMinutes(ANSWER_MINUTES));
    }

    private boolean confirmHeld(NavReport report, Long actor) {
        String detail = "NAV holds the invoice; request " + report.requestId() + " was never acknowledged";
        LocalDateTime now = BusinessClock.now();
        return db.executeInImmediateTransaction(conn -> {
            NavReportLifecycle.require(NavReportState.PENDING, NavReportState.SUBMITTED);
            NavReportLifecycle.require(NavReportState.SUBMITTED, NavReportState.DONE);
            if (!reports.confirmHeld(conn, report.id(), report.requestId(), detail, now)) {
                return false;
            }
            reports.addEvent(conn, report.id(), NavReportState.PENDING, NavReportState.DONE, detail, actor, now);
            return true;
        });
    }

    private void flagUnsettled(NavReport report) {
        String detail = "NAV does not show this invoice and request " + report.requestId()
                + " was never acknowledged. A person has to decide whether to send it again.";
        LocalDateTime now = BusinessClock.now();
        boolean first = db.executeInTransaction(conn -> {
            if (!reports.flagUnsettled(conn, report.id(), report.requestId(), detail)) {
                return false;
            }
            reports.addEvent(conn, report.id(), report.state(), report.state(), detail, null, now);
            return true;
        });
        if (first) {
            alert(report, detail);
        }
    }

    /**
     * A person's decision to send an unacknowledged report again. NAV is asked once more first.
     *
     * @return true when the report is queued again; false when NAV turned out to hold the invoice
     */
    public boolean resendUnacknowledged(long reportId, long userId) {
        long actor = requireOperator(userId);
        if (!isReady()) {
            throw UserFacingException.invalidState("error.nav.not_ready",
                    "Switch NAV reporting on and enter the technical user first.");
        }
        NavReport report = reports.findById(reportId)
                .orElseThrow(() -> new IllegalArgumentException("No such report: " + reportId));
        if (!report.needsSubmissionReview() || mayStillBeAnswered(report)) {
            throw UserFacingException.invalidState("error.nav.send_in_progress",
                    "This request may still be answered. Try again in a few minutes.");
        }
        boolean held;
        try {
            held = clientFactory.apply(settings.getNavSettings()).queryInvoiceCheck(report.invoiceNumber());
        } catch (NavException ex) {
            LOG.info("NAV could not be asked about invoice {}: {}", report.invoiceNumber(), ex.getMessage());
            throw UserFacingException.invalidState("error.nav.check_failed",
                    "NAV could not be asked about this invoice, so nothing was changed.");
        }
        if (held) {
            confirmHeld(report, actor);
            return false;
        }
        LocalDateTime now = BusinessClock.now();
        db.executeInImmediateTransaction(conn -> {
            if (reports.releaseUnacknowledged(conn, reportId, report.requestId(), now)) {
                reports.addEvent(conn, reportId, report.state(), NavReportState.PENDING,
                        "Queued again by hand after NAV did not show the invoice", actor, now);
            }
            return null;
        });
        return true;
    }

    private boolean recordOutgoingRequest(NavReport report, String requestId, LocalDateTime leaseUntil) {
        LocalDateTime now = BusinessClock.now();
        return db.executeInImmediateTransaction(conn -> {
            if (!reports.recordOutgoingRequest(conn, report.id(), requestId, leaseUntil, now)) {
                return false;
            }
            reports.addEvent(conn, report.id(), report.state(), report.state(),
                    "Prepared NAV request " + requestId, null, now);
            return true;
        });
    }

    private boolean submitOne(NavClient client, NavReport report, String requestId, String token, String xml) {
        String transactionId = null;
        try {
            transactionId = client.manageInvoice(requestId, token,
                    List.of(new NavClient.Submission(report.operation(), xml)));
            String acceptedId = transactionId;
            LocalDateTime now = BusinessClock.now();
            boolean submitted = db.executeInTransaction(conn -> {
                NavReportLifecycle.require(report.state(), NavReportState.SUBMITTED);
                if (!reports.markSubmitted(conn, report.id(), requestId, acceptedId, 1, now)) {
                    return false;
                }
                reports.addEvent(conn, report.id(), report.state(), NavReportState.SUBMITTED,
                        "Transaction " + acceptedId, null, now);
                return true;
            });
            if (submitted) {
                LOG.info("Reported invoice {} to NAV as transaction {}", report.invoiceNumber(), acceptedId);
                return true;
            }
        } catch (RuntimeException ex) {
            LOG.warn("NAV request {} needs review after {}", requestId, ex.getClass().getSimpleName());
        }
        recordReviewEvidence(report, requestId, transactionId);
        return false;
    }

    private void recordReviewEvidence(NavReport report, String requestId, String transactionId) {
        String evidence = transactionId == null
                ? "No NAV acknowledgement received for request " + requestId
                : "NAV accepted request " + requestId + " as transaction " + transactionId;
        // The original request stamp was saved before the network call and survives a crash or local write failure.
        // If possible, keep a separate record of any response that reached this process.
        try {
            LocalDateTime now = BusinessClock.now();
            db.runInTransaction(conn -> reports.addEvent(
                    conn, report.id(), report.state(), report.state(), evidence, null, now));
        } catch (RuntimeException ex) {
            LOG.warn("Report {} could not retain evidence in the database. {}", report.id(), evidence);
        }
    }

    /** @return true when the report reached a final state on this pass */
    private boolean pollOne(NavClient client, NavReport report) {
        List<NavResponses.ProcessingResult> results = client.queryTransactionStatus(report.transactionId());
        NavResponses.ProcessingResult mine = results.stream()
                .filter(result -> result.index() == report.invoiceIndex())
                .findFirst()
                .orElse(null);
        if (mine == null) {
            return false;
        }
        String status = mine.invoiceStatus() == null ? "" : mine.invoiceStatus().toUpperCase(Locale.ROOT);
        NavReportState target = switch (status) {
            case "DONE", "SAVED" -> mine.hasError() ? NavReportState.ERROR
                    : mine.hasWarning() ? NavReportState.WARN : NavReportState.DONE;
            case "ABORTED" -> NavReportState.ABORTED;
            // RECEIVED and PROCESSING mean NAV has it and is still working; there is nothing to decide yet.
            default -> null;
        };
        if (target == null) {
            return false;
        }
        LocalDateTime now = BusinessClock.now();
        boolean updated = db.executeInImmediateTransaction(conn -> {
            NavReport current = reports.findById(conn, report.id()).orElse(null);
            if (current == null || current.state() != NavReportState.SUBMITTED
                    || !java.util.Objects.equals(current.transactionId(), report.transactionId())) {
                return false;
            }
            NavReportLifecycle.require(current.state(), target);
            reports.markOutcome(conn, report.id(), target, firstCode(mine), mine.messageText(), now);
            reports.addEvent(conn, report.id(), current.state(), target, mine.messageText(), null, now);
            return true;
        });
        if (updated && target.needsAttention()) {
            alert(report, mine.messageText());
        }
        return updated;
    }

    private static String firstCode(NavResponses.ProcessingResult result) {
        return result.messages().isEmpty() ? null : result.messages().get(0).code();
    }

    private boolean defer(NavReport report, LocalDateTime leaseUntil, String message) {
        long minutes = (long) Math.pow(2, Math.min(report.attemptCount(), 5));
        LocalDateTime now = BusinessClock.now();
        return db.executeInTransaction(conn ->
                reports.scheduleRetry(conn, report.id(), report.state(), message,
                        now.plusMinutes(minutes), now, leaseUntil));
    }

    private boolean fail(NavReport report, LocalDateTime leaseUntil, String code, String message) {
        LocalDateTime now = BusinessClock.now();
        boolean failed = db.executeInTransaction(conn -> {
            if (!reports.failPreparation(conn, report.id(), leaseUntil, code, message, now)) {
                return false;
            }
            reports.addEvent(conn, report.id(), report.state(), NavReportState.ERROR, message, null, now);
            return true;
        });
        if (failed) {
            alert(report, message);
        }
        return failed;
    }

    /**
     * Tells the people who answer for the company's tax position that an invoice is not reported. This is the
     * alert path the obligation needs: a failure that only ever reaches a log file is a failure nobody acts on.
     */
    private void alert(NavReport report, String message) {
        try {
            notifications.notifyRoles(RoleCode.MANAGEMENT, "NAV",
                    "Invoice " + report.invoiceNumber() + " is not reported to NAV",
                    message == null || message.isBlank() ? "NAV rejected the report." : message,
                    "ADMIN");
        } catch (RuntimeException ex) {
            LOG.warn("Could not raise the NAV reporting alert: {}", ex.getMessage());
        }
    }

    // ---------------------------------------------------------------- operator actions

    private long requireOperator(long userId) {
        return session.requireAuthorizedActor(userId, operatorAccess, "You do not have access to NAV reporting actions.");
    }

    /** Puts a failed report back in the queue, by hand, after somebody has fixed what NAV complained about. */
    public void retry(long reportId, long userId) {
        long actor = requireOperator(userId);
        LocalDateTime now = BusinessClock.now();
        db.executeInImmediateTransaction(conn -> {
            NavReport report = reports.findById(conn, reportId)
                    .orElseThrow(() -> new IllegalArgumentException("No such report: " + reportId));
            NavReportLifecycle.require(report.state(), NavReportState.PENDING);
            if (!reports.resetForManualRetry(conn, reportId, report.state(), now)) {
                throw UserFacingException.invalidState("error.nav.verify_before_retry",
                        "Verify the existing NAV request before retrying this report.");
            }
            reports.addEvent(conn, reportId, report.state(), NavReportState.PENDING, "Retried by hand", actor, now);
            return null;
        });
    }

    /**
     * Records that a technical annulment has been asked for.
     *
     * <p>This application cannot complete one. Annulment says an earlier report was wrong, and NAV requires a
     * human to approve that in its own web interface before it takes effect — so what happens here is the
     * request and the evidence of it, and the state says plainly that the matter is not closed.
     */
    public void requestAnnulment(long reportId, String reason, long userId) {
        long actor = requireOperator(userId);
        if (reason == null || reason.isBlank()) {
            throw UserFacingException.invalidInput("error.nav.annulment_reason_required",
                    "An annulment needs a reason; NAV asks for one.");
        }
        LocalDateTime now = BusinessClock.now();
        NavReport report = db.executeInImmediateTransaction(conn -> {
            NavReport current = reports.findById(conn, reportId)
                    .orElseThrow(() -> new IllegalArgumentException("No such report: " + reportId));
            NavReportLifecycle.require(current.state(), NavReportState.ANNUL_REQUESTED);
            reports.markOutcome(conn, reportId, NavReportState.ANNUL_REQUESTED, null, reason, now);
            reports.addEvent(conn, reportId, current.state(), NavReportState.ANNUL_REQUESTED, reason, actor, now);
            return current;
        });
        LOG.info("Annulment requested for invoice {} by user {}", report.invoiceNumber(), actor);
    }

    public List<NavReport> all() {
        return reports.findAll();
    }

    public NavReportDao dao() {
        return reports;
    }

    // ---------------------------------------------------------------- assembling the document

    /** Builds the reportable document for a queued row, from the invoice as it stands now. */
    public ReportableInvoice assemble(NavReport report) {
        return db.executeInTransaction(conn -> {
            Invoice invoice = invoices.findById(conn, report.invoiceId())
                    .orElseThrow(() -> new NavException("The invoice has gone", false));
            List<InvoiceItem> items = invoices.findItemsByInvoiceId(conn, invoice.id());
            CompanyProfile company = settings.getCompanyProfile();
            NavSettings navSettings = settings.getNavSettings();
            Exemption exemption = exemptionFor(conn, invoice.effectiveTaxTypeCode());
            ReportableInvoice.Reference reference = null;
            // A cancellation concerns the supply the original invoice was for.
            Invoice supplied = invoice;
            if (report.operation() == NavOperation.STORNO || report.operation() == NavOperation.MODIFY) {
                Long originalId = invoices.findCreditForInvoiceId(conn, invoice.id());
                Invoice original = originalId == null ? null : invoices.findById(conn, originalId).orElse(null);
                if (original == null) {
                    throw NavException.localized("error.nav.cancellation_original_required",
                            "A cancellation must name the invoice it cancels, and this one has no link to an original.",
                            false);
                }
                reference = new ReportableInvoice.Reference(original.invoiceNumber(),
                        reports.countAmendments(conn, originalId),
                        invoices.findItemsByInvoiceId(conn, originalId).size());
                supplied = original;
            }
            Map<Long, Invoice> deducted = new HashMap<>();
            for (var link : invoices.findAdvanceDeductions(conn, invoice.id()).entrySet()) {
                deducted.put(link.getKey(), invoices.findById(conn, link.getValue()).orElseThrow());
            }
            return build(invoice, items, company, navSettings, exemption, report.operation(), reference,
                    invoices.supplyDate(conn, supplied),
                    supplied.category() == InvoiceCategory.ADVANCE_PAYMENT, deducted);
        });
    }

    private static ReportableInvoice build(Invoice invoice, List<InvoiceItem> items, CompanyProfile company,
                                           NavSettings navSettings, Exemption exemption,
                                           NavOperation operation, ReportableInvoice.Reference reference,
                                           LocalDate supplyDate, boolean prepayment,
                                           Map<Long, Invoice> deducted) {
        BigDecimal rate = exchangeRate(invoice);
        // A cancellation takes back what the original stated, so it reports the same lines with their signs turned.
        BigDecimal sign = operation == NavOperation.STORNO ? BigDecimal.ONE.negate() : BigDecimal.ONE;
        List<ReportableInvoice.Line> lines = new ArrayList<>();
        int number = 1;
        for (InvoiceItem item : items) {
            BigDecimal net = item.lineNet();
            BigDecimal vat = CurrencyDef.lineVat(net, invoice.vatRate());
            // A deducted prepayment keeps the forint value it was billed at.
            Invoice advance = deducted.get(item.id());
            ReportableInvoice.Advance mark = advance != null
                    ? new ReportableInvoice.Advance(advance.invoiceNumber(), advance.paidDate(), exchangeRate(advance))
                    : prepayment ? new ReportableInvoice.Advance(null, null, null) : null;
            lines.add(new ReportableInvoice.Line(
                    number++, item.description(), item.quantity().multiply(sign), unitOfMeasure(item.unit()),
                    item.unitPrice(), invoice.vatRate(), exemption.code(), exemption.reason(),
                    amounts(net.multiply(sign), vat.multiply(sign),
                            advance != null ? exchangeRate(advance) : rate), mark));
        }
        ReportableInvoice.Amounts summary =
                amounts(invoice.netAmount().multiply(sign), invoice.vatAmount().multiply(sign), rate);
        if (!deducted.isEmpty()) {
            summary = new ReportableInvoice.Amounts(
                    summary.net(), sum(lines, ReportableInvoice.Amounts::netHuf),
                    summary.vat(), sum(lines, ReportableInvoice.Amounts::vatHuf),
                    summary.gross(), sum(lines, ReportableInvoice.Amounts::grossHuf));
        }
        return new ReportableInvoice(
                operation,
                invoice.invoiceNumber(),
                invoice.issueDate(),
                supplyDate,
                // NAV's paymentDate is the deadline for payment, not the day it was paid.
                invoice.dueDate(),
                supplier(company, navSettings),
                customer(invoice),
                vatStatus(invoice),
                invoice.effectiveCurrencyCode(),
                rate,
                lines,
                summary,
                reference);
    }

    private static BigDecimal sum(List<ReportableInvoice.Line> lines,
                                  Function<ReportableInvoice.Amounts, BigDecimal> part) {
        return lines.stream().map(line -> part.apply(line.amounts())).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static ReportableInvoice.Amounts amounts(BigDecimal net, BigDecimal vat, BigDecimal rate) {
        BigDecimal gross = net.add(vat);
        return new ReportableInvoice.Amounts(
                net, huf(net, rate), vat, huf(vat, rate), gross, huf(gross, rate));
    }

    /** The forint equivalent the report must carry, whatever the invoice was written in. */
    private static BigDecimal huf(BigDecimal amount, BigDecimal rate) {
        return amount.multiply(rate).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal exchangeRate(Invoice invoice) {
        if ("HUF".equalsIgnoreCase(invoice.effectiveCurrencyCode())) {
            return BigDecimal.ONE;
        }
        BigDecimal rate = invoice.exchangeRate();
        if (rate == null || rate.signum() <= 0) {
            throw NavException.localized("error.nav.fx_rate_required",
                    "Invoice " + invoice.invoiceNumber() + " is in " + invoice.effectiveCurrencyCode()
                            + " but carries no exchange rate, and the report must state the forint amounts.",
                    false);
        }
        return rate;
    }

    private static ReportableInvoice.Party supplier(CompanyProfile company, NavSettings navSettings) {
        CompanyProfile.Address address = company.addressParts();
        return new ReportableInvoice.Party(
                company.name(),
                navSettings.value(NavSettings.Field.TAX_NUMBER),
                navSettings.value(NavSettings.Field.VAT_CODE),
                navSettings.value(NavSettings.Field.COUNTY_CODE),
                "HU",
                address.postalCode(),
                address.city(),
                address.street());
    }

    private static ReportableInvoice.Party customer(Invoice invoice) {
        String tax = invoice.partnerTaxNumber();
        ReportableInvoice.CustomerVatStatus status = vatStatus(invoice);
        CompanyProfile.Address address = addressOf(invoice.partnerAddress());
        if (status == ReportableInvoice.CustomerVatStatus.DOMESTIC) {
            // A Hungarian tax number is eight digits, a VAT code and a county code.
            String core = tax.replaceAll("[^0-9]", "");
            return new ReportableInvoice.Party(
                    invoice.partnerName(),
                    core.substring(0, 8),
                    core.length() >= 9 ? core.substring(8, 9) : null,
                    core.length() >= 11 ? core.substring(9, 11) : null,
                    "HU",
                    address.postalCode(),
                    address.city(),
                    address.street());
        }
        // A foreign number is reported whole, prefix included: ATU12345678 is an Austrian VAT number, and
        // its digits alone are nobody's. The country is the one the prefix names, never Hungary.
        String foreign = tax == null ? null : tax.replaceAll("\\s", "").toUpperCase(Locale.ROOT);
        return new ReportableInvoice.Party(
                invoice.partnerName(),
                foreign,
                null,
                null,
                countryOf(foreign),
                address.postalCode(),
                address.city(),
                address.street());
    }

    /** Four to six digits, or the "811 06" form, then the town, then optionally the street. */
    private static final java.util.regex.Pattern POSTAL_ADDRESS =
            java.util.regex.Pattern.compile("^(\\d{3} ?\\d{2}|\\d{4,6})\\s+([^,]+?)\\s*(?:,\\s*(.*))?$");

    /**
     * Splits the one-line address an invoice keeps into the parts NAV asks for. An address that does not open
     * with a postcode is sent whole, and the writer fills in the missing postcode.
     */
    static CompanyProfile.Address addressOf(String line) {
        String text = line == null ? "" : line.strip();
        var parts = POSTAL_ADDRESS.matcher(text);
        if (parts.matches()) {
            return new CompanyProfile.Address(parts.group(3), parts.group(2), parts.group(1));
        }
        return new CompanyProfile.Address(text, text, "");
    }

    /**
     * Who the buyer is for VAT purposes, decided once and used for both the status and the number.
     *
     * <p>Domestic is a number that says it is Hungarian: an {@code HU} prefix, or the bare eight- or
     * eleven-digit form ({@code 12345678} or {@code 12345678-2-42}). A number that opens with any other
     * two letters is foreign. Before pass 33 everything without an {@code HU} prefix counted as Hungarian,
     * so an Austrian buyer was reported as Hungarian taxpayer 12345678.
     */
    public static ReportableInvoice.CustomerVatStatus classify(String taxNumber) {
        if (taxNumber == null || taxNumber.isBlank()) {
            return ReportableInvoice.CustomerVatStatus.PRIVATE_PERSON;
        }
        String compact = taxNumber.replaceAll("\\s", "").toUpperCase(Locale.ROOT);
        if (compact.startsWith("HU") && compact.substring(2).replaceAll("[^0-9]", "").length() >= 8) {
            return ReportableInvoice.CustomerVatStatus.DOMESTIC;
        }
        if (compact.matches("\\d{8}(-?\\d-?\\d{2})?")) {
            return ReportableInvoice.CustomerVatStatus.DOMESTIC;
        }
        return ReportableInvoice.CustomerVatStatus.OTHER;
    }

    /** The ISO country a VAT prefix names; Greece writes EL on its VAT numbers and GR everywhere else. */
    private static String countryOf(String compactTaxNumber) {
        if (compactTaxNumber == null || !compactTaxNumber.matches("[A-Z]{2}.*")) {
            return "";
        }
        String prefix = compactTaxNumber.substring(0, 2);
        return "EL".equals(prefix) ? "GR" : prefix;
    }

    private static ReportableInvoice.CustomerVatStatus vatStatus(Invoice invoice) {
        return classify(invoice.partnerTaxNumber());
    }

    private static String unitOfMeasure(String unit) {
        if (unit == null) {
            return "OWN";
        }
        return switch (unit.trim().toLowerCase(Locale.ROOT)) {
            case "kg" -> "KILOGRAM";
            case "db", "pcs", "piece" -> "PIECE";
            default -> "OWN";
        };
    }

    /** The NAV exemption code configured against a tax type, if any. */
    private record Exemption(String code, String reason) { }

    private Exemption exemptionFor(Connection conn, String taxCode) throws SQLException {
        String sql = "SELECT nav_vat_exemption_case, nav_vat_exemption_reason FROM tax_types"
                + " WHERE upper(code) = upper(?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, taxCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Exemption(rs.getString(1), rs.getString(2)) : new Exemption(null, null);
            }
        }
    }
}
