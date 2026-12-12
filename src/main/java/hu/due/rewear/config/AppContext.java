package hu.due.rewear.config;

import hu.due.rewear.dao.ChatDao;
import hu.due.rewear.dao.BankLedgerDao;
import hu.due.rewear.dao.CustomerDao;
import hu.due.rewear.dao.DaoException;
import hu.due.rewear.dao.DictionaryDao;
import hu.due.rewear.dao.EmailDao;
import hu.due.rewear.dao.FinanceConfigDao;
import hu.due.rewear.dao.InventoryPackageDao;
import hu.due.rewear.dao.NavReportDao;
import hu.due.rewear.dao.DowntimeDao;
import hu.due.rewear.dao.ShiftHandoverDao;
import hu.due.rewear.dao.GradeYieldDao;
import hu.due.rewear.dao.PurchaseLotDao;
import hu.due.rewear.service.DowntimeService;
import hu.due.rewear.service.ShiftHandoverService;
import hu.due.rewear.service.GradeYieldService;
import hu.due.rewear.service.PurchaseLotService;
import hu.due.rewear.nav.NavCredentialStore;
import hu.due.rewear.service.NavReportingService;
import hu.due.rewear.dao.InvoiceDao;
import hu.due.rewear.dao.NotificationDao;
import hu.due.rewear.dao.OrderDao;
import hu.due.rewear.dao.OrderItemDao;
import hu.due.rewear.dao.RoleDao;
import hu.due.rewear.dao.RoleModulePermissionDao;
import hu.due.rewear.dao.SettingsDao;
import hu.due.rewear.dao.SmartFolderDao;
import hu.due.rewear.dao.StockMovementDao;
import hu.due.rewear.dao.TodoDao;
import hu.due.rewear.dao.ChangeLogDao;
import hu.due.rewear.dao.SyncConflictDao;
import hu.due.rewear.dao.WorkListDao;
import hu.due.rewear.dao.UserDao;
import hu.due.rewear.dao.VatCheckDao;
import hu.due.rewear.dao.CollectionDao;
import hu.due.rewear.dao.WarehouseLocationDao;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.AppModule;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.User;
import hu.due.rewear.service.AuthService;
import hu.due.rewear.service.BackupService;
import hu.due.rewear.service.ChatService;
import hu.due.rewear.service.CsvExportService;
import hu.due.rewear.service.DeliveryNotePdfExporter;
import hu.due.rewear.service.EmailService;
import hu.due.rewear.service.MailAttachmentVault;
import hu.due.rewear.service.FinancialReportPdfExporter;
import hu.due.rewear.service.InventoryService;
import hu.due.rewear.service.InvoicePdfExporter;
import hu.due.rewear.service.InvoiceArchiveService;
import hu.due.rewear.service.A60Service;
import hu.due.rewear.service.CollectionService;
import hu.due.rewear.service.ExchangeRates;
import hu.due.rewear.service.VatCheckService;
import hu.due.rewear.service.ViesRegistry;
import hu.due.rewear.service.InvoiceService;
import hu.due.rewear.service.LabelPdfExporter;
import hu.due.rewear.service.NotificationService;
import hu.due.rewear.service.OnboardingService;
import hu.due.rewear.service.PickListPdfExporter;
import hu.due.rewear.service.RunSheetPdfExporter;
import hu.due.rewear.service.PickListService;
import hu.due.rewear.service.RotaService;
import hu.due.rewear.service.StocktakeService;
import hu.due.rewear.service.OrderService;
import hu.due.rewear.service.PayrollService;
import hu.due.rewear.service.PartnerStatementService;
import hu.due.rewear.service.ProductCodeService;
import hu.due.rewear.service.QrCodeService;
import hu.due.rewear.service.ReceiptVaultService;
import hu.due.rewear.service.RoleModuleService;
import hu.due.rewear.service.ScannerService;
import hu.due.rewear.service.SessionContext;
import hu.due.rewear.service.SortingService;
import hu.due.rewear.service.TicketLabelPainter;
import hu.due.rewear.service.SyncService;
import hu.due.rewear.service.TodoService;
import hu.due.rewear.service.LocalPutawayExchange;
import hu.due.rewear.service.PutawayTransfer;
import hu.due.rewear.service.TransportService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.DateTimeException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Central dependency container wiring database, DAOs, services, i18n, and user preferences.
 */
