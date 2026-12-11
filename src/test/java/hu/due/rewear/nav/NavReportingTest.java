package hu.due.rewear.nav;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.AppModule;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.NavOperation;
import hu.due.rewear.model.NavReport;
import hu.due.rewear.model.NavReportState;
import hu.due.rewear.model.NavSettings;
import hu.due.rewear.model.NavSettings.Field;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.service.NavReportLifecycle;
import hu.due.rewear.service.NavReportingService;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The reporting path end to end, against a service of our own running on this machine.
 *
 * <p>The live tax authority is never contacted, and these tests are written so that it could not be: the
 * client is pointed at a local address, and the one test that proves the switch works asserts that the local
 * service received nothing at all.
 */
class NavReportingTest {

    private static final String SIGN_KEY = "sign-key-abcdefghijklmno";
    private static final String EXCHANGE_KEY = "0123456789abcdef";

    @TempDir
    Path tempDir;

    private AppContext ctx;
    private FakeNavService nav;
    private NavReportingService reporting;
    private long userId;

    @BeforeEach
    void setUp() throws IOException {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(new DatabaseManager(tempDir.resolve("nav.db")),
                new AppPreferences(tempDir.resolve("nav.properties")), i18n);
        var admin = ctx.getUserDao().findByUsername("admin").orElseThrow();
        ctx.getSession().login(admin);
        userId = admin.id();
        nav = new FakeNavService(SIGN_KEY, EXCHANGE_KEY);
        reporting = new NavReportingService(ctx.getDatabaseManager(), ctx.getNavReportDao(),
                ctx.getInvoiceDao(), ctx.getSettingsDao(), ctx.getNavCredentialStore(),
                ctx.getNotificationService(), ctx.getSession(), actor -> actor == userId,
                settings -> new NavHttpClient(nav.baseUrl(), settings,
                        ctx.getNavCredentialStore().load()));
        ctx.getInvoiceService().setReportingHook(reporting);
    }

    @AfterEach
    void tearDown() {
        nav.close();
    }

    // ------------------------------------------------------------------ queueing

    @Test
    void issuingAnOutgoingInvoiceQueuesItForReporting() {
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);

