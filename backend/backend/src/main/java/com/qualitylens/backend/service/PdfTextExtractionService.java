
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
                throw new IOException("PDF contains no pages.");
            }

            if (pageCount > MAX_OCR_PAGES) {
                throw new IOException(
                        "Maximum allowed PDF pages: " + MAX_OCR_PAGES
                );
            }

            String embeddedText =
                    new PDFTextStripper().getText(document);

            Tesseract tesseract = new Tesseract();
            tesseract.setDatapath(TESSDATA_PATH);
            tesseract.setLanguage("eng");
            tesseract.setOcrEngineMode(1);

            PDFRenderer renderer = new PDFRenderer(document);

            StringBuilder allOcr = new StringBuilder();

            for (int page = 0; page < pageCount; page++) {

                BufferedImage image =
                        renderer.renderImageWithDPI(
                                page,
                                OCR_DPI,
                                ImageType.GRAY
                        );

                BufferedImage binary = null;

                try {

                    // Pass 1: Normal page OCR
                    tesseract.setPageSegMode(6);

                    String normal = tesseract.doOCR(image);

                    // Pass 2: Sparse text OCR
                    tesseract.setPageSegMode(11);

                    String sparse = tesseract.doOCR(image);

                    // Pass 3: High-contrast OCR
                    binary = makeBinaryImage(image);

                    tesseract.setPageSegMode(11);

                    String highContrast =
                            tesseract.doOCR(binary);

                    allOcr.append("\nPAGE ")
                            .append(page + 1)
                            .append("\n");

                    appendSection(
                            allOcr,
                            "NORMAL OCR",
                            normal
                    );

                    appendSection(
                            allOcr,
                            "SPARSE OCR",
                            sparse
                    );

                    appendSection(
                            allOcr,
                            "HIGH CONTRAST OCR",
                            highContrast
                    );

                    System.out.println(
                            "\n========== OCR PAGE "
                                    + (page + 1) + " =========="
                    );

                    System.out.println("NORMAL:\n" + normal);
                    System.out.println("SPARSE:\n" + sparse);
                    System.out.println(
                            "HIGH CONTRAST:\n" + highContrast
                    );

                } catch (TesseractException e) {

                    throw new IOException(
                            "OCR failed on page "
                                    + (page + 1),
                            e
                    );

                } finally {

                    image.flush();

                    if (binary != null) {
                        binary.flush();
                    }
                }
            }

            StringBuilder combined = new StringBuilder();

            if (embeddedText != null
                    && !embeddedText.trim().isEmpty()) {

                combined.append("EMBEDDED PDF TEXT:\n")
                        .append(embeddedText.trim())
                        .append("\n\n");
            }

            combined.append("MULTI-PASS OCR TEXT:\n")
                    .append(allOcr.toString().trim());

            String result = combined.toString().trim();

            if (result.isEmpty()) {
                throw new IOException(
                        "No readable text found in PDF."
                );
            }

            return new ExtractionResult(
                    result,
                    pageCount,
                    "PDF_TEXT_AND_MULTI_PASS_OCR"
            );
        }
    }

    private BufferedImage makeBinaryImage(
            BufferedImage source) {

        int width = source.getWidth();
        int height = source.getHeight();

        BufferedImage output =
                new BufferedImage(
                        width,
                        height,
                        BufferedImage.TYPE_BYTE_BINARY
                );

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {

                int rgb = source.getRGB(x, y);

                int red = (rgb >> 16) & 0xff;
                int green = (rgb >> 8) & 0xff;
                int blue = rgb & 0xff;

                int gray =
                        (red * 299 + green * 587 + blue * 114)
                                / 1000;

                int value = gray < 180 ? 0 : 255;

                output.setRGB(
                        x,
                        y,
                        (value << 16)
                                | (value << 8)
                                | value
                );
            }
        }

        return output;
    }

    private void appendSection(
            StringBuilder output,
            String heading,
            String text) {

        if (text != null && !text.trim().isEmpty()) {

            output.append("\n")
                    .append("========== ")
                    .append(heading)
                    .append(" ==========\n")
                    .append(text.trim())
                    .append("\n");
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
