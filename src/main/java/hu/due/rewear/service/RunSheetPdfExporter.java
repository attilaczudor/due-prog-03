package hu.due.rewear.service;

import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.CollectionRun;
import hu.due.rewear.model.CollectionStop;
import hu.due.rewear.ui.LogoAssets;
import hu.due.rewear.util.BusinessClock;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * The paper the driver takes on the road before there is any phone: the run's stops in order, each with the
 * container, its address and blank boxes to write the outcome, bag count and any payment. Same monochrome
 * A4 style as the pick list.
 */
public final class RunSheetPdfExporter {

    private static final int ROWS_FIRST_PAGE = 16;
    private static final int ROWS_NEXT_PAGE = 24;
    private static final float ROW_H = 30f;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm");

    private final I18nManager i18n;

    public RunSheetPdfExporter(I18nManager i18n) {
        this.i18n = i18n;
    }

    public DocumentPageSource createPageSource(CollectionRun run, List<CollectionStop> stops) {
        LocalDateTime printedAt = BusinessClock.now();
        int pages = pageCount(stops.size());
        return new DocumentPageSource() {
            @Override public String getDocumentId() {
                return "run-sheet-" + run.id();
            }

            @Override public String getDisplayTitle() {
                return i18n.t("runsheet.title") + " — " + run.day();
            }

            @Override public String getDefaultFileName() {
                return "run-sheet-" + run.day() + "-" + FILE_STAMP.format(printedAt) + ".pdf";
            }

            @Override public int getPageCount() {
                return pages;
            }

            @Override public void paintPage(Graphics2D g, int pageIndex, float pageWidthPt, float pageHeightPt) {
                int start = pageIndex == 0 ? 0 : ROWS_FIRST_PAGE + (pageIndex - 1) * ROWS_NEXT_PAGE;
                int rows = pageIndex == 0 ? ROWS_FIRST_PAGE : ROWS_NEXT_PAGE;
                int end = Math.min(stops.size(), start + rows);
                List<CollectionStop> slice = start < end ? stops.subList(start, end) : List.of();
                paint(g, pageWidthPt, pageHeightPt, run, slice, start, pageIndex + 1, pages, printedAt);
            }
        };
    }

    public void export(CollectionRun run, List<CollectionStop> stops, Path targetPdf) throws IOException {
        InvoicePdfExporter.exportCombined(List.of(createPageSource(run, stops)), targetPdf);
    }

    static int pageCount(int stops) {
        if (stops <= ROWS_FIRST_PAGE) {
            return 1;
        }
        return 1 + (stops - ROWS_FIRST_PAGE + ROWS_NEXT_PAGE - 1) / ROWS_NEXT_PAGE;
    }

    private void paint(Graphics2D g, float pageW, float pageH, CollectionRun run, List<CollectionStop> slice,
                       int startIndex, int pageNum, int pages, LocalDateTime printedAt) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, Math.round(pageW), Math.round(pageH));

        float margin = 36f;
        float contentW = pageW - 2 * margin;
        float y = margin;

        g.setColor(Color.BLACK);
        g.fillRect(Math.round(margin), Math.round(y), Math.round(contentW), 40);
        LogoAssets.paintLogo(g, margin + 6, y + 4, 32, true);
        g.setColor(Color.WHITE);
        g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 13));
        g.drawString(i18n.t("runsheet.title"), margin + 46, y + 25);
        g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 11));
        String stamp = STAMP.format(printedAt);
        g.drawString(stamp, margin + contentW - g.getFontMetrics().stringWidth(stamp) - 10, y + 25);
        y += 50;

        if (pageNum == 1) {
            g.setColor(Color.BLACK);
            g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 11));
            g.drawString(i18n.t("collection.driver") + ": " + safe(run.driverName())
                    + "    " + i18n.t("collection.van_name") + ": " + safe(run.vanPlate())
                    + "    " + i18n.t("collection.day") + ": " + run.day(), margin, y + 4);
            y += 22;
        }

        float[] colX = {margin, margin + 24, margin + 110, margin + 330, margin + 430, margin + 480};
        g.setColor(Color.BLACK);
        g.setStroke(new BasicStroke(1.5f));
        g.drawLine(Math.round(margin), Math.round(y), Math.round(margin + contentW), Math.round(y));
        g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 9));
        String[] headings = {"#", i18n.t("collection.code"), i18n.t("collection.address"),
                i18n.t("runsheet.outcome"), i18n.t("runsheet.bags"), i18n.t("runsheet.pay")};
        float textY = y + 14;
        for (int i = 0; i < headings.length; i++) {
            g.drawString(headings[i].toUpperCase(Locale.ROOT), colX[i] + 2, textY);
        }
        y += 20;
        g.drawLine(Math.round(margin), Math.round(y), Math.round(margin + contentW), Math.round(y));

        g.setStroke(new BasicStroke(0.5f));
        for (int i = 0; i < slice.size(); i++) {
            CollectionStop stop = slice.get(i);
            float rowTextY = y + 18;
            g.setColor(Color.BLACK);
            g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 9));
            g.drawString(Integer.toString(startIndex + i + 1), colX[0] + 3, rowTextY);
            g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 9));
            g.drawString(truncate(stop.containerCode(), g.getFontMetrics(), 78), colX[1] + 2, rowTextY);
            g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 8));
            g.drawString(truncate(stop.address(), g.getFontMetrics(), 210), colX[2] + 2, rowTextY);
            // Blank boxes the driver fills in on the road.
            g.drawRect(Math.round(colX[3] + 2), Math.round(y + 6), 92, 18);
            g.drawRect(Math.round(colX[4] + 2), Math.round(y + 6), 42, 18);
            g.drawRect(Math.round(colX[5] + 2), Math.round(y + 6), Math.round(margin + contentW - colX[5] - 6), 18);
            y += ROW_H;
            g.setColor(new Color(0xCCCCCC));
            g.drawLine(Math.round(margin), Math.round(y), Math.round(margin + contentW), Math.round(y));
        }

        g.setColor(new Color(0x555555));
        g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 8));
        String outcomes = i18n.t("runsheet.key");
        g.drawString(outcomes, margin, pageH - 34);
        String pageStr = i18n.t("print.page_of", pageNum, pages);
        g.drawString("REWEAR WMS — " + i18n.t("runsheet.title"), margin, pageH - 22);
        g.drawString(pageStr, margin + contentW - g.getFontMetrics().stringWidth(pageStr), pageH - 22);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String truncate(String text, FontMetrics fm, float maxW) {
        if (text == null) {
            return "";
        }
        if (fm.stringWidth(text) <= maxW) {
            return text;
        }
        int len = text.length();
        while (len > 1 && fm.stringWidth(text.substring(0, len) + "..") > maxW) {
            len--;
        }
        return text.substring(0, Math.max(0, len)) + "..";
    }
}
