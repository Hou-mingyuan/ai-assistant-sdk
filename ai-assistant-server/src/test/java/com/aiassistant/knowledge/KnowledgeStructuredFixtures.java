package com.aiassistant.knowledge;

import com.aiassistant.service.ParsedDocument;
import java.io.ByteArrayOutputStream;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.mock.web.MockMultipartFile;

final class KnowledgeStructuredFixtures {
    private KnowledgeStructuredFixtures() {}

    static ParsedDocument plain(String text) {
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        return new ParsedDocument(
                normalized,
                "test-text-v1",
                List.of(
                        new ParsedDocument.Block(
                                "text-1",
                                ParsedDocument.Kind.TEXT,
                                0,
                                normalized.length(),
                                null,
                                null,
                                null,
                                null,
                                List.of())),
                List.of());
    }

    static MockMultipartFile document(String format) throws Exception {
        if (format.equals("pdf")) return pdf(true);
        try (Workbook book = format.equals("xlsx") ? new XSSFWorkbook() : new HSSFWorkbook();
                var out = new ByteArrayOutputStream()) {
            var sheet = book.createSheet("上海费用");
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("编号");
            header.createCell(2).setCellValue("金额");
            var row = sheet.createRow(4);
            row.createCell(0).setCellValue("TAIL-LOC-77");
            row.createCell(2).setCellValue(7300);
            var tail = sheet.createRow(8);
            tail.createCell(0).setCellValue("AFTER-LOC-88");
            tail.createCell(3).setCellValue("0012");
            var second = book.createSheet("北京费用").createRow(4);
            second.createCell(0).setCellValue("OTHER-LOC-33");
            second.createCell(2).setCellValue(8100);
            book.write(out);
            return new MockMultipartFile(
                    "file", "费用." + format, "application/octet-stream", out.toByteArray());
        }
    }

    static MockMultipartFile pdf(boolean longFirstPage) throws Exception {
        try (var pdf = new PDDocument();
                var out = new ByteArrayOutputStream()) {
            for (int i = 1; i <= 3; i++) {
                var page = new PDPage();
                pdf.addPage(page);
                if (i == 2) continue;
                try (var stream = new PDPageContentStream(pdf, page)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                    stream.newLineAtOffset(30, 700);
                    stream.showText(
                            i == 3
                                    ? "TAIL-LOC-77 7300 USD."
                                    : "FIRST-LOC-11 "
                                            + (longFirstPage ? "x".repeat(230) : "111 USD."));
                    stream.endText();
                }
            }
            pdf.save(out);
            return new MockMultipartFile(
                    "file", "policy.pdf", "application/pdf", out.toByteArray());
        }
    }
}
