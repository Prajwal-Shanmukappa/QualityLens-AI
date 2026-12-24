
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

@Service
public class PdfTextExtractionService {

    private static final int OCR_DPI = 250;
    private static final int MAX_OCR_PAGES = 20;

    private static final String TESSDATA_PATH =
            "/usr/share/tesseract-ocr/5/tessdata";

    public ExtractionResult extract(MultipartFile file)
            throws IOException {

        long startTime = System.currentTimeMillis();

        try (PDDocument document =
                     PDDocument.load(file.getInputStream())) {

            int pageCount = document.getNumberOfPages();

            if (pageCount < 1 || pageCount > MAX_OCR_PAGES) {
                throw new IOException(
                        "PDF must contain between 1 and " +
                                MAX_OCR_PAGES + " pages."
                );
            }

            String embeddedText =
                    new PDFTextStripper().getText(document);

            Tesseract tesseract = new Tesseract();

            tesseract.setDatapath(TESSDATA_PATH);
            tesseract.setLanguage("eng");
            tesseract.setOcrEngineMode(1);
            tesseract.setPageSegMode(6);

            // Preserve spaces between table columns where possible.
            tesseract.setTessVariable(
                    "preserve_interword_spaces", "1"
            );

            PDFRenderer renderer = new PDFRenderer(document);

            StringBuilder ocrText = new StringBuilder();

            for (int page = 0; page < pageCount; page++) {

                BufferedImage image =
                        renderer.renderImageWithDPI(
                                page,
                                OCR_DPI,
                                ImageType.GRAY
                        );

                try {
                    String pageText = tesseract.doOCR(image);

                    ocrText.append("\n===== PAGE ")
                            .append(page + 1)
                            .append(" =====\n")
                            .append(pageText == null ? "" : pageText);

                } catch (TesseractException e) {
                    throw new IOException(
                            "OCR failed on page " + (page + 1),
                            e
                    );
                } finally {
                    image.flush();
                }
            }

            String finalText =
                    "EMBEDDED TEXT:\n" +
                    (embeddedText == null ? "" : embeddedText) +
                    "\n\nOCR TEXT:\n" +
                    ocrText;

            if (finalText.trim().isEmpty()) {
                throw new IOException(
                        "No readable text found in PDF."
                );
            }

            long elapsed =
                    System.currentTimeMillis() - startTime;

            System.out.println("========== OCR PERFORMANCE ==========");
            System.out.println("Pages: " + pageCount);
            System.out.println("OCR DPI: " + OCR_DPI);
            System.out.println("Processing time: " + elapsed + " ms");
            System.out.println("========== FINAL EXTRACTED TEXT ==========");
            System.out.println(finalText);
            System.out.println("========== END FINAL EXTRACTED TEXT ==========");

            return new ExtractionResult(
                    finalText,
                    pageCount,
                    "SINGLE_PASS_OCR"
            );
        }
    }

    public static class ExtractionResult {

        private final String text;
        private final int pageCount;
        private final String method;

        public ExtractionResult(
                String text,
                int pageCount,
                String method) {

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
