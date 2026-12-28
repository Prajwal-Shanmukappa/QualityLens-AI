package com.qualitylens.backend.service;

import net.sourceforge.tess4j.ITessAPI;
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
 * Scanned pages are OCRed with word positions and go through the same column logic.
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
            Columns columns = null;
            int ocrPages = 0;

            for (int number = 1; number <= pageCount; number++) {
                TableStripper stripper = new TableStripper();
                stripper.setSortByPosition(true);
                stripper.setStartPage(number);
                stripper.setEndPage(number);
                String pageText = stripper.getText(document);
                boolean scanned = pageText.replaceAll("\\s", "").length() < MIN_EMBEDDED_CHARS;
                List<Row> rows = new ArrayList<>();

                List<Line> lines;
                if (scanned) {
                    ocrPages++;
                    List<Word> words = ocrWords(renderer, number - 1);
                    lines = group(words, 4);
                    pageText = plainText(lines);
                } else {
                    lines = stripper.lines();
                }
                Columns found = findColumns(lines);
                if (found != null) columns = found;
                // A continuation page has no header of its own, so the last one is reused.
                if (columns != null) rows = readTable(lines, columns, found != null);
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

    private static final class Column {
        final String role; // name, spec, result, unit, ignore
        final double x, end;
        Column(String role, double x, double end) { this.role = role; this.x = x; this.end = end; }
    }

    private static final class Columns {
        final List<Column> list;
        final double y;
        Columns(List<Column> list, double y) { this.list = list; this.y = y; }
    }

    private static String role(String word) {
        String t = word.toLowerCase().replaceAll("[^a-z]", "");
        if (t.matches("tests?|parameters?|characteristics?")) return "name";
        if (t.matches("results?|observed|observations?")) return "result";
        if (t.matches("specifications?|standards?|limits?|acceptance|requirements?")) return "spec";
        if (t.matches("units?|uom")) return "unit";
        if (t.matches("status|remarks?|compliance|methods?|reference|verdict|inference")) return "ignore";
        return null;
    }

    /** Column positions from the header row, or null if no line is a header. */
    private Columns findColumns(List<Line> lines) {
        Columns withoutSpec = null; // e.g. food reports: "Parameter | Result | Unit"
        for (Line line : lines) {
            List<Column> found = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            // Group header words into cells first: "Test Method" is one cell, not a name column.
            List<List<Word>> cells = new ArrayList<>();
            for (Word w : line.words) {
                List<Word> last = cells.isEmpty() ? null : cells.get(cells.size() - 1);
                if (last == null || w.x - last.get(last.size() - 1).end > 8) cells.add(last = new ArrayList<>());
                last.add(w);
            }
            for (List<Word> cell : cells) {
                List<String> roles = new ArrayList<>();
                for (Word w : cell) roles.add(role(w.text));
                String r = roles.contains("ignore") ? "ignore"
                        : roles.contains("result") ? "result"
                        : roles.contains("spec") ? "spec"
                        : roles.contains("name") ? "name"
                        : roles.contains("unit") ? "unit" : null;
                if (r == null || (!r.equals("ignore") && !seen.add(r))) continue;
                found.add(new Column(r, cell.get(0).x, cell.get(cell.size() - 1).end));
            }
            if (seen.containsAll(List.of("name", "result", "spec"))) {
                found.sort(Comparator.comparingDouble(c -> c.x));
                return new Columns(found, line.y);
            }
            // Used only if no line has a specification column.
            if (withoutSpec == null && seen.containsAll(List.of("name", "result", "unit"))) {
                found.sort(Comparator.comparingDouble(c -> c.x));
                withoutSpec = new Columns(found, line.y);
            }
        }
        return withoutSpec;
    }

    private List<Row> readTable(List<Line> lines, Columns columns, boolean hasHeader) {
        List<Cells> body = new ArrayList<>();
        double lastY = -1;
        for (Line line : lines) {
            if (hasHeader && line.y <= columns.y + 1) continue;
            // Checked on the whole line: a footer label can start left of the first column.
            if (!line.words.isEmpty() && line.words.get(0).text.matches("(?i)(remarks?|note):.*")) break;
            Cells cells = split(line, columns);
            String all = cells.join();
            if (all.isEmpty()) continue;
            if (all.matches("(?i)^(test result\\s*:|overall result|conclusion|remarks?\\s*:|note\\s*:|approved by|analy[sz]ed by|checked by|prepared by|reviewed by|authori[sz]ed).*")) break;
            if (all.matches("(?i).*(\\bwww\\.|@[a-z0-9-]+\\.|\\b(phone|tel|fax|e-?mail|address|gstin)\\b\\s*[:.]).*")) continue;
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
            if (c.result.isEmpty() && c.spec.isEmpty()
                    && !c.name.matches("(?i)^(impurity\\s+\\S+|unspecified.*|total impurit.*|loss on drying|sulph?ated ash|assay.*|bulk density|retained on.*|pH|solubility|description)$")) {
                section = c.name; // "Identification", "Melting Point", ...
            } else {
                out.add(new Row(section, c.name, c.spec, c.result, c.confidence));
            }
        }
        return out;
    }

    private Cells split(Line line, Columns columns) {
        double nameX = 0;
        for (Column c : columns.list) if (c.role.equals("name")) nameX = c.x;

        // Words separated by a normal space stay together, unless the next one starts exactly at a column.
        List<List<Word>> segments = new ArrayList<>();
        for (Word w : line.words) {
            if (w.x < nameX - 6) continue; // serial numbers
            List<Word> last = segments.isEmpty() ? null : segments.get(segments.size() - 1);
            double gap = last == null ? 0 : w.x - last.get(last.size() - 1).end;
            boolean atColumn = columns.list.stream().anyMatch(c -> Math.abs(c.x - w.x) < 1.5);
            if (last == null || gap > 6 || (atColumn && gap > 1)) segments.add(last = new ArrayList<>());
            last.add(w);
        }

        Cells cells = new Cells(line.y);
        for (List<Word> segment : segments) {
            double start = segment.get(0).x;
            double end = segment.get(segment.size() - 1).end;
            Column best = null;
            double distance = 20;
            // Left aligned text matches a header's left edge, centred text its centre.
            for (Column c : columns.list) {
                double d = Math.min(Math.abs(start - c.x), Math.abs((start + end) / 2 - (c.x + c.end) / 2));
                if (d < distance) { distance = d; best = c; }
            }
            if (best == null) {
                for (Column c : columns.list) if (best == null || c.x <= start + 6) best = c;
            }
            StringBuilder text = new StringBuilder();
            for (Word w : segment) {
                if (w.text.equals("|")) continue; // table border read by OCR
                text.append(w.text).append(' ');
                cells.confidence = Math.min(cells.confidence, w.confidence);
            }
            String value = text.toString().trim();
            switch (best.role) {
                case "name": cells.name = (cells.name + " " + value).trim(); break;
                case "spec": cells.spec = (cells.spec + " " + value).trim(); break;
                case "result": cells.result = (cells.result + " " + value).trim(); break;
                case "unit":
                    if (cells.result.matches(".*\\d$")) cells.result += " " + value;
                    break;
                default: // status, remarks and method columns are never values
            }
        }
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

    /** OCR words in PDF points, so scanned pages share the column logic of digital ones. */
    private List<Word> ocrWords(PDFRenderer renderer, int pageIndex) throws IOException {
        long started = System.currentTimeMillis();
        BufferedImage image = renderer.renderImageWithDPI(pageIndex, OCR_DPI, ImageType.GRAY);
        try {
            double scale = 72.0 / OCR_DPI;
            List<Word> words = new ArrayList<>();
            for (net.sourceforge.tess4j.Word o : tesseract(3).getWords(image, ITessAPI.TessPageIteratorLevel.RIL_WORD)) {
                String t = o.getText() == null ? "" : o.getText().trim();
                if (t.isEmpty()) continue;
                java.awt.Rectangle box = o.getBoundingBox();
                Word w = new Word(box.x * scale, (box.y + box.height / 2.0) * scale);
                w.end = (box.x + box.width) * scale;
                w.text = t;
                w.confidence = o.getConfidence();
                words.add(w);
            }
            log.info("[COA] OCR words page={} ms={}", pageIndex + 1, System.currentTimeMillis() - started);
            return words;
        } catch (Exception e) {
            throw new IOException("OCR failed on page " + (pageIndex + 1), e);
        } finally {
            image.flush();
        }
    }

    private Tesseract tesseract(int mode) {
        Tesseract tesseract = new Tesseract(); // not thread-safe
        tesseract.setDatapath(TESSDATA_PATH);
        tesseract.setLanguage("eng");
        tesseract.setOcrEngineMode(1);
        tesseract.setPageSegMode(mode);
        return tesseract;
    }

    private static List<Line> group(List<Word> words, double tolerance) {
        List<Word> sorted = new ArrayList<>(words);
        sorted.sort(Comparator.comparingDouble(w -> w.y));
        List<Line> lines = new ArrayList<>();
        for (Word w : sorted) {
            if (lines.isEmpty() || w.y - lines.get(lines.size() - 1).y > tolerance) lines.add(new Line(w.y));
            lines.get(lines.size() - 1).words.add(w);
        }
        lines.forEach(l -> l.words.sort(Comparator.comparingDouble(w -> w.x)));
        return lines;
    }

    private static String plainText(List<Line> lines) {
        StringBuilder text = new StringBuilder();
        for (Line line : lines) {
            StringJoiner joined = new StringJoiner(" ");
            line.words.forEach(w -> joined.add(w.text));
            text.append(joined).append('\n');
        }
        return text.toString();
    }

    private String ocr(PDFRenderer renderer, int pageIndex, double topFraction, int mode) throws IOException {
        long started = System.currentTimeMillis();
        BufferedImage image = renderer.renderImageWithDPI(pageIndex, OCR_DPI, ImageType.GRAY);
        try {
            String result = tesseract(mode).doOCR(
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

        /** Drops diagonal watermarks, whose letters would otherwise land inside table cells. */
        @Override
        protected void processTextPosition(TextPosition text) {
            float along = Math.abs(text.getTextMatrix().getScaleX());
            float slant = Math.abs(text.getTextMatrix().getShearY());
            if (slant > 0.1f * along && along > 0.1f * slant) return;
            super.processTextPosition(text);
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
            return group(words, 3);
        }
    }

    private static final class Word {
        final double x, y;
        double end;
        String text = "";
        double confidence = 100;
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
        double confidence = 100;
        Cells(double y) { this.y = y; this.lastY = y; }
        String join() { return (name + " " + result + " " + spec).trim(); }
        void add(Cells other) {
            name = (name + " " + other.name).trim();
            result = (result + " " + other.result).trim();
            spec = (spec + " " + other.spec).trim();
            lastY = Math.max(lastY, other.y);
            confidence = Math.min(confidence, other.confidence);
        }
    }

    public static class Row {
        private final String section, name, specification, result;
        private final double confidence;
        public Row(String section, String name, String specification, String result) {
            this(section, name, specification, result, 100);
        }
        public Row(String section, String name, String specification, String result, double confidence) {
            this.confidence = confidence;
            this.section = section;
            this.name = name;
            this.specification = specification;
            this.result = result;
        }
        public String getSection() { return section; }
        public String getName() { return name; }
        public String getSpecification() { return specification; }
        public String getResult() { return result; }
        /** Lowest OCR confidence in the row; 100 for embedded text. */
        public double getConfidence() { return confidence; }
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