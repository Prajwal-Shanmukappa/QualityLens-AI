package com.qualitylens.backend.service;

import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.TesseractException;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.awt.image.BufferedImage;
import java.io.IOException;

/**
 * Uses the PDF's own text when it has any, and OCR only for what is an image:
 * the letterhead, or every page of a scanned document.
 */
@Service
public class PdfTextExtractionService {

    /** First line of the text when the whole document had to be OCRed. */
    public static final String OCR_MARKER = "[OCR]";

    private static final int OCR_DPI = 250;
    private static final int MAX_PAGES = 20;
    private static final int MIN_EMBEDDED_CHARS = 200;

    private static final String TESSDATA_PATH = System.getenv()
            .getOrDefault("TESSDATA_PREFIX", "/usr/share/tesseract-ocr/5/tessdata");

    public ExtractionResult extract(MultipartFile file) throws IOException {

        try (PDDocument document = PDDocument.load(file.getInputStream())) {

            int pageCount = document.getNumberOfPages();
            if (pageCount < 1 || pageCount > MAX_PAGES) {
                throw new IOException("PDF must contain between 1 and " + MAX_PAGES + " pages.");
            }

            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true); // keeps each table row on one line

            Tesseract tesseract = new Tesseract(); // not thread-safe, so one per request
            tesseract.setDatapath(TESSDATA_PATH);
            tesseract.setLanguage("eng");
            tesseract.setOcrEngineMode(1);
            tesseract.setPageSegMode(6);
            tesseract.setVariable("preserve_interword_spaces", "1");

            PDFRenderer renderer = new PDFRenderer(document);
            StringBuilder text = new StringBuilder();
            boolean usedOcr = false;

            // Decided page by page, so a scanned certificate inside a digital PDF is not skipped.
            for (int page = 1; page <= pageCount; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String embedded = stripper.getText(document);
                text.append("===== PAGE ").append(page).append(" =====\n");

                if (embedded.replaceAll("\\s", "").length() >= MIN_EMBEDDED_CHARS) {
                    String supplier = readLetterhead(renderer, tesseract, page - 1);
                    if (supplier != null) {
                        text.append("Supplier : ").append(supplier).append(" (read by OCR, please verify)\n");
                    }
                    text.append(embedded).append('\n');
                    continue;
                }

                usedOcr = true;
                BufferedImage image = renderer.renderImageWithDPI(page - 1, OCR_DPI, ImageType.GRAY);
                try {
                    text.append(OCR_MARKER).append('\n').append(tesseract.doOCR(image)).append('\n');
                } catch (TesseractException e) {
                    throw new IOException("OCR failed on page " + page, e);
                } finally {
                    image.flush();
                }
            }

            return new ExtractionResult(text.toString(), pageCount, usedOcr ? "OCR" : "EMBEDDED_TEXT");
        }
    }

    /** The line above the "Certificate of Analysis" title, or null if unsure. */
    private String readLetterhead(PDFRenderer renderer, Tesseract tesseract, int pageIndex) {
        try {
            BufferedImage page = renderer.renderImageWithDPI(pageIndex, OCR_DPI, ImageType.GRAY);
            BufferedImage top = page.getSubimage(0, 0, page.getWidth(), (int) (page.getHeight() * 0.14));
            String candidate = null;
            for (String line : tesseract.doOCR(top).split("\\r?\\n")) {
                if (line.toLowerCase().contains("certificate of analysis")) {
                    return candidate;
                }
                String clean = line.replaceAll("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}.)]+$", "")
                        .replaceAll("\\s+", " ");
                if (clean.length() >= 4) {
                    candidate = clean;
                }
            }
        } catch (Exception | UnsatisfiedLinkError e) {
            // The supplier is optional; do not fail the analysis because of it.
            System.out.println("Letterhead OCR failed: " + e.getMessage());
        }
        return null;
    }

    public static class ExtractionResult {

        private final String text;
        private final int pageCount;
        private final String method;

        public ExtractionResult(String text, int pageCount, String method) {
            this.text = text;
            this.pageCount = pageCount;
            this.method = method;
        }

        public String getText() {
            return text;
        }

        public int getPageCount() {
            return pageCount;
        }

        public String getMethod() {
            return method;
        }
    }
}