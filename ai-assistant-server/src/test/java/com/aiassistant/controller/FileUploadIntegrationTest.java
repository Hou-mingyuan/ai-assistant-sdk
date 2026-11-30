package com.aiassistant.controller;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.aiassistant.service.FileParserService;
import com.aiassistant.service.LlmService;
import com.aiassistant.service.UploadedFileType;
import com.aiassistant.stats.UsageStats;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Exercises multipart validation and real text extraction before handing content to the LLM. */
class FileUploadIntegrationTest {
    private static final String CONTENT = "Upload verification 2026";

    record Document(String filename, String contentType, byte[] bytes, String expectedText) {
        MockMultipartFile file(String mime) {
            return new MockMultipartFile("file", filename, mime, bytes);
        }

        @Override
        public String toString() {
            return filename;
        }
    }

    static Stream<Document> documents() throws Exception {
        List<Document> files = new ArrayList<>();
        for (UploadedFileType type : UploadedFileType.values()) {
            if (type.isText()) {
                files.add(
                        new Document(
                                "notes" + type.extension(),
                                "text/plain",
                                (CONTENT + " 中文内容").getBytes(StandardCharsets.UTF_8),
                                CONTENT + " 中文内容"));
            }
        }
        try (PDDocument pdf = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(50, 700);
                content.showText(CONTENT);
                content.endText();
            }
            pdf.save(out);
            files.add(new Document("notes.pdf", "application/pdf", out.toByteArray(), CONTENT));
        }
        try (XWPFDocument docx = new XWPFDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            docx.createParagraph().createRun().setText(CONTENT);
            docx.write(out);
            files.add(
                    new Document(
                            "notes.docx",
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                            out.toByteArray(),
                            CONTENT));
        }
        try (var in = FileUploadIntegrationTest.class.getResourceAsStream("/files/simple.doc")) {
            assertNotNull(in);
            files.add(
                    new Document(
                            "notes.doc",
                            "application/msword",
                            in.readAllBytes(),
                            "This is a simple file created with Word 97-SR2."));
        }
        for (boolean modern : List.of(true, false)) {
            try (Workbook workbook = modern ? new XSSFWorkbook() : new HSSFWorkbook();
                    ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                workbook.createSheet("Data").createRow(0).createCell(0).setCellValue(CONTENT);
                workbook.write(out);
                files.add(
                        new Document(
                                modern ? "notes.xlsx" : "notes.xls",
                                modern
                                        ? "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                                        : "application/vnd.ms-excel",
                                out.toByteArray(),
                                CONTENT));
            }
        }
        return files.stream();
    }

    @ParameterizedTest(name = "summarize {0}")
    @MethodSource("documents")
    void summarizesEverySupportedFormat(Document document) throws Exception {
        assertUpload(document, document.contentType(), "/file/summarize", false);
    }

    @ParameterizedTest(name = "question {0}")
    @MethodSource("documents")
    void answersQuestionsUsingEverySupportedFormat(Document document) throws Exception {
        assertUpload(document, document.contentType(), "/file/summarize", true);
    }

    @ParameterizedTest(name = "translate {0}")
    @MethodSource("documents")
    void translatesEverySupportedFormat(Document document) throws Exception {
        assertUpload(document, document.contentType(), "/file/translate", false);
    }

    @ParameterizedTest(name = "generic MIME {0}")
    @MethodSource("documents")
    void acceptsGenericBrowserMimeAndUppercaseExtensions(Document document) throws Exception {
        Document uppercase =
                new Document(
                        document.filename().toUpperCase(Locale.ROOT),
                        document.contentType(),
                        document.bytes(),
                        document.expectedText());
        assertUpload(
                uppercase, "Application/Octet-Stream; charset=UTF-8", "/file/summarize", false);
        assertUpload(document, null, "/file/summarize", false);
        assertUpload(document, "", "/file/summarize", false);
    }

    private void assertUpload(Document document, String mime, String path, boolean question)
            throws Exception {
        LlmService llm = mock(LlmService.class);
        when(llm.summarize(any(), eq("test-model"))).thenReturn("summary");
        when(llm.translate(any(), eq("en"), eq("test-model"))).thenReturn("translation");
        when(llm.chat(any(), any(), any(), eq("test-model"), (String) isNull()))
                .thenReturn("answer");
        var mvc =
                MockMvcBuilders.standaloneSetup(
                                new FileUploadController(
                                        new FileParserService(), llm, new UsageStats()))
                        .build();
        var request =
                multipart("/ai-assistant" + path)
                        .file(document.file(mime))
                        .param("model", "test-model")
                        .param("targetLang", "en");
        if (question) request.param("question", "What does the file say?");
        mvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(
                        jsonPath("$.result")
                                .value(
                                        question
                                                ? "answer"
                                                : path.endsWith("translate")
                                                        ? "translation"
                                                        : "summary"));
        if (question) {
            verify(llm)
                    .chat(
                            contains(document.expectedText()),
                            any(),
                            any(),
                            eq("test-model"),
                            (String) isNull());
        } else if (path.endsWith("translate")) {
            verify(llm).translate(contains(document.expectedText()), eq("en"), eq("test-model"));
        } else {
            verify(llm).summarize(contains(document.expectedText()), eq("test-model"));
        }
    }
}