public final class AppContext {

    public enum StartupStep { STORAGE, DATABASE, INITIAL_DATA, SERVICES }

    private static final Logger LOG = LoggerFactory.getLogger(AppContext.class);

    private final DatabaseManager databaseManager;
    private final TimestampUpgradeReport timestampUpgrade;
    private final AppPreferences preferences;
    private final I18nManager i18n;
    private final SessionContext session;
    private final ProductCodeService productCodeService;

    private final RoleDao roleDao;
    private final UserDao userDao;
    private final DictionaryDao dictionaryDao;
    private final WarehouseLocationDao locationDao;
    private final InventoryPackageDao packageDao;
    private final NavReportDao navReportDao;
    private final PurchaseLotDao purchaseLotDao;
    private final GradeYieldDao gradeYieldDao;
    private final GradeYieldService gradeYieldService;
    private final DowntimeDao downtimeDao;
    private final DowntimeService downtimeService;
    private final ShiftHandoverDao handoverDao;
    private final ShiftHandoverService handoverService;
    private final PurchaseLotService purchaseLotService;
    private final NavReportingService navReportingService;
    private final VatCheckService vatCheckService;
    private final A60Service a60Service;
    private final CollectionService collectionService;
    private final NavCredentialStore navCredentialStore;
    private final StockMovementDao movementDao;
    private final CustomerDao customerDao;
    private final OrderDao orderDao;
    private final OrderItemDao orderItemDao;
    private final InvoiceDao invoiceDao;
    private final SettingsDao settingsDao;
    private final SmartFolderDao smartFolderDao;
    private final FinanceConfigDao financeConfigDao;
    private final BankLedgerDao bankLedgerDao;
    private final EmailDao emailDao;
    private final ChatDao chatDao;
    private final NotificationDao notificationDao;
    private final TodoDao todoDao;
    private final WorkListDao workListDao;
    private final ChangeLogDao changeLogDao;
    private final SyncConflictDao syncConflictDao;
    private final SyncService syncService;
    private final RoleModulePermissionDao roleModulePermissionDao;

    private final AuthService authService;
    private final QrCodeService qrCodeService;
    private final InventoryService inventoryService;
    private final OrderService orderService;
    private final InvoiceService invoiceService;
    private final ScannerService scannerService;
    private final TicketLabelPainter ticketLabelPainter;
    private final LabelPdfExporter labelPdfExporter;
    private final CsvExportService csvExportService;
    private final DeliveryNotePdfExporter deliveryNotePdfExporter;
    private final InvoicePdfExporter invoicePdfExporter;
    private final InvoiceArchiveService invoiceArchiveService;
    private final FinancialReportPdfExporter financialReportPdfExporter;
    private final PartnerStatementService partnerStatementService;
    private final ReceiptVaultService receiptVaultService;
    private final EmailService emailService;
    private final MailAttachmentVault mailAttachmentVault;
    private final ChatService chatService;
    private final TransportService transportService;
    private final LocalPutawayExchange localPutawayExchange;
    private final PutawayTransfer putawayTransfer;
    private final NotificationService notificationService;
    private final TodoService todoService;
    private final SortingService sortingService;
    private final PayrollService payrollService;
    private final RoleModuleService roleModuleService;
    private final BackupService backupService;
    private final OnboardingService onboardingService;
    private final PickListService pickListService;
    private final RotaService rotaService;
    private final StocktakeService stocktakeService;
    private final PickListPdfExporter pickListPdfExporter;
    private final RunSheetPdfExporter runSheetPdfExporter;

    public AppContext() {
        this(new DatabaseManager(), new AppPreferences(), I18nManager.getInstance());
    }

    /** What a database with no users yet becomes when the application opens it. */
    public enum InitialData {
        /** Wait for the owner to choose between the demo workspace and their own company (the application). */
        AWAIT_SETUP,
        /** Load the demo workspace straight away, as tests and scripts expect. */
        DEMO_IF_EMPTY
    }

    /** Opens the database and loads the demo workspace into an empty one; the application uses {@link InitialData#AWAIT_SETUP}. */
    public AppContext(DatabaseManager databaseManager, AppPreferences preferences, I18nManager i18n) {
        this(databaseManager, preferences, i18n, step -> { }, InitialData.DEMO_IF_EMPTY);
    }

