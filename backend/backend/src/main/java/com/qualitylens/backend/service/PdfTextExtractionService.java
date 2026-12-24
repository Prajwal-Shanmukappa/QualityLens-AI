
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

    private static final int OCR_DPI = 350;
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
                        "PDF has too many pages. Maximum: "
                        + MAX_OCR_PAGES);
            }

            PDFTextStripper stripper = new PDFTextStripper();
            String embeddedText = stripper.getText(document);

            Tesseract tesseract = new Tesseract();
            tesseract.setDatapath(TESSDATA_PATH);
            tesseract.setLanguage("eng");
            tesseract.setOcrEngineMode(1);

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
                    // First OCR pass: uniform text block
                    tesseract.setPageSegMode(6);
                    String psm6Text = tesseract.doOCR(image);

                    // Second OCR pass: single-column layout
                    tesseract.setPageSegMode(4);
                    String psm4Text = tesseract.doOCR(image);

                    System.out.println(
                            "\n========== OCR PSM 6 PAGE "
                            + (page + 1) + " ==========");
                    System.out.println(psm6Text);

                    System.out.println(
                            "\n========== OCR PSM 4 PAGE "
                            + (page + 1) + " ==========");
                    System.out.println(psm4Text);

                    // Use PSM 6 as the initial primary result.
                    if (psm6Text != null
                            && !psm6Text.trim().isEmpty()) {

                        ocrText.append("PAGE ")
                                .append(page + 1)
                                .append("\n")
                                .append(psm6Text.trim())
                                .append("\n\n");

                    } else if (psm4Text != null
                            && !psm4Text.trim().isEmpty()) {

                        ocrText.append("PAGE ")
                                .append(page + 1)
                                .append("\n")
                                .append(psm4Text.trim())
                                .append("\n\n");
                    }

                } catch (TesseractException e) {

                    throw new IOException(
                            "OCR failed on page "
                            + (page + 1) + ": "
                            + e.getMessage(), e);

                } finally {
                    image.flush();
                }
            }

            StringBuilder combinedText = new StringBuilder();

            if (embeddedText != null
                    && !embeddedText.trim().isEmpty()) {

                combinedText.append(
                        "EMBEDDED PDF TEXT:\n")
                        .append(embeddedText.trim())
                        .append("\n\n");
            }

            if (ocrText.length() > 0) {
                combinedText.append(
                        "OCR EXTRACTED TEXT:\n")
                        .append(ocrText.toString().trim());
            }

            String result = combinedText.toString().trim();

            if (result.isEmpty()) {
                throw new IOException(
                        "No readable text found in the PDF.");
            }

            return new ExtractionResult(
                    result,
                    pageCount,
                    "PDF_TEXT_AND_OCR"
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
