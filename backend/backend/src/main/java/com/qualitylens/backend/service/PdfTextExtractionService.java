package com.qualitylens.backend.service;

import net.sourceforge.tess4j.Tesseract;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Embedded text first. Table cells are assigned to columns from the header row, so
 * "Result | Specification" and "Specification | Result" layouts both work.
 * OCR is used only for the letterhead and for pages with no embedded text.
 */
@Service
public class PdfTextExtractionService {

    private static final Logger log = LoggerFactory.getLogger(PdfTextExtractionService.class);

    private static final int MAX_PAGES = 20;
    private static final int MIN_EMBEDDED_CHARS = 200;
    private static final int OCR_DPI = 250;
    private static final String TESSDATA_PATH = System.getenv()
            .getOrDefault("TESSDATA_PREFIX", "/usr/share/tesseract-ocr/5/tessdata");

    private static final Pattern LABELLED_SUPPLIER = Pattern.compile(
            "(?im)^\\s*(?:manufacturer|manufactured by|supplier|company name)(?: name)?\\s*[:\\-]\\s*(.+?)\\s*$");
    /** Capitalised words ending in a company suffix; logo noise before them is skipped. */
    private static final Pattern COMPANY_LINE = Pattern.compile(
            "[A-Z][a-z]+(?:\\s+(?:&|[A-Z][A-Za-z.]*))*\\s+"
                    + "(?i:limited|ltd\\.?|llp|inc\\.?|global|laboratories|labs|industries|chemicals|pharma)$");
    private static final Pattern WEBSITE = Pattern.compile("(?i)\\bwww\\.([a-z0-9-]+)\\.");

    public ExtractionResult extract(MultipartFile file) throws IOException {
        long started = System.currentTimeMillis();

        try (PDDocument document = PDDocument.load(file.getInputStream())) {
            int pageCount = document.getNumberOfPages();
            if (pageCount < 1 || pageCount > MAX_PAGES) {
                throw new IOException("PDF must contain between 1 and " + MAX_PAGES + " pages.");
            }

            PDFRenderer renderer = new PDFRenderer(document);
            List<Page> pages = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            double[] columns = null;
            int ocrPages = 0;

            for (int number = 1; number <= pageCount; number++) {
                TableStripper stripper = new TableStripper();
                stripper.setSortByPosition(true);
                stripper.setStartPage(number);
                stripper.setEndPage(number);
                String pageText = stripper.getText(document);
                boolean scanned = pageText.replaceAll("\\s", "").length() < MIN_EMBEDDED_CHARS;
                List<Row> rows = new ArrayList<>();

                if (scanned) {
                    ocrPages++;
                    pageText = ocr(renderer, number - 1, 1.0, 3);
                } else {
                    List<Line> lines = stripper.lines();
                    double[] found = findColumns(lines);
                    // A continuation page has no header of its own.
                    if (found != null || !pageText.contains("Certificate of Analysis")) {
                        if (found != null) columns = found;
                        if (columns != null) rows = readTable(lines, columns, found != null);
                    }
                }
                pages.add(new Page(number, pageText, scanned, rows));
                text.append(pageText).append('\n');
            }

            long textMillis = System.currentTimeMillis() - started;
            String[] supplier = findSupplier(text.toString(), renderer);
            String method = ocrPages == 0 ? "EMBEDDED_TEXT" : ocrPages == pageCount ? "OCR" : "MIXED";
            log.info("[COA] extraction pages={} ocrPages={} method={} textMs={} totalMs={}",
                    pageCount, ocrPages, method, textMillis, System.currentTimeMillis() - started);

            return new ExtractionResult(text.toString(), pageCount, method, pages, supplier[0], supplier[1]);
        }
    }

    // ---------- table ----------

    /** x positions of the name, result and specification headers, or null if this is not the header. */
    private double[] findColumns(List<Line> lines) {
        for (Line line : lines) {
            double name = -1, result = -1, spec = -1;
            for (Word w : line.words) {
                String t = w.text.toLowerCase();
                if (name < 0 && t.matches("tests?|parameters?")) name = w.x;
                if (result < 0 && t.matches("results?") && w.x > name + 40) result = w.x;
                if (spec < 0 && t.matches("specifications?|standard|limits?|acceptance") && w.x > name + 40) spec = w.x;
            }
            if (name >= 0 && result > 0 && spec > 0) {
                return new double[]{name, result, spec, line.y};
            }
        }
        return null;
    }