    public AppContext(DatabaseManager databaseManager, AppPreferences preferences, I18nManager i18n,
                      Consumer<StartupStep> progress) {
        this(databaseManager, preferences, i18n, progress, InitialData.DEMO_IF_EMPTY);
    }

    public AppContext(DatabaseManager databaseManager, AppPreferences preferences, I18nManager i18n,
                      Consumer<StartupStep> progress, InitialData initialData) {
        this.databaseManager = databaseManager;
        this.preferences = preferences;
        this.i18n = i18n;
        this.session = new SessionContext();
        this.productCodeService = new ProductCodeService();

        progress.accept(StartupStep.STORAGE);
        Path dataDir = databaseManager.getDatabasePath().getParent();
        Path receiptsDir = dataDir.resolve("receipts");
        Path invoicesDir = dataDir.resolve("invoices");
        Path mailAttachmentsDir = dataDir.resolve("mail-attachments");
        try {
            Files.createDirectories(receiptsDir);
            Files.createDirectories(invoicesDir);
            Files.createDirectories(mailAttachmentsDir);
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not prepare invoice, receipt and mail attachment storage in " + dataDir, ex);
        }

        progress.accept(StartupStep.DATABASE);
        this.timestampUpgrade = new SchemaInitializer(databaseManager).initialize();
        progress.accept(StartupStep.INITIAL_DATA);
        this.onboardingService = new OnboardingService(databaseManager);
        if (onboardingService.needsSetup()) {
            // A brand-new database stays empty until the owner chooses; only tests ask for the demo up front.
            if (initialData == InitialData.DEMO_IF_EMPTY) {
                onboardingService.startDemoWorkspace();
            }
        } else {
            // Existing data is never topped up with sample records: a company with no invoices yet must
            // not wake up one day with demo invoices, mail and chat rooms.
            onboardingService.recordModeOfExistingDatabase();
            // Only a demo workspace is kept current with the demo's accounts. The seeder's own gate is a
            // published password on one account, which a real company can have too.
            if (onboardingService.isDemoWorkspace()) {
                runDateSensitiveStartupStep(new DemoDataSeeder(databaseManager)::upgradeDemoWorkspace);
            }
        }

        progress.accept(StartupStep.SERVICES);
        this.roleDao = new RoleDao(databaseManager);
        this.userDao = new UserDao(databaseManager);
        this.dictionaryDao = new DictionaryDao(databaseManager);
        this.locationDao = new WarehouseLocationDao(databaseManager);
        this.packageDao = new InventoryPackageDao(databaseManager);
        this.movementDao = new StockMovementDao(databaseManager);
        this.customerDao = new CustomerDao(databaseManager);
        this.orderDao = new OrderDao(databaseManager);
        this.orderItemDao = new OrderItemDao(databaseManager);
        this.invoiceDao = new InvoiceDao(databaseManager);
        this.settingsDao = new SettingsDao(databaseManager);
        try {
            settingsDao.migrateLegacyMailPasswords();
        } catch (DaoException ex) {
            LOG.warn("Mail password migration deferred. Check owner-only workspace file access and restart.");
        }
        this.smartFolderDao = new SmartFolderDao(databaseManager);
        this.financeConfigDao = new FinanceConfigDao(databaseManager);
        this.bankLedgerDao = new BankLedgerDao(databaseManager);
        this.emailDao = new EmailDao(databaseManager);
        this.chatDao = new ChatDao(databaseManager);
        this.notificationDao = new NotificationDao(databaseManager);
        this.todoDao = new TodoDao(databaseManager);
        this.roleModulePermissionDao = new RoleModulePermissionDao(databaseManager);
        this.roleModuleService = new RoleModuleService(roleModulePermissionDao, session);
        this.session.setRoleModuleService(roleModuleService);

        this.authService = new AuthService(userDao, session, roleDao);
        this.qrCodeService = new QrCodeService();
        this.inventoryService = new InventoryService(databaseManager, packageDao, movementDao, productCodeService);
        this.orderService = new OrderService(databaseManager, orderDao, orderItemDao, packageDao, movementDao, invoiceDao);
        this.inventoryService.setSession(session);
        this.orderService.setSession(session);
        this.scannerService = new ScannerService(productCodeService, qrCodeService, packageDao, movementDao);
        this.ticketLabelPainter = new TicketLabelPainter(qrCodeService, i18n);
        this.labelPdfExporter = new LabelPdfExporter(ticketLabelPainter);
        this.csvExportService = new CsvExportService(i18n);
        this.deliveryNotePdfExporter = new DeliveryNotePdfExporter(i18n, qrCodeService);
        this.invoicePdfExporter = new InvoicePdfExporter(i18n, qrCodeService, settingsDao::getCompanyProfile, invoiceDao::supplyDate);
        this.invoiceArchiveService = new InvoiceArchiveService(invoicesDir, invoicePdfExporter);
        InvoiceService.Access invoiceAccess = userId -> userDao.findById(userId)
                .filter(User::active)
                .filter(user -> !user.roleCode().isReadOnly())
                .map(user -> roleModuleService.isModuleEnabled(user.roleCode(), AppModule.INVOICES))
                .orElse(false);
        ExchangeRates exchangeRates = new ExchangeRates(ExchangeRates.Source.configured(), settingsDao);
        this.invoiceService = new InvoiceService(databaseManager, invoiceDao, orderDao, orderItemDao,
                customerDao, financeConfigDao, invoiceArchiveService, session, invoiceAccess,
                exchangeRates);
        this.orderService.setExchangeRates(exchangeRates);
        this.financialReportPdfExporter = new FinancialReportPdfExporter(i18n, settingsDao::getCompanyProfile);
        this.partnerStatementService = new PartnerStatementService(i18n, settingsDao::getCompanyProfile);
        this.receiptVaultService = new ReceiptVaultService(receiptsDir, invoiceDao, session, invoiceAccess);
        this.mailAttachmentVault = new MailAttachmentVault(mailAttachmentsDir);
        this.emailService = new EmailService(databaseManager, emailDao, settingsDao, userDao, session,
                mailAttachmentVault);
        this.chatService = new ChatService(databaseManager, chatDao, userDao);
        this.transportService = new TransportService(databaseManager, packageDao, locationDao, inventoryService);
        this.localPutawayExchange = new LocalPutawayExchange(
                databaseManager, session, packageDao, locationDao, movementDao, transportService);
        this.putawayTransfer = new PutawayTransfer(databaseManager, localPutawayExchange);
        this.notificationService = new NotificationService(databaseManager, notificationDao, userDao);
        this.sortingService = new SortingService(databaseManager, session, dictionaryDao, locationDao, inventoryService, packageDao, notificationService, i18n);
        this.payrollService = new PayrollService(databaseManager, session);
        this.payrollService.initializeDepartments();
        this.pickListService = new PickListService(transportService, locationDao);
        this.rotaService = new RotaService(databaseManager, session, userDao);
        this.stocktakeService = new StocktakeService(databaseManager, session, packageDao, movementDao);
        this.pickListPdfExporter = new PickListPdfExporter(i18n);
        this.runSheetPdfExporter = new RunSheetPdfExporter(i18n);
        this.inventoryService.setNotificationService(notificationService);
        this.orderService.setNotificationService(notificationService);
        this.transportService.setNotificationService(notificationService);
        this.backupService = new BackupService(databaseManager, session);
        // The credentials sit beside the database rather than inside it, so a backup bundle or a copy of the
        // database never carries the keys that can file tax returns for the company.
        this.navCredentialStore = new NavCredentialStore(dataDir.resolve("nav-credentials.properties"));
        this.navReportDao = new NavReportDao(databaseManager);
        VatCheckDao vatCheckDao = new VatCheckDao(databaseManager);
        this.vatCheckService = new VatCheckService(vatCheckDao, customerDao, settingsDao, session,
                new ViesRegistry());
        this.a60Service = new A60Service(databaseManager, invoiceDao, vatCheckDao);
        this.collectionService = new CollectionService(databaseManager, new CollectionDao(), userDao, session);
        this.navReportingService = new NavReportingService(databaseManager, navReportDao, invoiceDao,
                settingsDao, navCredentialStore, notificationService, session,
                userId -> userDao.findById(userId)
                        .filter(User::active)
                        .filter(user -> user.roleCode() == RoleCode.ADMIN || user.roleCode() == RoleCode.SUPER_ADMIN)
                        .map(user -> roleModuleService.isModuleEnabled(user.roleCode(), AppModule.ADMIN))
                        .orElse(false));
        this.invoiceService.setReportingHook(navReportingService);
        this.purchaseLotDao = new PurchaseLotDao(databaseManager);
        this.purchaseLotService = new PurchaseLotService(databaseManager, session, purchaseLotDao);
        this.sortingService.setPurchaseLots(purchaseLotDao);
        this.gradeYieldDao = new GradeYieldDao(databaseManager);
        this.gradeYieldService = new GradeYieldService(databaseManager, session, gradeYieldDao,
                dictionaryDao, purchaseLotDao, settingsDao);
        this.downtimeDao = new DowntimeDao(databaseManager);
        this.downtimeService = new DowntimeService(databaseManager, session, downtimeDao);
        this.handoverDao = new ShiftHandoverDao(databaseManager);
        this.handoverService = new ShiftHandoverService(databaseManager, session, handoverDao, userDao,
                notificationService, roleModuleService);
        this.workListDao = new WorkListDao(databaseManager);
        this.changeLogDao = new ChangeLogDao(databaseManager);
        this.syncConflictDao = new SyncConflictDao(databaseManager);
        this.syncService = new SyncService(databaseManager, session, changeLogDao, syncConflictDao);
        // Every change the log records says who was at the keyboard, which means the database
        // has to be told when that changes.
        session.setSignedInListener(userId -> ChangeLog.setActor(databaseManager, userId));
        // The work list is built last because it reads from most of the floor: the stoppage log, the
        // handover record and the yield baseline all have to exist before a role can be told about them.
        this.todoService = new TodoService(session, todoDao, transportService, packageDao, locationDao, orderDao,
                invoiceDao, workListDao, downtimeDao, handoverDao, gradeYieldDao, databaseManager, new CollectionDao());

        runDateSensitiveStartupStep(invoiceService::syncOverdueStatuses);
        // An issue left open for two days goes up a tier on its own, so that the person who raised it does
        // not have to keep pushing it. Nobody is logged in yet, which is the point: it is the record's doing.
        runDateSensitiveStartupStep(handoverService::escalateStaleIssues);
        initLocalizationFromPreferences();
    }

