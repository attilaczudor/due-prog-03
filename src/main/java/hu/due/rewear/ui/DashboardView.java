package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.ThemeManager;
import hu.due.rewear.dao.DowntimeDao;
import hu.due.rewear.dao.GradeYieldDao;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.CategoryWeightStat;
import hu.due.rewear.model.CurrencyDef;
import hu.due.rewear.model.HandoverIssue;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.StockMovement;
import hu.due.rewear.model.StockValuation;
import hu.due.rewear.service.DowntimeService;
import hu.due.rewear.service.GradeYieldService;
import hu.due.rewear.util.BusinessClock;
import hu.due.rewear.util.FormatUtil;
import org.knowm.xchart.CategoryChart;
import org.knowm.xchart.CategoryChartBuilder;
import org.knowm.xchart.PieChart;
import org.knowm.xchart.PieChartBuilder;
import org.knowm.xchart.XChartPanel;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.Window;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Brutalist Monochrome Warehouse Dashboard featuring live KPI cards,
 * XChart stock analytics (by Quality Grade and by Garment Type), and Recent Stock Movements.
 */
public final class DashboardView extends JPanel implements NavigableView {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final AppContext ctx;

    private final JPanel kpiCard1 = new JPanel();
    private final JPanel kpiCard2 = new JPanel();
    private final JPanel kpiCard3 = new JPanel();
    private final JPanel kpiCard4 = new JPanel();

    private final JLabel kpiTitle1 = new JLabel();
    private final JLabel kpiTitle2 = new JLabel();
    private final JLabel kpiTitle3 = new JLabel();
    private final JLabel kpiTitle4 = new JLabel();

    private final JLabel kpiValue1 = new JLabel("0");
    private final JLabel kpiValue2 = new JLabel("0 kg");
    private final JLabel kpiValue3 = new JLabel("0");
    private final JLabel kpiValue4 = new JLabel("0");

    private final JLabel kpiSub2 = new JLabel(" ");
    private final JLabel kpiSub4 = new JLabel(" ");

    // The floor band. Stock and orders say nothing about how the line ran, so the roles that answer for it
    // get a second row: what the line lost, what mix came out of it, and what the last shift left behind.
    private final JPanel floorGrid = new JPanel(new GridLayout(1, 3, 12, 0));
    private final JPanel floorCard1 = new JPanel();
    private final JPanel floorCard2 = new JPanel();
    private final JPanel floorCard3 = new JPanel();
    private final JLabel floorTitle1 = new JLabel();
    private final JLabel floorTitle2 = new JLabel();
    private final JLabel floorTitle3 = new JLabel();
    private final JLabel floorValue1 = new JLabel("0");
    private final JLabel floorValue2 = new JLabel("0");
    private final JLabel floorValue3 = new JLabel("0");
    private final JLabel floorSub1 = new JLabel(" ");
    private final JLabel floorSub2 = new JLabel(" ");
    private final JLabel floorSub3 = new JLabel(" ");

    private final JPanel chartsGrid = new JPanel(new GridLayout(1, 2, 14, 0));
    private final JPanel qualityChartHost = new JPanel(new BorderLayout());
    private final JPanel garmentChartHost = new JPanel(new BorderLayout());

    private final JLabel recentTitleLabel = new JLabel();
    private final DefaultTableModel recentModel = BrutalistStyle.nonEditableTableModel();
    private final JTable recentTable = new JTable(recentModel);
    private List<StockMovement> recentMovements = List.of();
    private List<CategoryWeightStat> lastQualityStats = List.of();
    private List<CategoryWeightStat> lastGarmentStats = List.of();

    private record DashboardSnapshot(
            StockValuation valuation,
            int todayIntake,
            int openOrders,
            int overdueCount,
            boolean runsProduction,
            LocalDate today,
            DowntimeService.Report downtime,
            GradeYieldService.Report gradeYield,
            List<HandoverIssue> openIssues,
            List<CategoryWeightStat> qualityStats,
            List<CategoryWeightStat> garmentStats,
            List<StockMovement> recentMovements
    ) {}

    public DashboardView(AppContext ctx) {
        this.ctx = ctx;

        setLayout(new BorderLayout(0, 14));
        setBorder(BorderFactory.createEmptyBorder(16, 20, 16, 20));

        buildUi();
        applyChromeThemeOnly();
        applyTranslations();
    }

