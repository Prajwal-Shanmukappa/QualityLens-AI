
package com.qualitylens.backend.service;

import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.TesseractException;
import net.sourceforge.tess4j.Word;
import net.sourceforge.tess4j.ITessAPI;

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
    private static final int LINE_TOLERANCE = 30;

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
            tesseract.setPageSegMode(6);

            PDFRenderer renderer = new PDFRenderer(document);

            StringBuilder ocrText = new StringBuilder();
            StringBuilder tableText = new StringBuilder();

            for (int page = 0; page < pageCount; page++) {

                BufferedImage image =
                        renderer.renderImageWithDPI(
                                page,
                                OCR_DPI,
                                ImageType.GRAY);

                try {
                    String pageText = tesseract.doOCR(image);

                    System.out.println(
                            "========== OCR PAGE "
                                    + (page + 1) + " ==========");

                    System.out.println(pageText);

                    ocrText.append("PAGE ")
                            .append(page + 1)
                            .append("\n")
                            .append(pageText)
                            .append("\n");

                    // Extract words with their positions.
                    List<Word> words = tesseract.getWords(
                            image,
                            ITessAPI.TessPageIteratorLevel.RIL_WORD
                    );

                    String structuredTable =
                            extractTableRows(words, image.getWidth());

                    tableText.append(structuredTable);

                } catch (TesseractException e) {

                    throw new IOException(
                            "OCR failed on page "
                                    + (page + 1) + ": "
                                    + e.getMessage(),
                            e);

                } finally {
                    image.flush();
                }
            }

            StringBuilder combinedText = new StringBuilder();

            if (embeddedText != null
                    && !embeddedText.trim().isEmpty()) {

                combinedText.append("EMBEDDED PDF TEXT:\n")
                        .append(embeddedText.trim())
                        .append("\n\n");
            }

            combinedText.append("OCR EXTRACTED TEXT:\n")
                    .append(ocrText.toString());

            if (tableText.length() > 0) {
                combinedText.append(
                        "\nSTRUCTURED TABLE DATA:\n")
                        .append(tableText);
            }

            String result = combinedText.toString().trim();

            if (result.isEmpty()) {
                throw new IOException(
                        "No readable text found in the PDF.");
            }

            System.out.println(
                    "========== STRUCTURED TABLE ==========");

            System.out.println(tableText);

            return new ExtractionResult(
                    result,
                    pageCount,
                    "PDF_TEXT_AND_POSITION_OCR"
            );
        }
    }

    private String extractTableRows(
            List<Word> words,
            int imageWidth) {

        List<Word> sortedWords = new ArrayList<>(words);

        sortedWords.sort(
                Comparator.comparingInt(
                        word -> word.getBoundingBox().y)
        );

        List<List<Word>> lines = new ArrayList<>();

        for (Word word : sortedWords) {

            Rectangle box = word.getBoundingBox();

            if (box == null) {
                continue;
            }

            int centerY = box.y + box.height / 2;

            List<Word> matchingLine = null;

            for (List<Word> line : lines) {

                Rectangle firstBox =
                        line.get(0).getBoundingBox();

                int firstCenterY =
                        firstBox.y + firstBox.height / 2;

                if (Math.abs(centerY - firstCenterY)
                        <= LINE_TOLERANCE) {

                    matchingLine = line;
                    break;
                }
            }

            if (matchingLine == null) {
                matchingLine = new ArrayList<>();
                lines.add(matchingLine);
            }

            matchingLine.add(word);
        }

        StringBuilder output = new StringBuilder();

        boolean tableStarted = false;

        for (List<Word> line : lines) {

            line.sort(
                    Comparator.comparingInt(
                            word -> word.getBoundingBox().x)
            );

            StringBuilder test = new StringBuilder();
            StringBuilder specification = new StringBuilder();
            StringBuilder result = new StringBuilder();
            StringBuilder unit = new StringBuilder();

            boolean headerFound = false;

            for (Word word : line) {

                String value = word.getText().trim();

                if (value.isEmpty()) {
                    continue;
                }

                String lower = value.toLowerCase();

                if (lower.equals("declaration")) {
                    tableStarted = false;
                    break;
                }

                if (lower.equals("test")
                        || lower.equals("specification")
                        || lower.equals("result")
                        || lower.equals("unit")) {

                    headerFound = true;
                }
            }

            if (headerFound) {
                tableStarted = true;
                output.append(
                        "Test | Specification | Result | Unit\n");
                continue;
            }

            if (!tableStarted) {
                continue;
            }

            for (Word word : line) {

                Rectangle box = word.getBoundingBox();

                if (box == null) {
                    continue;
                }

                String value = word.getText().trim();

                if (value.isEmpty()) {
                    continue;
                }

                int centerX = box.x + box.width / 2;

                double relativeX =
                        (double) centerX / imageWidth;

                if (relativeX < 0.32) {
                    appendWord(test, value);

                } else if (relativeX < 0.59) {
                    appendWord(specification, value);

                } else if (relativeX < 0.75) {
                    appendWord(result, value);

                } else {
                    appendWord(unit, value);
                }
            }

            if (test.length() > 0
                    || specification.length() > 0
                    || result.length() > 0) {

                output.append(test).append(" | ")
                        .append(specification).append(" | ")
                        .append(result).append(" | ")
                        .append(unit).append("\n");
            }
        }

        return output.toString();
    }

    private void appendWord(
            StringBuilder builder,
            String word) {

        if (builder.length() > 0) {
            builder.append(" ");
        }

        builder.append(word);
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
