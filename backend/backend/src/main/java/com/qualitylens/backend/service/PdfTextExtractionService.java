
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

        try (PDDocument document =
                     PDDocument.load(file.getInputStream())) {

            int pageCount = document.getNumberOfPages();

            if (pageCount == 0) {
                throw new IOException("The PDF contains no pages.");
            }

            if (pageCount > MAX_OCR_PAGES) {
                throw new IOException(
                        "PDF has " + pageCount
                        + " pages. OCR is limited to "
                        + MAX_OCR_PAGES + " pages.");
            }

            // STEP 1: Extract existing PDF text
            PDFTextStripper stripper = new PDFTextStripper();
            String embeddedText = stripper.getText(document);

            // STEP 2: Initialize Tesseract OCR
            Tesseract tesseract = new Tesseract();
            tesseract.setDatapath(TESSDATA_PATH);
            tesseract.setLanguage("eng");
            tesseract.setPageSegMode(1);
            tesseract.setOcrEngineMode(1);

            // STEP 3: Perform OCR on every PDF page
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

                    if (pageText != null
                            && !pageText.trim().isEmpty()) {

                        ocrText.append(
                                "PAGE " + (page + 1) + "\n"
                        );

                        ocrText.append(pageText.trim());
                        ocrText.append("\n\n");
                    }

                } catch (TesseractException e) {

                    throw new IOException(
                            "OCR failed on PDF page "
                            + (page + 1) + ": "
                            + e.getMessage(),
                            e
                    );

                } finally {
                    image.flush();
                }
            }

            // STEP 4: Combine embedded text and OCR text
            StringBuilder combinedText = new StringBuilder();

            if (embeddedText != null
                    && !embeddedText.trim().isEmpty()) {

                combinedText.append("EMBEDDED PDF TEXT:\n");
                combinedText.append(embeddedText.trim());
                combinedText.append("\n\n");
            }

            if (!ocrText.toString().trim().isEmpty()) {

                combinedText.append("OCR EXTRACTED TEXT:\n");
                combinedText.append(ocrText.toString().trim());
            }

            String result = combinedText.toString().trim();

            // STEP 5: Check extraction result
            if (result.isEmpty()) {
                throw new IOException(
                        "No readable text found in the PDF. "
                        + "Please check the document quality.");
            }

            return new ExtractionResult(
                    result,
                    pageCount,
                    "PDF_TEXT_AND_OCR"
            );
        }
    }

    // Extraction result model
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
