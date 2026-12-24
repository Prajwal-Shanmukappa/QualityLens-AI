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

/** Extracts embedded PDF text and falls back to OCR for image-based scanned PDFs. */
@Service
public class PdfTextExtractionService {

    private static final int OCR_DPI = 250;
    private static final int MAX_OCR_PAGES = 20;
    private static final String TESSDATA_PATH = "/usr/share/tesseract-ocr/5/tessdata";

    public ExtractionResult extract(MultipartFile file) throws IOException {
        try (PDDocument document = PDDocument.load(file.getInputStream())) {
            PDFTextStripper stripper = new PDFTextStripper();
            String text = stripper.getText(document);
            int pageCount = document.getNumberOfPages();

            if (text != null && !text.trim().isEmpty()) {
                return new ExtractionResult(text.trim(), pageCount, "PDF_TEXT");
            }

            if (pageCount > MAX_OCR_PAGES) {
                throw new IOException("Scanned PDF has " + pageCount
                        + " pages. OCR is currently limited to " + MAX_OCR_PAGES
                        + " pages per document.");
            }

            Tesseract tesseract = new Tesseract();
            tesseract.setDatapath(TESSDATA_PATH);
            tesseract.setLanguage("eng");
            tesseract.setPageSegMode(1);
            tesseract.setOcrEngineMode(1);

            PDFRenderer renderer = new PDFRenderer(document);
            StringBuilder ocrText = new StringBuilder();
            for (int page = 0; page < pageCount; page++) {
                BufferedImage image = renderer.renderImageWithDPI(page, OCR_DPI, ImageType.GRAY);
                try {
                    String pageText = tesseract.doOCR(image);
                    if (pageText != null && !pageText.trim().isEmpty()) {
                        ocrText.append(pageText.trim()).append("\n\n");
                    }
                } catch (TesseractException e) {
                    throw new IOException("OCR failed on PDF page " + (page + 1)
                            + ": " + e.getMessage(), e);
                } finally {
                    image.flush();
                }
            }

            String result = ocrText.toString().trim();
            if (result.isEmpty()) {
                throw new IOException("OCR could not detect readable text in the scanned PDF.");
            }
            return new ExtractionResult(result, pageCount, "OCR_TESSERACT");
        }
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
        public String getText() { return text; }
        public int getPageCount() { return pageCount; }
        public String getMethod() { return method; }
    }
}