        NavReport report = reportFor(invoice.id());
        assertEquals(NavOperation.CREATE, report.operation());
        assertEquals(NavReportState.PENDING, report.state());
        assertFalse(ctx.getNavReportDao().findEvents(report.id()).isEmpty(),
                "The queueing itself is part of the evidence and belongs in the history");
    }

    @Test
    void aDraftIsNotReportedAndAnIncomingInvoiceIsSomebodyElsesReport() {
        var draft = outgoingInvoice(InvoiceStatus.DRAFT);
        var purchase = ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.INCOMING, InvoiceCategory.RAW_STOCK_PURCHASE, null, null,
                "Beszállító Kft.", "22222222-2-07", "1095 Budapest", "seller@test.hu",
                "Raw stock", new BigDecimal("100"), "kg", new BigDecimal("2"),
                new BigDecimal("27"), "HU-27", "HUF", BusinessClock.today(),
                BusinessClock.today().plusDays(30), InvoiceStatus.ISSUED, userId);

        assertTrue(ctx.getNavReportDao().findLatestForInvoice(draft.id()).isEmpty(),
                "A draft is not an invoice yet");
        assertTrue(ctx.getNavReportDao().findLatestForInvoice(purchase.id()).isEmpty(),
                "The supplier reports their own outgoing invoice");
    }

    @Test
    void issuingADraftLaterQueuesItThen() {
        var draft = outgoingInvoice(InvoiceStatus.DRAFT);
        assertTrue(ctx.getNavReportDao().findLatestForInvoice(draft.id()).isEmpty());

        ctx.getInvoiceService().changeStatus(draft.id(), InvoiceStatus.ISSUED, userId);

        assertEquals(NavOperation.CREATE, reportFor(draft.id()).operation());
    }

    @Test
    void aCreditNoteIsQueuedAsACancellationNamingTheOriginal() {
        // The identity is configured but reporting stays off: this checks the document, not the sending.
        enableReporting(false);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        var creditNote = ctx.getInvoiceService().issueCreditNote(invoice.id(), userId);

        NavReport report = reportFor(creditNote.id());
        assertEquals(NavOperation.STORNO, report.operation());

        String xml = NavInvoiceXmlWriter.toXml(reporting.assemble(report));
        assertTrue(xml.contains("<originalInvoiceNumber>" + invoice.invoiceNumber() + "</originalInvoiceNumber>"),
                "A cancellation that does not name what it cancels is not a cancellation");
        assertTrue(xml.contains("<modificationIndex>1</modificationIndex>"),
                "NAV orders a chain of corrections by this index");
        // 250 kg at 400 HUF plus 27%, taken back.
        assertAll(
                () -> assertTrue(xml.contains("<quantity>-250</quantity>"), xml),
                () -> assertTrue(xml.contains("<unitPrice>400"), xml),
                () -> assertTrue(xml.contains("<lineNetAmount>-100000"), xml),
                () -> assertTrue(xml.contains("<lineVatAmount>-27000"), xml),
                () -> assertTrue(xml.contains("<invoiceNetAmount>-100000"), xml),
                () -> assertTrue(xml.contains("<invoiceVatAmount>-27000"), xml),
                () -> assertTrue(xml.contains("<invoiceGrossAmount>-127000"), xml),
                () -> assertTrue(xml.contains("<lineModificationReference><lineNumberReference>2</lineNumberReference>"
                        + "<lineOperation>CREATE</lineOperation></lineModificationReference>"), xml),
                () -> assertTrue(xml.contains("<base:postalCode>2400</base:postalCode><base:city>Dunaújváros</base:city>"),
                        xml));
    }

    @Test
    void anInvoiceAndItsCancellationPassNavsOwnSchema() {
        enableReporting(false);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        String created = NavInvoiceXmlWriter.toXml(reporting.assemble(reportFor(invoice.id())));
        var creditNote = ctx.getInvoiceService().issueCreditNote(invoice.id(), userId);
        String cancelled = NavInvoiceXmlWriter.toXml(reporting.assemble(reportFor(creditNote.id())));

        NavSchema.assertValid(created);
        NavSchema.assertValid(cancelled);
    }

    @Test
    void aForeignCurrencyInvoiceToAPrivateBuyerWithItsOwnUnitPassesNavsSchema() {
        enableReporting(false);
        var invoice = ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, null,
                "Kiss Anna", null, "Fő utca 1.", "anna@test.hu",
                "Pallet hire", new BigDecimal("2"), "pallet", new BigDecimal("3.50"),
                new BigDecimal("27"), "HU-27", "EUR", BusinessClock.today(),
                BusinessClock.today().plusDays(14), InvoiceStatus.ISSUED, userId);

        NavSchema.assertValid(NavInvoiceXmlWriter.toXml(reporting.assemble(reportFor(invoice.id()))));
    }

    @Test
    void aForintInvoiceKeepsTwoDecimalsAndItsVatIsTheSumOfItsLines() {
        enableReporting(false);
        var line = new hu.due.rewear.service.InvoiceService.InvoiceLineInput(
                "Label", BigDecimal.ONE, "db", new BigDecimal("1.05"));
        var invoice = ctx.getInvoiceService().createMultiLineManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, null,
                "Pontos Kft.", "11111111-2-07", "2400 Dunaújváros", "buyer@test.hu",
                List.of(line, line, line), new BigDecimal("27"), "HU-27", "HUF", BusinessClock.today(),
                BusinessClock.today().plusDays(14), InvoiceStatus.ISSUED, userId);

        // 27% of 1.05 is 0.28 on each line; 27% of the 3.15 total would be 0.85.
        assertEquals(new BigDecimal("3.15"), invoice.netAmount());
        assertEquals(new BigDecimal("0.84"), invoice.vatAmount());
        assertEquals(new BigDecimal("3.99"), invoice.grossAmount());
        String xml = NavInvoiceXmlWriter.toXml(reporting.assemble(reportFor(invoice.id())));
        assertTrue(xml.contains("<invoiceVatAmount>0.84</invoiceVatAmount>"), xml);
        assertEquals("3.99 HUF", hu.due.rewear.model.CurrencyDef.formatAmount(invoice.grossAmount(), "HUF", 0));
        assertEquals("400 HUF", hu.due.rewear.model.CurrencyDef.formatAmount(new BigDecimal("400.00"), "HUF", 0));
    }

    @Test
    void navIsToldTheDayTheOrderShippedAndTheDayPaymentIsDue() throws SQLException {
        enableReporting(false);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        var shipped = BusinessClock.today().minusDays(3);
        String uninvoiced = "(SELECT MIN(o.id) FROM orders o WHERE NOT EXISTS"
                + " (SELECT 1 FROM invoices i WHERE i.order_id = o.id))";
        ctx.getDatabaseManager().runInTransaction(conn -> {
            try (Statement st = conn.createStatement()) {
                st.execute("UPDATE orders SET shipped_at = '" + shipped + "T10:00:00Z' WHERE id = " + uninvoiced);
                st.execute("UPDATE invoices SET order_id = " + uninvoiced + " WHERE id = " + invoice.id());
            }
        });
        String created = NavInvoiceXmlWriter.toXml(reporting.assemble(reportFor(invoice.id())));
        var creditNote = ctx.getInvoiceService().issueCreditNote(invoice.id(), userId);
        String cancelled = NavInvoiceXmlWriter.toXml(reporting.assemble(reportFor(creditNote.id())));

        assertTrue(created.contains("<invoiceDeliveryDate>" + shipped + "</invoiceDeliveryDate>"), created);
        assertTrue(created.contains("<paymentDate>" + invoice.dueDate() + "</paymentDate>"), created);
        assertTrue(cancelled.contains("<invoiceDeliveryDate>" + shipped + "</invoiceDeliveryDate>"), cancelled);
        NavSchema.assertValid(created);
    }

    @Test
    void aPrepaymentIsMarkedAndTheFinalInvoiceNamesItAndItsRateInNavsOwnSchema() {
        enableReporting(false);
        var invoices = ctx.getInvoiceService();
        var pkg = ctx.getPackageDao().findByFilter(null).stream()
                .filter(p -> p.status() == hu.due.rewear.model.PackageStatus.IN_STOCK).findFirst().orElseThrow();
        long buyer = ctx.getCustomerDao().findBuyers(true).get(0).id();
        long orderId = ctx.getOrderService().createOrder(buyer, "EUR", null, userId).id();
        ctx.getOrderService().addPackageToOrder(orderId, pkg.id(), java.math.BigDecimal.TEN, userId);
        var tax = ctx.getFinanceConfigDao().findTaxTypeByCode("HU-27").orElseThrow();
        var advance = invoices.issueAdvanceInvoice(orderId, java.math.BigDecimal.TEN, tax,
                BusinessClock.today(), userId, new java.math.BigDecimal("390"));
        ctx.getOrderService().shipOrder(orderId, userId);
        var sale = invoices.saveReviewedOrder(invoices.reviewOrder(orderId), tax, userId,
                new java.math.BigDecimal("400"));

        String prepaid = NavInvoiceXmlWriter.toXml(reporting.assemble(reportFor(advance.id())));
        String finished = NavInvoiceXmlWriter.toXml(reporting.assemble(reportFor(sale.id())));
        var credit = invoices.issueCreditNote(sale.id(), userId);
        String cancelled = NavInvoiceXmlWriter.toXml(reporting.assemble(reportFor(credit.id())));

        assertTrue(prepaid.contains("<advanceData><advanceIndicator>true</advanceIndicator></advanceData>"), prepaid);
        for (String xml : java.util.List.of(finished, cancelled)) {
            assertTrue(xml.contains("<advanceOriginalInvoice>" + advance.invoiceNumber() + "</advanceOriginalInvoice>"),
                    xml);
            assertTrue(xml.contains("<advancePaymentDate>" + BusinessClock.today() + "</advancePaymentDate>"), xml);
            assertTrue(xml.contains("<advanceExchangeRate>390"), xml);
        }
        // The deducted line keeps the forint value it was billed at, not today's.
        assertTrue(finished.contains("<lineNetAmountHUF>-3900"), finished);
        NavSchema.assertValid(prepaid);
        NavSchema.assertValid(finished);
        NavSchema.assertValid(cancelled);
    }

    // ------------------------------------------------------------------ the switch

    @Test
    void nothingIsSentWhileReportingIsSwitchedOff() {
        enableReporting(false);
        outgoingInvoice(InvoiceStatus.ISSUED);

        var run = reporting.runQueue(userId);

        assertFalse(run.didSomething());
        assertEquals(List.of(), nav.requests, "Not one request may leave while reporting is off");
        assertEquals(NavReportState.PENDING, reportFor(lastInvoiceId()).state(),
                "The queue still fills, so the backlog is visible when it is switched on");
    }

    @Test
    void credentialsAreNeverStoredInTheDatabaseAndTheFileIsOwnerOnly() throws SQLException, IOException {
        enableReporting(true);

        var store = ctx.getNavCredentialStore();
        assertTrue(store.exists());
        assertTrue(store.isProtected(), "The credentials file must not be readable by other accounts");
        assertEquals("rw-------",
                java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(store.file())));

        try (Connection conn = ctx.getDatabaseManager().getConnection();
             Statement st = conn.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM app_settings WHERE setting_value IN ('"
                     + SIGN_KEY + "', '" + EXCHANGE_KEY + "', 'Technical-Pass-2026')")) {
            rs.next();
            assertEquals(0, rs.getInt(1), "A secret in the database travels with every backup");
        }
    }

    // ------------------------------------------------------------------ the happy path

    @Test
    void anIssuedInvoiceIsSentConfirmedAndRecordedAsReported() {
        enableReporting(true);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);

        var run = reporting.runQueue(userId);

        assertEquals(1, run.submitted());
        assertNull(nav.signatureProblem, "The signature NAV would check did not verify: " + nav.signatureProblem);
        assertEquals(1, nav.submittedInvoices.size());
        assertTrue(nav.submittedInvoices.get(0).contains("<invoiceNumber>" + invoice.invoiceNumber()),
                "The document NAV receives must be the invoice that was issued");
        assertTrue(nav.submittedInvoices.get(0).contains("<invoiceNetAmountHUF>"),
                "The report states the forint amounts whatever the invoice was written in");

        NavReport submitted = reportFor(invoice.id());
        assertEquals(NavReportState.SUBMITTED, submitted.state());
        assertEquals("TX0001", submitted.transactionId(), "The transaction id is the evidence of reporting");

        var second = reporting.runQueue(userId);
        assertEquals(1, second.confirmed());
        NavReport done = reportFor(invoice.id());
        assertEquals(NavReportState.DONE, done.state());
        assertTrue(done.state().isReported());
        assertNotNull(done.completedAt());
        nav.requests.forEach(request -> NavSchema.assertValidRequest(request.substring(request.indexOf(' ') + 1)));
    }

    @Test
    void whileNavIsStillProcessingTheReportWaitsRatherThanGuessing() {
        enableReporting(true);
        nav.outcome = FakeNavService.Outcome.PROCESSING;
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);

        reporting.runQueue(userId);
        var second = reporting.runQueue(userId);

        assertEquals(0, second.confirmed());
        assertEquals(NavReportState.SUBMITTED, reportFor(invoice.id()).state());
    }

    @Test
    void warningsCountAsReportedButSayWhatNavComplainedAbout() {
        enableReporting(true);
        nav.outcome = FakeNavService.Outcome.WARN;
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);

        reporting.runQueue(userId);
        reporting.runQueue(userId);

        NavReport report = reportFor(invoice.id());
        assertEquals(NavReportState.WARN, report.state());
        assertTrue(report.state().isReported());
        assertTrue(report.message().contains("INCORRECT_EXCHANGE_RATE"));
    }

    // ------------------------------------------------------------------ failures

    @Test
    void aRejectionLeavesTheInvoiceUnreportedAndTellsSomebody() {
        enableReporting(true);
        nav.outcome = FakeNavService.Outcome.ERROR;
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);

        reporting.runQueue(userId);
        reporting.runQueue(userId);

        NavReport report = reportFor(invoice.id());
        assertEquals(NavReportState.ERROR, report.state());
        assertTrue(report.state().needsAttention());
        assertFalse(report.state().isReported(), "A rejected report is not a report");
        assertTrue(report.message().contains("INVALID_CUSTOMER_VAT"));

        int before = nav.requests.size();
        reporting.runQueue(userId);
        assertEquals(before, nav.requests.size(),
                "A rejection on content must not be retried in a loop; it needs a person");
    }

    @Test
    void anOutageIsRetriedLaterRatherThanTreatedAsARejection() {
        enableReporting(true);
        nav.failWithStatus = 503;
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);

        var run = reporting.runQueue(userId);

        assertEquals(1, run.deferred());
        NavReport report = reportFor(invoice.id());
        assertEquals(NavReportState.PENDING, report.state(), "The invoice is still reportable");
        assertEquals(1, report.attemptCount());
        assertTrue(report.nextAttemptAt().isAfter(BusinessClock.now()),
                "A deferred report waits; hammering an outage helps nobody");

        nav.failWithStatus = 0;
        // The wait is real, so the queue is told to try now the way an operator would.
        reporting.retry(report.id(), userId);
        assertEquals(1, reporting.runQueue(userId).submitted());
    }

    @Test
    void anAcceptedInvoiceWithAMissingResponseIdIsNeverAutomaticallySentAgain() {
        enableReporting(true);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        nav.omitTransactionId = true;
        assertEquals(1, reporting.runQueue(userId).needsReview());
        assertEquals(1, nav.submittedInvoices.size());

        var afterResponse = java.time.Clock.offset(BusinessClock.clock(), java.time.Duration.ofMinutes(30));
        BusinessClock.useForTesting(afterResponse);
        try {
            nav.omitTransactionId = false;
            serviceWith(this::realClient).runQueue(userId);
            assertEquals(1, nav.submittedInvoices.size(), "A missing acknowledgement cannot authorize a resend");
            var report = reportFor(invoice.id());
            assertNotNull(report.requestId());
            assertEquals(nav.lastManageRequestId, report.requestId(), "The saved reference was sent to NAV");
            assertNull(report.transactionId());
            assertTrue(report.needsSubmissionReview());
            assertTrue(ctx.getNavReportDao().findDue(BusinessClock.now()).isEmpty());
            assertThrows(IllegalStateException.class, () -> reporting.retry(report.id(), userId));
        } finally {
            BusinessClock.resetForTesting();
        }
    }

    @Test
    void anUnansweredSendIsSettledByAskingNavWhenNavHasTheInvoice() {
        enableReporting(true);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        nav.omitTransactionId = true;
        reporting.runQueue(userId);
        nav.holdsInvoice = true;

        later(() -> assertEquals(1, reporting.runQueue(userId).confirmed()));

        assertEquals(NavReportState.DONE, reportFor(invoice.id()).state());
        assertEquals(1, nav.submittedInvoices.size(), "NAV was asked, not sent the invoice again");
    }

    @Test
    void anUnansweredSendNavDoesNotShowIsFlaggedOnceAndSentAgainOnlyByAPerson() {
        enableReporting(true);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        nav.omitTransactionId = true;
        reporting.runQueue(userId);
        long reportId = reportFor(invoice.id()).id();
        assertEquals(0, nav.requests.stream().filter(r -> r.contains("queryInvoiceCheck")).count());
        assertThrows(IllegalStateException.class, () -> reporting.resendUnacknowledged(reportId, userId),
                "A request just sent may still be answered");

        later(() -> {
            assertEquals(1, reporting.runQueue(userId).needsReview());
            assertEquals(1, reporting.runQueue(userId).needsReview());
            long flags = ctx.getNavReportDao().findEvents(reportId).stream()
                    .filter(event -> String.valueOf(event.detail()).contains("A person has to decide"))
                    .count();
            assertEquals(1, flags, "People are told once");
            assertEquals(1, nav.submittedInvoices.size(), "The queue never resends on its own");

            nav.omitTransactionId = false;
            assertTrue(reporting.resendUnacknowledged(reportId, userId));
            assertEquals(1, reporting.runQueue(userId).submitted());
        });

        assertEquals(2, nav.submittedInvoices.size());
        assertEquals(NavReportState.SUBMITTED, reportFor(invoice.id()).state());
        nav.requests.forEach(request -> NavSchema.assertValidRequest(request.substring(request.indexOf(' ') + 1)));
    }

    /** Runs {@code work} as if ten minutes had passed, by which time no answer is still on its way. */
    private void later(Runnable work) {
        BusinessClock.useForTesting(
                java.time.Clock.offset(BusinessClock.clock(), java.time.Duration.ofMinutes(10)));
        try {
            work.run();
        } finally {
            BusinessClock.resetForTesting();
        }
    }

    @Test
    void aFailedLocalCommitAfterAcceptanceCannotPutTheInvoiceBackOnTheWire() throws SQLException {
        enableReporting(true);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        ctx.getDatabaseManager().runInTransaction(conn -> {
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("""
                        CREATE TRIGGER fixture_fail_nav_save BEFORE UPDATE OF state ON nav_invoice_reports
                        WHEN NEW.state = 'SUBMITTED'
                        BEGIN SELECT RAISE(ABORT, 'disposable commit failure'); END
                        """);
            }
        });

        reporting.runQueue(userId);

        var report = reportFor(invoice.id());
        assertEquals(1, nav.submittedInvoices.size());
        assertThrows(IllegalStateException.class, () -> reporting.retry(report.id(), userId));
        assertNotNull(report.requestId());
        assertTrue(ctx.getNavReportDao().findEvents(report.id()).stream()
                .anyMatch(event -> String.valueOf(event.detail()).contains("TX0001")),
                "Keep the transaction id even if the submitted state could not be written");
    }

    @Test
    void aZeroRatedInvoiceWithNoExemptionCaseIsRefusedWithSomethingActionable() {
        enableReporting(true);
        var invoice = ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, null,
                "Wien Textil GmbH", "ATU12345678", "1010 Wien", "buyer@test.at",
                "Sorted clothing", new BigDecimal("500"), "kg", new BigDecimal("1.20"),
                BigDecimal.ZERO, "EU-0", "EUR", BusinessClock.today(),
                BusinessClock.today().plusDays(14), InvoiceStatus.ISSUED, userId);

        reporting.runQueue(userId);

        NavReport report = reportFor(invoice.id());
        assertEquals(NavReportState.ERROR, report.state());
        assertTrue(report.message().toLowerCase().contains("exemption"),
                "The message must name what to fix, not just that something failed: " + report.message());
        assertEquals(List.of(), nav.submittedInvoices, "A document we know NAV would reject is not sent");
    }

    @Test
    void anExemptionCaseConfiguredOnTheTaxTypeIsReported() throws SQLException {
        enableReporting(true);
        ctx.getDatabaseManager().runInTransaction(conn -> {
            try (Statement st = conn.createStatement()) {
                st.execute("UPDATE tax_types SET nav_vat_exemption_case = 'AAM',"
                        + " nav_vat_exemption_reason = 'Intra-Community supply' WHERE code = 'EU-0'");
            }
        });
        ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, null,
                "Wien Textil GmbH", "ATU12345678", "1010 Wien", "buyer@test.at",
                "Sorted clothing", new BigDecimal("500"), "kg", new BigDecimal("1.20"),
                BigDecimal.ZERO, "EU-0", "EUR", BusinessClock.today(),
                BusinessClock.today().plusDays(14), InvoiceStatus.ISSUED, userId);

        assertEquals(1, reporting.runQueue(userId).submitted());
        assertTrue(nav.submittedInvoices.get(0).contains("<case>AAM</case>"));
        assertFalse(nav.submittedInvoices.get(0).contains("<vatPercentage>"),
                "An exempt line carries a case, not a rate");
        NavSchema.assertValid(nav.submittedInvoices.get(0));
    }

    @Test
    void marginSchemeAndSmallBusinessInvoicesAreReportedWithNavsOwnCodes() {
        enableReporting(true);
        for (String taxCode : List.of("MARGIN-0", "AAM-0")) {
            ctx.getInvoiceService().createManualInvoice(
                    InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, null,
                    "Dunatex Kft.", "12345678-2-13", "2400 Dunaujvaros, Fo ut 1.", "buyer@test.hu",
                    "Sorted clothing", new BigDecimal("10"), "kg", new BigDecimal("900"),
                    BigDecimal.ZERO, taxCode, "HUF", BusinessClock.today(),
                    BusinessClock.today().plusDays(14), InvoiceStatus.ISSUED, userId);
        }

        assertEquals(2, reporting.runQueue(userId).submitted());
        String margin = nav.submittedInvoices.get(0);
        assertTrue(margin.contains("<marginSchemeIndicator>SECOND_HAND</marginSchemeIndicator>"), margin);
        assertFalse(margin.contains("<vatExemption>"), "A margin scheme sale is not an exempt one");
        NavSchema.assertValid(margin);
        String small = nav.submittedInvoices.get(1);
        assertTrue(small.contains("<case>AAM</case>"), small);
        NavSchema.assertValid(small);
    }

    // ------------------------------------------------------------------ annulment and the state machine

    @Test
    void operatorActionsEnforceTheSignedInAdministratorAndRecordTheirIdentity() {
        enableReporting(true);
        nav.failWithStatus = 503;
        var deferredInvoice = outgoingInvoice(InvoiceStatus.ISSUED);
        assertEquals(1, reporting.runQueue(userId).deferred());
        NavReport deferred = reportFor(deferredInvoice.id());

        nav.failWithStatus = 0;
        var submittedInvoice = outgoingInvoice(InvoiceStatus.ISSUED);
        assertEquals(1, reporting.runQueue(userId).submitted());
        assertEquals(1, reporting.runQueue(userId).confirmed());
        NavReport done = reportFor(submittedInvoice.id());

        // The panel's production service sees the same database. Keep its remote transport switched off.
        enableReporting(false);
        var service = ctx.getNavReportingService();
        var manager = ctx.getUserDao().findByUsername("manager").orElseThrow();
        var admin = ctx.getSession().requireCurrentUser();
        var superAdmin = ctx.getUserDao().findByUsername("superadmin").orElseThrow();
        var deferredHistory = ctx.getNavReportDao().findEvents(deferred.id());
        var doneHistory = ctx.getNavReportDao().findEvents(done.id());

        ctx.getSession().logout();
        assertThrows(SecurityException.class, () -> service.runQueue(userId));
        ctx.getSession().login(manager);
        assertAll(
                () -> assertThrows(SecurityException.class, () -> service.runQueue(manager.id())),
                () -> assertThrows(SecurityException.class, () -> service.retry(deferred.id(), manager.id())),
                () -> assertThrows(SecurityException.class, () -> service.retry(deferred.id(), userId)),
                () -> assertThrows(SecurityException.class, () -> service.requestAnnulment(done.id(), "Correction", userId)));

        ctx.getSession().login(superAdmin);
        ctx.getRoleModuleService().setModuleEnabled(RoleCode.ADMIN, AppModule.ADMIN, false);
        ctx.getSession().login(admin);
        assertThrows(SecurityException.class, () -> service.requestAnnulment(done.id(), "Correction", userId));
        assertEquals(deferred, reportFor(deferredInvoice.id()));
        assertEquals(done, reportFor(submittedInvoice.id()));
        assertEquals(deferredHistory, ctx.getNavReportDao().findEvents(deferred.id()));
        assertEquals(doneHistory, ctx.getNavReportDao().findEvents(done.id()));

        ctx.getSession().login(superAdmin);
        ctx.getRoleModuleService().setModuleEnabled(RoleCode.ADMIN, AppModule.ADMIN, true);
        assertFalse(service.runQueue(superAdmin.id()).didSomething());
        ctx.getSession().login(admin);
        assertThrows(SecurityException.class, () -> service.retry(deferred.id(), superAdmin.id()));
        service.retry(deferred.id(), admin.id());
        service.requestAnnulment(done.id(), "Correction", admin.id());
        assertEquals(admin.id(), ctx.getNavReportDao().findEvents(deferred.id()).get(deferredHistory.size()).createdBy());
        assertEquals(admin.id(), ctx.getNavReportDao().findEvents(done.id()).get(doneHistory.size()).createdBy());
        assertEquals(NavReportState.ANNUL_REQUESTED, reportFor(submittedInvoice.id()).state());
    }

    @Test
    void annulmentIsRecordedAsAskedForAndNeverAsFinished() {
        enableReporting(true);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        reporting.runQueue(userId);
        reporting.runQueue(userId);
        long reportId = reportFor(invoice.id()).id();

        assertThrows(IllegalArgumentException.class, () -> reporting.requestAnnulment(reportId, "  ", userId),
                "NAV asks for a reason, so the application does too");
        reporting.requestAnnulment(reportId, "Reported against the wrong taxpayer", userId);

        NavReport report = reportFor(invoice.id());
        assertEquals(NavReportState.ANNUL_REQUESTED, report.state());
        assertFalse(report.state().isReported());
        assertEquals(Set.of(), NavReportLifecycle.allowedFrom(NavReportState.ANNUL_REQUESTED),
                "Only a human at NAV can move it on from here");
    }

    @Test
    void aReportedInvoiceIsNeverQuietlyReportedAgain() {
        assertFalse(NavReportLifecycle.allows(NavReportState.DONE, NavReportState.PENDING));
        assertFalse(NavReportLifecycle.allows(NavReportState.WARN, NavReportState.PENDING));
        assertFalse(NavReportLifecycle.allows(NavReportState.ERROR, NavReportState.DONE),
                "A rejected invoice becomes reported by being accepted, not by being relabelled");
        assertTrue(NavReportLifecycle.allows(NavReportState.ERROR, NavReportState.PENDING));
    }

    @Test
    void issuingTwiceDoesNotQueueTheSameInvoiceTwice() {
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        ctx.getInvoiceService().changeStatus(invoice.id(), InvoiceStatus.PAID, userId);
        ctx.getInvoiceService().changeStatus(invoice.id(), InvoiceStatus.ISSUED, userId);

        assertEquals(1, ctx.getNavReportDao().findAll().stream()
                .filter(report -> report.invoiceId() == invoice.id()).count(),
                "A duplicate report is something the company would then have to annul");
    }

    // ------------------------------------------------------------------ one invoice, one submission (pass 33)

    @Test
    void aSecondRunWhileTheFirstIsSendingSendsNothing() {
        enableReporting(true);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        // A second service over the same database stands for a second machine; the same service again stands
        // for a second click. Both are tried at the worst moment: while the first run is waiting on NAV.
        NavReportingService[] self = new NavReportingService[1];
        NavReportingService other = serviceWith(settings -> realClient(settings));
        java.util.List<NavReportingService.QueueRun> nested = new java.util.ArrayList<>();
        self[0] = serviceWith(settings -> new NavClient() {
            @Override
            public boolean queryInvoiceCheck(String invoiceNumber) {
                return false;
            }

            private final NavClient real = realClient(settings);

            @Override
            public String tokenExchange() {
                return real.tokenExchange();
            }

            @Override
            public String manageInvoice(String requestId, String token, java.util.List<Submission> submissions) {
                nested.add(self[0].runQueue(userId));
                nested.add(other.runQueue(userId));
                return real.manageInvoice(requestId, token, submissions);
            }

            @Override
            public java.util.List<NavResponses.ProcessingResult> queryTransactionStatus(String transactionId) {
                return real.queryTransactionStatus(transactionId);
            }
        });

        var run = self[0].runQueue(userId);

        assertEquals(1, run.submitted());
        assertEquals(1, nav.submittedInvoices.size(), "The same invoice went to NAV more than once");
        assertEquals(0, nested.get(0).submitted(), "A second click must find the first run still going");
        assertEquals(0, nested.get(1).submitted(), "A second machine must find the report already taken");
        assertEquals(NavReportState.SUBMITTED, reportFor(invoice.id()).state());
    }

    @Test
    void aSecondClickWhileNavIsAnsweringDoesNotRecordTheOutcomeTwice() {
        enableReporting(true);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        reporting.runQueue(userId);
        long reportId = reportFor(invoice.id()).id();
        NavReportingService[] self = new NavReportingService[1];
        self[0] = serviceWith(settings -> new NavClient() {
            @Override
            public boolean queryInvoiceCheck(String invoiceNumber) {
                return false;
            }

            private final NavClient real = realClient(settings);

            @Override
            public String tokenExchange() {
                return real.tokenExchange();
            }

            @Override
            public String manageInvoice(String requestId, String token, java.util.List<Submission> submissions) {
                return real.manageInvoice(requestId, token, submissions);
            }

            @Override
            public java.util.List<NavResponses.ProcessingResult> queryTransactionStatus(String transactionId) {
                // The second click lands while the first run is still asking NAV how the invoice fared.
                self[0].runQueue(userId);
                return real.queryTransactionStatus(transactionId);
            }
        });

        self[0].runQueue(userId);

        assertEquals(NavReportState.DONE, reportFor(invoice.id()).state());
        assertEquals(1, ctx.getNavReportDao().findEvents(reportId).stream()
                        .filter(event -> event.toState() == NavReportState.DONE).count(),
                "One answer from NAV, recorded once");
    }

    @Test
    void anAnswerArrivingAfterTheReportWasChangedDoesNotOverwriteIt() throws SQLException {
        enableReporting(true);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        long reportId = reportFor(invoice.id()).id();
        NavReportingService service = serviceWith(settings -> new NavClient() {
            @Override
            public boolean queryInvoiceCheck(String invoiceNumber) {
                return false;
            }

            private final NavClient real = realClient(settings);

            @Override
            public String tokenExchange() {
                return real.tokenExchange();
            }

            @Override
            public String manageInvoice(String requestId, String token, java.util.List<Submission> submissions) {
                // Somebody gives up on the report while NAV is still answering.
                ctx.getDatabaseManager().runInTransaction(conn ->
                        ctx.getNavReportDao().markOutcome(conn, reportId, NavReportState.ABORTED, null,
                                "Withdrawn by hand", BusinessClock.now()));
                return real.manageInvoice(requestId, token, submissions);
            }

            @Override
            public java.util.List<NavResponses.ProcessingResult> queryTransactionStatus(String transactionId) {
                return real.queryTransactionStatus(transactionId);
            }
        });

        service.runQueue(userId);

        NavReport report = reportFor(invoice.id());
        assertEquals(NavReportState.ABORTED, report.state(), "The person's decision was overwritten");
        assertNull(report.transactionId());
        assertTrue(ctx.getNavReportDao().findEvents(reportId).stream()
                        .anyMatch(event -> String.valueOf(event.detail()).contains("TX0001")),
                "NAV's transaction id must still be kept somewhere a person can find it");
    }

    @Test
    void aForeignBuyerIsReportedAsForeignWithItsWholeVatNumber() {
        enableReporting(true);
        ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, null,
                "Wien Textil GmbH", "ATU12345678", "1010 Wien", "buyer@test.at",
                "Sorted clothing", new BigDecimal("500"), "kg", new BigDecimal("400"),
                new BigDecimal("27"), "HU-27", "HUF", BusinessClock.today(),
                BusinessClock.today().plusDays(14), InvoiceStatus.ISSUED, userId);

        assertEquals(1, reporting.runQueue(userId).submitted());
        String xml = nav.submittedInvoices.get(0);
        String customer = xml.substring(xml.indexOf("<customerInfo>"), xml.indexOf("</customerInfo>"));
        assertTrue(customer.contains("<customerVatStatus>OTHER</customerVatStatus>"), customer);
        assertTrue(customer.contains("<communityVatNumber>ATU12345678</communityVatNumber>"),
                "The Austrian number goes out whole, prefix included: " + customer);
        assertFalse(customer.contains("taxpayerId"), "An Austrian buyer is not a Hungarian taxpayer: " + customer);
        assertFalse(customer.contains("<base:countryCode>HU</base:countryCode>"),
                "A Vienna buyer is not in Hungary: " + customer);
    }

    @Test
    void theBuyerIsClassifiedByWhatItsNumberSays() {
        assertEquals(ReportableInvoice.CustomerVatStatus.DOMESTIC, NavReportingService.classify("12345678-2-42"));
        assertEquals(ReportableInvoice.CustomerVatStatus.DOMESTIC, NavReportingService.classify("12345678242"));
        assertEquals(ReportableInvoice.CustomerVatStatus.DOMESTIC, NavReportingService.classify("12345678"));
        assertEquals(ReportableInvoice.CustomerVatStatus.DOMESTIC, NavReportingService.classify("HU12345678"));
        assertEquals(ReportableInvoice.CustomerVatStatus.OTHER, NavReportingService.classify("ATU12345678"));
        assertEquals(ReportableInvoice.CustomerVatStatus.OTHER, NavReportingService.classify("DE123456789"));
        assertEquals(ReportableInvoice.CustomerVatStatus.OTHER, NavReportingService.classify("EL123456789"));
        assertEquals(ReportableInvoice.CustomerVatStatus.PRIVATE_PERSON, NavReportingService.classify(" "));
    }

    @Test
    void aCreditNoteOnADraftIsNotSentToNavBecauseNavNeverSawTheDraft() {
        var draft = outgoingInvoice(InvoiceStatus.DRAFT);
        var creditNote = ctx.getInvoiceService().issueCreditNote(draft.id(), userId);

        assertTrue(ctx.getNavReportDao().findLatestForInvoice(creditNote.id()).isEmpty(),
                "A cancellation of something NAV never received would only be rejected");
    }

    @Test
    void anInvoiceRecordedAsAlreadyCancelledIsNotReportedAsANewOne() {
        var cancelled = outgoingInvoice(InvoiceStatus.CANCELLED);

        assertTrue(ctx.getNavReportDao().findLatestForInvoice(cancelled.id()).isEmpty());
    }

    @Test
    void aManualRetryResetsTheAttemptBudgetForFutureTransientErrors() {
        enableReporting(true);
        nav.failWithStatus = 503;
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);

        // Exhaust all automatic retry attempts so the report lands in ERROR.
        for (int attempt = 0; attempt < 6; attempt++) {
            reporting.runQueue(userId);
            BusinessClock.useForTesting(java.time.Clock.offset(BusinessClock.clock(), java.time.Duration.ofHours(2)));
        }
        NavReport exhausted = reportFor(invoice.id());
        assertEquals(NavReportState.ERROR, exhausted.state());
        assertTrue(exhausted.attemptCount() >= 5);

        // Manual retry resets the attempt counter so the next transient outage defers instead of failing immediately.
        reporting.retry(exhausted.id(), userId);
        NavReport reset = reportFor(invoice.id());
        assertEquals(NavReportState.PENDING, reset.state());
        assertEquals(0, reset.attemptCount(), "Manual retry must reset the attempt count");

        var nextRun = reporting.runQueue(userId);
        assertEquals(1, nextRun.deferred(), "First transient outage after manual retry must defer, not fail");
        assertEquals(0, nextRun.failed());
        assertEquals(NavReportState.PENDING, reportFor(invoice.id()).state());
        assertEquals(1, reportFor(invoice.id()).attemptCount());
    }

    @Test
    void pollIgnoresResultsThatDoNotMatchTheReportsInvoiceIndex() {
        enableReporting(true);
        var invoice = outgoingInvoice(InvoiceStatus.ISSUED);
        assertEquals(1, reporting.runQueue(userId).submitted());
        NavReport submitted = reportFor(invoice.id());
        assertEquals(NavReportState.SUBMITTED, submitted.state());
        assertEquals(1, submitted.invoiceIndex());

        // NAV returns a processing result for a different index (2): must NOT be applied to index 1.
        NavReportingService unmatchedService = serviceWith(settings -> new NavClient() {
            @Override
            public boolean queryInvoiceCheck(String invoiceNumber) {
                return false;
            }

            private final NavClient real = realClient(settings);

            @Override
            public String tokenExchange() {
                return real.tokenExchange();
            }

            @Override
            public String manageInvoice(String requestId, String token, java.util.List<Submission> submissions) {
                return real.manageInvoice(requestId, token, submissions);
            }

            @Override
            public java.util.List<NavResponses.ProcessingResult> queryTransactionStatus(String transactionId) {
                return java.util.List.of(new NavResponses.ProcessingResult(2, "DONE", java.util.List.of()));
            }
        });

        var unmatchedRun = unmatchedService.runQueue(userId);
        assertEquals(0, unmatchedRun.confirmed(), "An unmatched index result must not confirm this report");
        assertEquals(NavReportState.SUBMITTED, reportFor(invoice.id()).state());

        // Once index 1 appears alongside index 2 (with ERROR on index 2), only index 1's DONE is applied.
        NavReportingService matchedService = serviceWith(settings -> new NavClient() {
            private final NavClient real = realClient(settings);

            @Override
            public String tokenExchange() {
                return real.tokenExchange();
            }

            @Override
            public String manageInvoice(String requestId, String token, java.util.List<Submission> submissions) {
                return real.manageInvoice(requestId, token, submissions);
            }

            @Override
            public boolean queryInvoiceCheck(String invoiceNumber) {
                return real.queryInvoiceCheck(invoiceNumber);
            }

            @Override
            public java.util.List<NavResponses.ProcessingResult> queryTransactionStatus(String transactionId) {
                return java.util.List.of(
                        new NavResponses.ProcessingResult(2, "DONE",
                                java.util.List.of(new NavResponses.Message("OTHER_ERR", "ERROR", "Wrong invoice"))),
                        new NavResponses.ProcessingResult(1, "DONE", java.util.List.of()));
            }
        });

        var matchedRun = matchedService.runQueue(userId);
        assertEquals(1, matchedRun.confirmed());
        assertEquals(NavReportState.DONE, reportFor(invoice.id()).state());
    }

    private NavReportingService serviceWith(java.util.function.Function<NavSettings, NavClient> factory) {
        return new NavReportingService(ctx.getDatabaseManager(), ctx.getNavReportDao(),
                ctx.getInvoiceDao(), ctx.getSettingsDao(), ctx.getNavCredentialStore(),
                ctx.getNotificationService(), ctx.getSession(), actor -> actor == userId, factory);
    }

    private NavClient realClient(NavSettings settings) {
        return new NavHttpClient(nav.baseUrl(), settings, ctx.getNavCredentialStore().load());
    }

    // ------------------------------------------------------------------ helpers

    private hu.due.rewear.model.Invoice outgoingInvoice(InvoiceStatus status) {
        return ctx.getInvoiceService().createManualInvoice(
                InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES, null, null,
                "Pontos Kft.", "11111111-2-07", "2400 Dunaújváros", "buyer@test.hu",
                "Sorted clothing", new BigDecimal("250"), "kg", new BigDecimal("400"),
                new BigDecimal("27"), "HU-27", "HUF", BusinessClock.today(),
                BusinessClock.today().plusDays(14), status, userId);
    }

    private long lastInvoiceId() {
        return ctx.getNavReportDao().findAll().get(0).invoiceId();
    }

    private NavReport reportFor(long invoiceId) {
        return ctx.getNavReportDao().findLatestForInvoice(invoiceId).orElseThrow();
    }

    private void enableReporting(boolean on) {
        Map<Field, String> values = new EnumMap<>(Field.class);
        values.put(Field.ENABLED, Boolean.toString(on));
        values.put(Field.ENVIRONMENT, "TEST");
        values.put(Field.TAX_NUMBER, "27891042");
        values.put(Field.VAT_CODE, "2");
        values.put(Field.COUNTY_CODE, "07");
        values.put(Field.LOGIN, "techuser1");
        values.put(Field.SOFTWARE_ID, "HU27891042REWEAR01");
        values.put(Field.SOFTWARE_NAME, "ReWear WMS");
        values.put(Field.SOFTWARE_VERSION, "1.0");
        values.put(Field.DEVELOPER, "ReWear Logistics Kft.");
        values.put(Field.DEVELOPER_CONTACT, "billing@rewear-wms.hu");
        ctx.getSettingsDao().saveNavSettings(new NavSettings(values));
        ctx.getNavCredentialStore().save(new NavCredentials("Technical-Pass-2026", SIGN_KEY, EXCHANGE_KEY));
    }
}