    private void runDateSensitiveStartupStep(Runnable task) {
        try {
            task.run();
        } catch (DateTimeException ex) {
            if (!timestampUpgrade.needsReview()) {
                throw ex;
            }
            LOG.warn("Deferred a startup operation that reads a timestamp requiring review.");
        }
    }

    public TimestampUpgradeReport getTimestampUpgrade() {
        return timestampUpgrade;
    }

    private void initLocalizationFromPreferences() {
        String extPath = preferences.getExternalTranslationsPath();
        if (extPath != null && !extPath.isBlank()) {
            try {
                i18n.loadFromFile(Path.of(extPath));
            } catch (IOException | InvalidPathException e) {
                LOG.warn("Failed to load external translations CSV {}: {}", extPath, e.getMessage());
            }
        }
        String savedLang = preferences.getLanguage();
        if (i18n.getAvailableLanguages().contains(savedLang)) {
            i18n.setLanguage(savedLang);
        }
    }

    public DatabaseManager getDatabaseManager() {
        return databaseManager;
    }

    public AppPreferences getPreferences() {
        return preferences;
    }

    public I18nManager getI18n() {
        return i18n;
    }

    public SessionContext getSession() {
        return session;
    }

    public ProductCodeService getProductCodeService() {
        return productCodeService;
    }

