
package com.qualitylens.backend.service;

import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.Word;
import net.sourceforge.tess4j.ITessAPI;
import net.sourceforge.tess4j.TesseractException;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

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
                                + MAX_OCR_PAGES
                );
            }

            PDFTextStripper stripper = new PDFTextStripper();
            String embeddedText = stripper.getText(document);

            Tesseract tesseract = new Tesseract();
            tesseract.setDatapath(TESSDATA_PATH);
            tesseract.setLanguage("eng");
            tesseract.setOcrEngineMode(1);
            tesseract.setPageSegMode(6);

            PDFRenderer renderer = new PDFRenderer(document);

            StringBuilder standardOcr = new StringBuilder();
            StringBuilder coordinateOcr = new StringBuilder();

            for (int page = 0; page < pageCount; page++) {

                BufferedImage image =
                        renderer.renderImageWithDPI(
                                page,
                                OCR_DPI,
                                ImageType.GRAY
                        );

                try {

                    // First pass: standard OCR
                    tesseract.setPageSegMode(6);

                    String standardText =
                            tesseract.doOCR(image);

                    System.out.println(
                            "\n========== STANDARD OCR PAGE "
                                    + (page + 1) + " =========="
                    );

                    System.out.println(standardText);

                    if (standardText != null
                            && !standardText.trim().isEmpty()) {

                        standardOcr.append("PAGE ")
                                .append(page + 1)
                                .append("\n")
                                .append(standardText.trim())
                                .append("\n\n");
                    }

                    // Second pass: extract word coordinates
                    List<Word> words = tesseract.getWords(
                            image,
                            ITessAPI.TessPageIteratorLevel.RIL_WORD
                    );

                    String reconstructedText =
                            reconstructRows(words);

                    System.out.println(
                            "\n========== COORDINATE OCR PAGE "
                                    + (page + 1) + " =========="
                    );

                    System.out.println(reconstructedText);

                    if (!reconstructedText.isEmpty()) {

                        coordinateOcr.append("PAGE ")
                                .append(page + 1)
                                .append("\n")
                                .append(reconstructedText)
                                .append("\n\n");
                    }

                } catch (TesseractException e) {

                    throw new IOException(
                            "OCR failed on page "
                                    + (page + 1) + ": "
                                    + e.getMessage(),
                            e
                    );

                } finally {
                    image.flush();
                }
            }

            StringBuilder combinedText = new StringBuilder();

            if (embeddedText != null
                    && !embeddedText.trim().isEmpty()) {

                combinedText.append(
                        "EMBEDDED PDF TEXT:\n"
                ).append(embeddedText.trim())
                        .append("\n\n");
            }

            // Standard OCR comes first so the analysis
            // service checks its reconstructed table rows first.
            if (standardOcr.length() > 0) {

                combinedText.append(
                        "STANDARD OCR TEXT:\n"
                ).append(standardOcr.toString().trim())
                        .append("\n\n");
            }

            if (coordinateOcr.length() > 0) {

                combinedText.append(
                        "COORDINATE OCR TEXT:\n"
                ).append(coordinateOcr.toString().trim());
            }

            String result = combinedText.toString().trim();

            if (result.isEmpty()) {
                throw new IOException(
                        "No readable text found in the PDF."
                );
            }

            System.out.println(
                    "\n========== FINAL EXTRACTED TEXT =========="
            );
            System.out.println(result);
            System.out.println(
                    "========== END FINAL EXTRACTED TEXT =========="
            );

            return new ExtractionResult(
                    result,
                    pageCount,
                    "PDF_TEXT_STANDARD_AND_COORDINATE_OCR"
            );
        }
    }

    private String reconstructRows(List<Word> words) {

        if (words == null || words.isEmpty()) {
            return "";
        }

        List<WordPosition> positions = new ArrayList<>();

        for (Word word : words) {

            if (word == null
                    || word.getText() == null
                    || word.getText().trim().isEmpty()
                    || word.getBoundingBox() == null) {
                continue;
            }

            Rectangle box = word.getBoundingBox();

            positions.add(
                    new WordPosition(
                            word.getText().trim(),
                            box.x,
                            box.y,
                            box.width,
                            box.height
                    )
            );
        }

        positions.sort(
                Comparator.comparingInt(
                        WordPosition::getCenterY
                ).thenComparingInt(
                        WordPosition::getX
                )
        );

        List<List<WordPosition>> rows = new ArrayList<>();

        for (WordPosition position : positions) {

            List<WordPosition> matchingRow = null;

            for (List<WordPosition> row : rows) {

                int averageY = row.stream()
                        .mapToInt(WordPosition::getCenterY)
                        .sum() / row.size();

                int tolerance = Math.max(
                        8,
                        position.getHeight() / 2
                );

                if (Math.abs(
                        position.getCenterY() - averageY
                ) <= tolerance) {

                    matchingRow = row;
                    break;
                }
            }

            if (matchingRow == null) {
                matchingRow = new ArrayList<>();
                rows.add(matchingRow);
            }

            matchingRow.add(position);
        }

        rows.sort(
                Comparator.comparingInt(
                        row -> row.stream()
                                .mapToInt(WordPosition::getCenterY)
                                .sum() / row.size()
                )
        );

        StringBuilder output = new StringBuilder();

        for (List<WordPosition> row : rows) {

            row.sort(
                    Comparator.comparingInt(
                            WordPosition::getX
                    )
            );

            StringBuilder line = new StringBuilder();

            for (WordPosition word : row) {

                if (line.length() > 0) {
                    line.append(" ");
                }

                line.append(word.getText());
            }

            if (line.length() > 0) {
                output.append(line).append("\n");
            }
        }

        return output.toString().trim();
    }

    private static class WordPosition {

        private final String text;
        private final int x;
        private final int y;
        private final int width;
        private final int height;

        WordPosition(
                String text,
                int x,
                int y,
                int width,
                int height) {

            this.text = text;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }

        String getText() {
            return text;
        }

        int getX() {
            return x;
        }

        int getHeight() {
            return height;
        }

        int getCenterY() {
            return y + height / 2;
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
