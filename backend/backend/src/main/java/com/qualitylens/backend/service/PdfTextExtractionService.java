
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
import java.util.*;

@Service
public class PdfTextExtractionService {

    private static final int OCR_DPI = 400;
    private static final int MAX_OCR_PAGES = 20;

    private static final String TESSDATA_PATH =
            "/usr/share/tesseract-ocr/5/tessdata";

    public ExtractionResult extract(MultipartFile file)
            throws IOException {

        try (PDDocument document =
                     PDDocument.load(file.getInputStream())) {

            int pageCount = document.getNumberOfPages();

            if (pageCount == 0 || pageCount > MAX_OCR_PAGES) {
                throw new IOException(
                        "PDF must contain between 1 and "
                                + MAX_OCR_PAGES + " pages."
                );
            }

            String embedded =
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
                                page, OCR_DPI, ImageType.GRAY
                        );

                try {
                    // OCR using PSM 6
                    tesseract.setPageSegMode(6);
                    String psm6 = tesseract.doOCR(image);

                    // OCR using PSM 4
                    tesseract.setPageSegMode(4);
                    String psm4 = tesseract.doOCR(image);

                    // OCR using PSM 11
                    tesseract.setPageSegMode(11);
                    String psm11 = tesseract.doOCR(image);

                    // Coordinate-based OCR
                    List<Word> words = tesseract.getWords(
                            image,
                            ITessAPI.TessPageIteratorLevel.RIL_WORD
                    );

                    String coordinate = reconstructRows(words);

                    allOcr.append("\n===== PAGE ")
                            .append(page + 1)
                            .append(" PSM6 =====\n")
                            .append(safe(psm6));

                    allOcr.append("\n===== PAGE ")
                            .append(page + 1)
                            .append(" PSM4 =====\n")
                            .append(safe(psm4));

                    allOcr.append("\n===== PAGE ")
                            .append(page + 1)
                            .append(" PSM11 =====\n")
                            .append(safe(psm11));

                    allOcr.append("\n===== PAGE ")
                            .append(page + 1)
                            .append(" COORDINATE =====\n")
                            .append(safe(coordinate));

                } catch (TesseractException e) {
                    throw new IOException(
                            "OCR failed on page " + (page + 1),
                            e
                    );
                } finally {
                    image.flush();
                }
            }

            String result =
                    "EMBEDDED TEXT:\n" + safe(embedded)
                    + "\n\nALL OCR METHODS:\n" + allOcr;

            if (result.trim().isEmpty()) {
                throw new IOException(
                        "No readable text found in PDF."
                );
            }

            System.out.println(
                    "========== FINAL EXTRACTED TEXT =========="
            );
            System.out.println(result);
            System.out.println(
                    "========== END FINAL EXTRACTED TEXT =========="
            );

            return new ExtractionResult(
                    result, pageCount, "MULTI_METHOD_OCR"
            );
        }
    }

    private String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private String reconstructRows(List<Word> words) {

        if (words == null || words.isEmpty()) {
            return "";
        }

        List<WordPosition> positions = new ArrayList<>();

        for (Word word : words) {

            if (word == null || word.getText() == null
                    || word.getBoundingBox() == null
                    || word.getText().trim().isEmpty()) {
                continue;
            }

            Rectangle b = word.getBoundingBox();

            positions.add(new WordPosition(
                    word.getText().trim(),
                    b.x, b.y, b.height
            ));
        }

        positions.sort(
                Comparator.comparingInt(WordPosition::centerY)
                        .thenComparingInt(w -> w.x)
        );

        List<List<WordPosition>> rows = new ArrayList<>();

        for (WordPosition word : positions) {

            List<WordPosition> target = null;

            for (List<WordPosition> row : rows) {

                int average = (int) row.stream()
                        .mapToInt(WordPosition::centerY)
                        .average().orElse(0);

                if (Math.abs(word.centerY() - average)
                        <= Math.max(10, word.height / 2)) {

                    target = row;
                    break;
                }
            }

            if (target == null) {
                target = new ArrayList<>();
                rows.add(target);
            }

            target.add(word);
        }

        rows.sort(Comparator.comparingInt(
                row -> (int) row.stream()
                        .mapToInt(WordPosition::centerY)
                        .average().orElse(0)
        ));

        StringBuilder output = new StringBuilder();

        for (List<WordPosition> row : rows) {

            row.sort(Comparator.comparingInt(w -> w.x));

            for (WordPosition word : row) {
                output.append(word.text).append(" ");
            }

            output.append("\n");
        }

        return output.toString().trim();
    }

    private static class WordPosition {

        final String text;
        final int x;
        final int y;
        final int height;

        WordPosition(String text, int x, int y, int height) {
            this.text = text;
            this.x = x;
            this.y = y;
            this.height = height;
        }

        int centerY() {
            return y + height / 2;
        }
    }

    public static class ExtractionResult {

        private final String text;
        private final int pageCount;
        private final String method;

        public ExtractionResult(
                String text, int pageCount, String method) {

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