    public RoleDao getRoleDao() {
        return roleDao;
    }

    public UserDao getUserDao() {
        return userDao;
    }

    public DictionaryDao getDictionaryDao() {
        return dictionaryDao;
    }

    public WarehouseLocationDao getLocationDao() {
        return locationDao;
    }

    public GradeYieldService getGradeYieldService() {
        return gradeYieldService;
    }

    public ShiftHandoverService getShiftHandoverService() {
        return handoverService;
    }

    public ShiftHandoverDao getShiftHandoverDao() {
        return handoverDao;
    }

    public DowntimeService getDowntimeService() {
        return downtimeService;
    }

    public DowntimeDao getDowntimeDao() {
        return downtimeDao;
    }

    public PurchaseLotDao getPurchaseLotDao() {
        return purchaseLotDao;
    }

    public PurchaseLotService getPurchaseLotService() {
        return purchaseLotService;
    }

    public NavReportDao getNavReportDao() {
        return navReportDao;
    }

    public VatCheckService getVatCheckService() {
        return vatCheckService;
    }

    public CollectionService getCollectionService() {
        return collectionService;
    }

    public A60Service getA60Service() {
        return a60Service;
    }

    public NavReportingService getNavReportingService() {
        return navReportingService;
    }

    public NavCredentialStore getNavCredentialStore() {
        return navCredentialStore;
    }