    private List<Row> readTable(List<Line> lines, double[] columns, boolean hasHeader) {
        List<Cells> body = new ArrayList<>();
        double lastY = -1;
        for (Line line : lines) {
            if (hasHeader && line.y <= columns[3] + 1) continue;
            Cells cells = split(line, columns);
            String all = cells.join();
            if (all.isEmpty()) continue;
            if (all.matches("(?i)^(test result|overall result|conclusion|remarks?|approved by|analy[sz]ed by|checked by).*")) break;
            if (lastY >= 0 && line.y - lastY > 45) break; // footer
            lastY = line.y;
            body.add(cells);
        }

        // A line without a name belongs to the row above, unless it sits clearly closer to the next name.
        List<Cells> rows = new ArrayList<>();
        List<Cells> pending = new ArrayList<>();
        Cells current = null;
        for (int i = 0; i < body.size(); i++) {
            Cells line = body.get(i);
            if (line.name.isEmpty()) {
                Cells next = null;
                for (int j = i + 1; j < body.size() && next == null; j++) {
                    if (!body.get(j).name.isEmpty()) next = body.get(j);
                }
                if (current == null || !pending.isEmpty()
                        || (next != null && next.y - line.y < 0.75 * (line.y - current.lastY))) {
                    pending.add(line);
                } else {
                    current.add(line);
                }
            } else if (current != null && current.name.indexOf('(') >= 0 && current.name.indexOf(')') < 0
                    && line.name.endsWith(")")) {
                current.add(line); // wrapped label, e.g. "(For each" / "impurity)"
            } else {
                current = new Cells(line.y);
                for (Cells p : pending) current.add(p);
                current.add(line);
                pending.clear();
                rows.add(current);
            }
        }

        List<Row> out = new ArrayList<>();
        String section = "";
        for (Cells c : rows) {
            if (c.result.isEmpty() && c.spec.isEmpty()) {
                section = c.name; // "Identification", "Melting Point", ...
            } else {
                out.add(new Row(section, c.name, c.spec, c.result));
            }
        }
        return out;
    }

    private Cells split(Line line, double[] columns) {
        boolean resultFirst = columns[1] < columns[2];
        double second = Math.min(columns[1], columns[2]) - 6;
        double third = Math.max(columns[1], columns[2]) - 6;
        StringBuilder[] cell = {new StringBuilder(), new StringBuilder(), new StringBuilder()};
        int column = 0;
        double end = -100;
        for (Word w : line.words) {
            if (w.x < columns[0] - 6) continue; // serial numbers
            // Text that runs on with a normal space stays in its cell, even past a boundary.
            if (w.x - end > 6) column = w.x >= third ? 2 : w.x >= second ? 1 : 0;
            end = w.end;
            if (cell[column].length() > 0) cell[column].append(' ');
            cell[column].append(w.text);
        }
        Cells cells = new Cells(line.y);
        cells.name = cell[0].toString();
        cells.result = cell[resultFirst ? 1 : 2].toString();
        cells.spec = cell[resultFirst ? 2 : 1].toString();
        return cells;
    }

    // ---------- supplier and OCR ----------

    private String[] findSupplier(String text, PDFRenderer renderer) {
        java.util.regex.Matcher labelled = LABELLED_SUPPLIER.matcher(text);
        if (labelled.find()) return new String[]{labelled.group(1), "document text"};
        try {
            for (String line : ocr(renderer, 0, 0.14, 11).split("\\r?\\n")) {
                String clean = line.replaceAll("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}.)]+$", "").replaceAll("\\s+", " ");
                java.util.regex.Matcher company = COMPANY_LINE.matcher(clean);
                if (company.find()) {
                    return new String[]{company.group(), "letterhead OCR - please verify"};
                }
            }
        } catch (Exception | UnsatisfiedLinkError e) {
            log.warn("[COA] letterhead OCR unavailable: {}", e.getMessage());
        }
        java.util.regex.Matcher web = WEBSITE.matcher(text);
        if (web.find()) return new String[]{web.group(1), "website domain - please verify"};
        return new String[]{"Not detected", "none"};
    }