    private void buildUi() {
        // Top KPI Grid
        JPanel kpiGrid = new JPanel(new GridLayout(1, 4, 12, 0));
        configureKpiCard(kpiCard1, kpiTitle1, kpiValue1, null);
        configureKpiCard(kpiCard2, kpiTitle2, kpiValue2, kpiSub2);
        configureKpiCard(kpiCard3, kpiTitle3, kpiValue3, null);
        configureKpiCard(kpiCard4, kpiTitle4, kpiValue4, kpiSub4);
        kpiGrid.add(kpiCard1);
        kpiGrid.add(kpiCard2);
        kpiGrid.add(kpiCard3);
        kpiGrid.add(kpiCard4);

        configureKpiCard(floorCard1, floorTitle1, floorValue1, floorSub1);
        configureKpiCard(floorCard2, floorTitle2, floorValue2, floorSub2);
        configureKpiCard(floorCard3, floorTitle3, floorValue3, floorSub3);
        floorGrid.add(floorCard1);
        floorGrid.add(floorCard2);
        floorGrid.add(floorCard3);
        floorGrid.setVisible(runsProduction());

        JPanel north = new JPanel();
        north.setLayout(new BoxLayout(north, BoxLayout.Y_AXIS));
        north.setOpaque(false);
        north.add(kpiGrid);
        north.add(Box.createVerticalStrut(12));
        north.add(floorGrid);
        add(north, BorderLayout.NORTH);

        // Center: Charts + Recent Movements
        JPanel center = new JPanel(new BorderLayout(0, 14));

        qualityChartHost.setPreferredSize(new Dimension(420, 270));
        garmentChartHost.setPreferredSize(new Dimension(480, 270));
        chartsGrid.add(qualityChartHost);
        chartsGrid.add(garmentChartHost);
        center.add(chartsGrid, BorderLayout.NORTH);

        JPanel recentPanel = new JPanel(new BorderLayout(0, 6));
        JPanel recentHeader = new JPanel(new BorderLayout());
        recentTitleLabel.setFont(ThemeManager.monoFont(Font.BOLD, 13f));
        recentHeader.add(recentTitleLabel, BorderLayout.WEST);
        recentPanel.add(recentHeader, BorderLayout.NORTH);

        BrutalistStyle.styleTable(recentTable);
        recentTable.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        recentTable.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e) && e.getClickCount() == 1) {
                    int viewRow = recentTable.rowAtPoint(e.getPoint());
                    int row = viewRow < 0 ? -1 : recentTable.convertRowIndexToModel(viewRow);
                    if (row >= 0 && row < recentMovements.size()) {
                        openMovementPackageDetails(recentMovements.get(row));
                    }
                }
            }
        });
        recentPanel.add(new JScrollPane(recentTable), BorderLayout.CENTER);
        center.add(recentPanel, BorderLayout.CENTER);

        add(center, BorderLayout.CENTER);
    }

    private void openMovementPackageDetails(StockMovement movement) {
        Optional<InventoryPackage> pkgOpt = ctx.getPackageDao().findById(movement.packageId());
        if (pkgOpt.isPresent()) {
            Window owner = SwingUtilities.getWindowAncestor(this);
            if (EditPackageDialog.showDialog(owner, ctx, pkgOpt.get()) != null) {
                refreshData();
            }
        }
    }

    private static void configureKpiCard(JPanel card, JLabel title, JLabel value, JLabel sub) {
        card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
        title.setFont(ThemeManager.monoFont(Font.BOLD, 11f));
        value.setFont(ThemeManager.monoFont(Font.BOLD, 24f));
        card.add(title);
        card.add(Box.createVerticalStrut(6));
        card.add(value);
        if (sub != null) {
            sub.setFont(ThemeManager.monoFont(Font.PLAIN, 10.5f));
            card.add(Box.createVerticalStrut(4));
            card.add(sub);
        }
    }

    /** Whether this user answers for how the line ran, which is who the floor band is for. */
    private boolean runsProduction() {
        return ctx.getSession().getCurrentUser().map(u -> u.roleCode().runsProduction()).orElse(false);
    }

    /**
     * The floor band: what the line lost, what mix came out of it, and what the last shift left behind.
     *
     * <p>Yesterday for the stoppages, because a day still being worked has no availability figure worth
     * reading, and seven days for the grade mix, because one day of it swings on which collection happened
     * to be opened. Neither is a target: the application does not have one, and the roadmap's own finding is
     * that it should learn the site's baseline rather than ship a number from the literature.
     */
    private void applyFloorBand(DashboardSnapshot snap) {
        floorGrid.setVisible(snap.runsProduction());
        if (!snap.runsProduction() || snap.downtime() == null || snap.gradeYield() == null || snap.openIssues() == null) {
            return;
        }
        I18nManager i18n = ctx.getI18n();
        DowntimeService.Report lost = snap.downtime();
        floorValue1.setText(Long.toString(lost.stoppedMinutes()));
        BigDecimal availability = lost.availabilityPercent();
        floorSub1.setText(availability == null
                ? i18n.t("dashboard.kpi.no_availability")
                : i18n.t("dashboard.kpi.lost_sub", FormatUtil.stripZeros(availability),
                lost.waitingForStockMinutes()));

        GradeYieldService.Report yield = snap.gradeYield();
        floorValue2.setText(FormatUtil.stripZeros(yield.processedKg()) + " " + i18n.t("common.kg"));
        floorSub2.setText(yield.isEmpty() ? i18n.t("dashboard.kpi.no_sorting") : topGrades(yield));

        List<HandoverIssue> issues = snap.openIssues();
        LocalDate today = snap.today();
        long escalated = issues.stream().filter(HandoverIssue::escalated).count();
        long overdue = issues.stream().filter(i -> i.overdue(today)).count();
        floorValue3.setText(Integer.toString(issues.size()));
        floorSub3.setText(issues.isEmpty()
                ? i18n.t("dashboard.kpi.issues_none")
                : i18n.t("dashboard.kpi.issues_sub", escalated, overdue));
    }

    /**
     * The three grades that earned the most, with the share of input each of them took.
     *
     * <p>By value rather than by weight, which is the whole point of the measurement. Cream grade is roughly
     * a tenth of what the line puts out and over half of what it earns, so a row ordered by weight shows the
     * three grades that matter least and leaves out the one the business runs on.
     */
    static String topGrades(GradeYieldService.Report yield) {
        return yield.lines().stream()
                .sorted(java.util.Comparator.comparing(GradeYieldService.Line::valueEur).reversed())
                .limit(3)
                .map(line -> line.code() + " " + FormatUtil.stripZeros(line.sharePercent()) + "%")
                .collect(java.util.stream.Collectors.joining("  ·  "));
    }

    private void rebuildCharts() {
        I18nManager i18n = ctx.getI18n();
        String lang = i18n.getActiveLanguage();
        boolean dark = ThemeManager.isDarkMode();

        Color bg = ThemeManager.bg();
        Color fg = ThemeManager.fg();
        Color border = ThemeManager.border();
        Color grid = ThemeManager.grid();

        Color[] monoPiePalette = dark
                ? new Color[]{Color.WHITE, new Color(0xBDBDBD), new Color(0x7D7D7D), new Color(0x454545), new Color(0xE0E0E0)}
                : new Color[]{Color.BLACK, new Color(0x4A4A4A), new Color(0x888888), new Color(0xBDBDBD), new Color(0x222222)};

        // 1. Quality Grade Pie Chart
        qualityChartHost.removeAll();
        List<CategoryWeightStat> qualityStats = lastQualityStats;
        PieChart pieChart = new PieChartBuilder()
                .width(420)
                .height(260)
                .title(i18n.t("dashboard.chart.by_quality").toUpperCase())
                .build();
        pieChart.getStyler().setChartBackgroundColor(bg);
        pieChart.getStyler().setPlotBackgroundColor(bg);
        pieChart.getStyler().setChartFontColor(fg);
        pieChart.getStyler().setPlotBorderColor(border);
        pieChart.getStyler().setLegendBackgroundColor(bg);
        pieChart.getStyler().setLegendBorderColor(border);
        pieChart.getStyler().setChartTitleFont(ThemeManager.monoFont(Font.BOLD, 12f));
        pieChart.getStyler().setLegendFont(ThemeManager.monoFont(Font.PLAIN, 11f));
        pieChart.getStyler().setSeriesColors(monoPiePalette);

        if (qualityStats.isEmpty()) {
            pieChart.addSeries("N/A", 1);
        } else {
            for (CategoryWeightStat st : qualityStats) {
                if (st.totalWeightKg().compareTo(BigDecimal.ZERO) > 0) {
                    pieChart.addSeries(st.code() + " (" + st.localizedName(lang) + ")", st.totalWeightKg().doubleValue());
                }
            }
        }
        qualityChartHost.add(new XChartPanel<>(pieChart), BorderLayout.CENTER);

        // 2. Garment Type Bar Chart
        garmentChartHost.removeAll();
        List<CategoryWeightStat> garmentStats = lastGarmentStats;
        CategoryChart barChart = new CategoryChartBuilder()
                .width(480)
                .height(260)
                .title(i18n.t("dashboard.chart.by_type").toUpperCase())
                .xAxisTitle("")
                .yAxisTitle(i18n.t("common.kg").toUpperCase())
                .build();
        barChart.getStyler().setChartBackgroundColor(bg);
        barChart.getStyler().setPlotBackgroundColor(bg);
        barChart.getStyler().setChartFontColor(fg);
        barChart.getStyler().setAxisTickLabelsColor(fg);
        barChart.getStyler().setPlotGridLinesColor(grid);
        barChart.getStyler().setPlotBorderColor(border);
        barChart.getStyler().setLegendVisible(false);
        barChart.getStyler().setChartTitleFont(ThemeManager.monoFont(Font.BOLD, 12f));
        barChart.getStyler().setAxisTickLabelsFont(ThemeManager.monoFont(Font.BOLD, 10.5f));
        barChart.getStyler().setSeriesColors(new Color[]{fg});

        List<String> xLabels = new ArrayList<>();
        List<Double> yValues = new ArrayList<>();
        if (garmentStats.isEmpty()) {
            xLabels.add("-");
            yValues.add(0.0);
        } else {
            for (CategoryWeightStat st : garmentStats) {
                xLabels.add(st.code());
                yValues.add(st.totalWeightKg().doubleValue());
            }
        }
        barChart.addSeries("kg", xLabels, yValues);
        garmentChartHost.add(new XChartPanel<>(barChart), BorderLayout.CENTER);

        chartsGrid.revalidate();
        chartsGrid.repaint();
    }

    @Override
    public String getViewKey() {
        return MainFrame.VIEW_DASHBOARD;
    }

    @Override
    public String getTitleI18nKey() {
        return "dashboard.title";
    }

    @Override
    public JComponent getComponent() {
        return this;
    }

    @Override
    public void refreshData() {
        boolean showFloor = runsProduction();
        AsyncUiRunner.runLatest("async:dashboard", this, () -> {
            ctx.getInvoiceService().syncOverdueStatuses();
            LocalDate today = BusinessClock.today();
            StockValuation val = ctx.getPackageDao().sumInStockValuation();
            int todayIntake = ctx.getPackageDao().countCreatedOnDate(today);
            int openOrders = ctx.getOrderDao().countOpenOrders();
            int overdueCount = ctx.getInvoiceDao().countOverdue();
            DowntimeService.Report lost = null;
            GradeYieldService.Report yield = null;
            List<HandoverIssue> issues = null;
            if (showFloor) {
                LocalDate yesterday = today.minusDays(1);
                lost = ctx.getDowntimeService().report(new DowntimeDao.Scope(yesterday, yesterday, null, null));
                yield = ctx.getGradeYieldService().report(GradeYieldDao.Scope.all().withPeriod(today.minusDays(6), today));
                issues = ctx.getShiftHandoverService().openIssues();
            }
            List<CategoryWeightStat> qualityStats = ctx.getPackageDao().sumInStockWeightByQualityGrade();
            List<CategoryWeightStat> garmentStats = ctx.getPackageDao().sumInStockWeightByGarmentType();
            List<StockMovement> recent = ctx.getMovementDao().findRecent(15);
            return new DashboardSnapshot(val, todayIntake, openOrders, overdueCount,
                    showFloor, today, lost, yield, issues, qualityStats, garmentStats, recent);
        }, this::applySnapshot, error -> UiErrors.show(this, error, ctx.getI18n()));
    }

    private void applySnapshot(DashboardSnapshot snap) {
        I18nManager i18n = ctx.getI18n();
        StockValuation val = snap.valuation();
        kpiValue1.setText(Integer.toString(val.packageCount()));
        kpiValue2.setText(FormatUtil.stripZeros(val.totalWeightKg()) + " " + i18n.t("common.kg"));
        kpiSub2.setText(CurrencyDef.formatAmount(val.totalEur(), "EUR", 2)
                + "  |  " + CurrencyDef.formatAmount(val.totalHuf(), "HUF", 0));
        kpiValue3.setText(Integer.toString(snap.todayIntake()));
        kpiValue4.setText(Integer.toString(snap.openOrders()));
        kpiSub4.setText(snap.overdueCount() > 0 ? i18n.t("dashboard.overdue_alert", snap.overdueCount()) : " ");

        applyFloorBand(snap);
        lastQualityStats = snap.qualityStats();
        lastGarmentStats = snap.garmentStats();
        rebuildCharts();

        recentModel.setRowCount(0);
        recentMovements = snap.recentMovements();
        for (StockMovement m : recentMovements) {
            String fromTo = (m.fromLocationCode() != null ? m.fromLocationCode() : "—")
                    + " -> " + (m.toLocationCode() != null ? m.toLocationCode() : "—");
            recentModel.addRow(new Object[]{
                    m.createdAt() != null ? DT_FMT.format(m.createdAt()) : "",
                    m.packageQrCode(),
                    i18n.t("movement." + m.movementType().name()).toUpperCase(),
                    fromTo,
                    m.userFullName()
            });
        }
    }

    @Override
    public void applyTranslations() {
        I18nManager i18n = ctx.getI18n();
        kpiTitle1.setText(i18n.t("dashboard.kpi.bales").toUpperCase());
        kpiTitle2.setText(i18n.t("dashboard.kpi.weight").toUpperCase());
        kpiTitle3.setText(i18n.t("dashboard.kpi.today_intake").toUpperCase());
        kpiTitle4.setText(i18n.t("dashboard.kpi.open_orders").toUpperCase());

        floorTitle1.setText(i18n.t("dashboard.kpi.lost_minutes").toUpperCase());
        floorTitle2.setText(i18n.t("dashboard.kpi.sorted_week").toUpperCase());
        floorTitle3.setText(i18n.t("dashboard.kpi.open_issues").toUpperCase());

        recentTitleLabel.setText(i18n.t("dashboard.recent_movements").toUpperCase());

        recentModel.setColumnIdentifiers(new Object[]{
                i18n.t("common.created_at").toUpperCase(),
                i18n.t("intake.generated_code").toUpperCase(),
                i18n.t("common.actions").toUpperCase(),
                i18n.t("intake.location").toUpperCase(),
                i18n.t("scanner.field.operator").toUpperCase()
        });

        refreshData();
    }

    private void applyChromeThemeOnly() {
        setBackground(ThemeManager.bg());
        chartsGrid.setBackground(ThemeManager.bg());
        BrutalistStyle.applyBoxCard(kpiCard1, 14, 16);
        BrutalistStyle.applyBoxCard(kpiCard2, 14, 16);
        BrutalistStyle.applyBoxCard(kpiCard3, 14, 16);
        BrutalistStyle.applyBoxCard(kpiCard4, 14, 16);
        for (JPanel card : new JPanel[]{floorCard1, floorCard2, floorCard3}) {
            BrutalistStyle.applyBoxCard(card, 14, 16);
        }
        for (JLabel title : new JLabel[]{floorTitle1, floorTitle2, floorTitle3}) {
            title.setForeground(ThemeManager.muted());
        }
        for (JLabel value : new JLabel[]{floorValue1, floorValue2, floorValue3}) {
            value.setForeground(ThemeManager.fg());
        }
        for (JLabel sub : new JLabel[]{floorSub1, floorSub2, floorSub3}) {
            sub.setForeground(ThemeManager.muted());
        }
        floorGrid.setBackground(ThemeManager.bg());
        kpiTitle1.setForeground(ThemeManager.muted());
        kpiTitle2.setForeground(ThemeManager.muted());
        kpiTitle3.setForeground(ThemeManager.muted());
        kpiTitle4.setForeground(ThemeManager.muted());
        kpiValue1.setForeground(ThemeManager.fg());
        kpiValue2.setForeground(ThemeManager.fg());
        kpiValue3.setForeground(ThemeManager.fg());
        kpiValue4.setForeground(ThemeManager.fg());
        kpiSub2.setForeground(ThemeManager.muted());
        kpiSub4.setForeground(ThemeManager.fg());
        recentTitleLabel.setForeground(ThemeManager.fg());

        BrutalistStyle.applyBoxCard(qualityChartHost, 8, 8);
        BrutalistStyle.applyBoxCard(garmentChartHost, 8, 8);
        BrutalistStyle.styleTable(recentTable);
    }

    @Override
    public void applyTheme() {
        applyChromeThemeOnly();
        rebuildCharts();
    }
}