    public InventoryPackageDao getPackageDao() {
        return packageDao;
    }

    public StockMovementDao getMovementDao() {
        return movementDao;
    }

    public CustomerDao getCustomerDao() {
        return customerDao;
    }

    public OrderDao getOrderDao() {
        return orderDao;
    }

    public OrderItemDao getOrderItemDao() {
        return orderItemDao;
    }

    public InvoiceDao getInvoiceDao() {
        return invoiceDao;
    }

    public SettingsDao getSettingsDao() {
        return settingsDao;
    }

    public SmartFolderDao getSmartFolderDao() {
        return smartFolderDao;
    }

    public FinanceConfigDao getFinanceConfigDao() {
        return financeConfigDao;
    }

    public BankLedgerDao getBankLedgerDao() {
        return bankLedgerDao;
    }

    public AuthService getAuthService() {
        return authService;
    }

    public QrCodeService getQrCodeService() {
        return qrCodeService;
    }

    public InventoryService getInventoryService() {
        return inventoryService;
    }

    public OrderService getOrderService() {
        return orderService;
    }

    public InvoiceService getInvoiceService() {
        return invoiceService;
    }

    public ScannerService getScannerService() {
        return scannerService;
    }

    public TicketLabelPainter getTicketLabelPainter() {
        return ticketLabelPainter;
    }

    public LabelPdfExporter getLabelPdfExporter() {
        return labelPdfExporter;
    }

    public CsvExportService getCsvExportService() {
        return csvExportService;
    }

    public DeliveryNotePdfExporter getDeliveryNotePdfExporter() {
        return deliveryNotePdfExporter;
    }

    public InvoicePdfExporter getInvoicePdfExporter() {
        return invoicePdfExporter;
    }

    public FinancialReportPdfExporter getFinancialReportPdfExporter() {
        return financialReportPdfExporter;
    }

    public PartnerStatementService getPartnerStatementService() {
        return partnerStatementService;
    }

    public ReceiptVaultService getReceiptVaultService() {
        return receiptVaultService;
    }

    public InvoiceArchiveService getInvoiceArchiveService() {
        return invoiceArchiveService;
    }

    public EmailDao getEmailDao() {
        return emailDao;
    }

    public ChatDao getChatDao() {
        return chatDao;
    }

    public MailAttachmentVault getMailAttachmentVault() {
        return mailAttachmentVault;
    }

    public EmailService getEmailService() {
        return emailService;
    }

    public ChatService getChatService() {
        return chatService;
    }

    public PutawayTransfer getPutawayTransfer() {
        return putawayTransfer;
    }

    public LocalPutawayExchange getLocalPutawayExchange() {
        return localPutawayExchange;
    }

    public TransportService getTransportService() {
        return transportService;
    }

    public PayrollService getPayrollService() { return payrollService; }

    public SortingService getSortingService() { return sortingService; }

    public NotificationService getNotificationService() {
        return notificationService;
    }

    public SyncService getSyncService() {
        return syncService;
    }

    public SyncConflictDao getSyncConflictDao() {
        return syncConflictDao;
    }

    public ChangeLogDao getChangeLogDao() {
        return changeLogDao;
    }

    public WorkListDao getWorkListDao() {
        return workListDao;
    }

    public TodoService getTodoService() {
        return todoService;
    }

    public RoleModuleService getRoleModuleService() {
        return roleModuleService;
    }

    public BackupService getBackupService() {
        return backupService;
    }

    public PickListPdfExporter getPickListPdfExporter() {
        return pickListPdfExporter;
    }

    public RunSheetPdfExporter getRunSheetPdfExporter() {
        return runSheetPdfExporter;
    }

    public StocktakeService getStocktakeService() {
        return stocktakeService;
    }

    public RotaService getRotaService() {
        return rotaService;
    }

    public PickListService getPickListService() {
        return pickListService;
    }

    public OnboardingService getOnboardingService() {
        return onboardingService;
    }
}