    private String ocr(PDFRenderer renderer, int pageIndex, double topFraction, int mode) throws IOException {
        long started = System.currentTimeMillis();
        BufferedImage image = renderer.renderImageWithDPI(pageIndex, OCR_DPI, ImageType.GRAY);
        try {
            Tesseract tesseract = new Tesseract(); // not thread-safe
            tesseract.setDatapath(TESSDATA_PATH);
            tesseract.setLanguage("eng");
            tesseract.setOcrEngineMode(1);
            tesseract.setPageSegMode(mode);
            String result = tesseract.doOCR(
                    image.getSubimage(0, 0, image.getWidth(), (int) (image.getHeight() * topFraction)));
            log.info("[COA] OCR page={} area={} ms={}", pageIndex + 1, topFraction, System.currentTimeMillis() - started);
            return result == null ? "" : result;
        } catch (net.sourceforge.tess4j.TesseractException e) {
            throw new IOException("OCR failed on page " + (pageIndex + 1), e);
        } finally {
            image.flush();
        }
    }

    // ---------- types ----------

    /** Records the position of every word while PDFBox produces the plain text. */
    private static final class TableStripper extends PDFTextStripper {
        private final List<Word> words = new ArrayList<>();

        TableStripper() throws IOException {
            super();
        }

        @Override
        protected void writeString(String string, List<TextPosition> positions) throws IOException {
            Word word = null;
            for (TextPosition p : positions) {
                String c = p.getUnicode();
                if (c == null || c.trim().isEmpty()) {
                    word = null;
                    continue;
                }
                if (word == null || p.getXDirAdj() - word.end > 1.5) {
                    word = new Word(p.getXDirAdj(), p.getYDirAdj());
                    words.add(word);
                }
                word.text += c;
                word.end = p.getXDirAdj() + p.getWidthDirAdj();
            }
            super.writeString(string, positions);
        }

        List<Line> lines() {
            List<Word> sorted = new ArrayList<>(words);
            sorted.sort(Comparator.comparingDouble(w -> w.y));
            List<Line> lines = new ArrayList<>();
            for (Word w : sorted) {
                if (lines.isEmpty() || w.y - lines.get(lines.size() - 1).y > 3) lines.add(new Line(w.y));
                lines.get(lines.size() - 1).words.add(w);
            }
            lines.forEach(l -> l.words.sort(Comparator.comparingDouble(w -> w.x)));
            return lines;
        }
    }

    private static final class Word {
        final double x, y;
        double end;
        String text = "";
        Word(double x, double y) { this.x = x; this.y = y; this.end = x; }
    }

    private static final class Line {
        final double y;
        final List<Word> words = new ArrayList<>();
        Line(double y) { this.y = y; }
    }

    private static final class Cells {
        final double y;
        double lastY;
        String name = "", result = "", spec = "";
        Cells(double y) { this.y = y; this.lastY = y; }
        String join() { return (name + " " + result + " " + spec).trim(); }
        void add(Cells other) {
            name = (name + " " + other.name).trim();
            result = (result + " " + other.result).trim();
            spec = (spec + " " + other.spec).trim();
            lastY = Math.max(lastY, other.y);
        }
    }

    public static class Row {
        private final String section, name, specification, result;
        public Row(String section, String name, String specification, String result) {
            this.section = section;
            this.name = name;
            this.specification = specification;
            this.result = result;
        }
        public String getSection() { return section; }
        public String getName() { return name; }
        public String getSpecification() { return specification; }
        public String getResult() { return result; }
    }

    public static class Page {
        private final int number;
        private final String text;
        private final boolean scanned;
        private final List<Row> rows;
        public Page(int number, String text, boolean scanned, List<Row> rows) {
            this.number = number;
            this.text = text;
            this.scanned = scanned;
            this.rows = rows;
        }
        public int getNumber() { return number; }
        public String getText() { return text; }
        public boolean isScanned() { return scanned; }
        public List<Row> getRows() { return rows; }
    }

    public static class ExtractionResult {
        private final String text, method, supplier, supplierSource;
        private final int pageCount;
        private final List<Page> pages;
        public ExtractionResult(String text, int pageCount, String method, List<Page> pages,
                                String supplier, String supplierSource) {
            this.text = text;
            this.pageCount = pageCount;
            this.method = method;
            this.pages = pages;
            this.supplier = supplier;
            this.supplierSource = supplierSource;
        }
        public String getText() { return text; }
        public int getPageCount() { return pageCount; }
        public String getMethod() { return method; }
        public List<Page> getPages() { return pages; }
        public String getSupplier() { return supplier; }
        public String getSupplierSource() { return supplierSource; }
    }
}