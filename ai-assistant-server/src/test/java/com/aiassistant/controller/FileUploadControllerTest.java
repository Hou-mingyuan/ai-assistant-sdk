package com.aiassistant.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.aiassistant.service.FileParserService;
import com.aiassistant.service.LlmService;
import com.aiassistant.service.llm.UpstreamConfigResolver;
import com.aiassistant.stats.UsageStats;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

class FileUploadControllerTest {

    @ParameterizedTest
    @CsvSource({
        "txt,text/plain",
        "md,text/markdown",
        "markdown,text/x-markdown",
        "csv,text/csv",
        "csv,application/vnd.ms-excel",
        "csv,application/csv",
        "tsv,text/tab-separated-values",
        "log,text/x-log",
        "json,application/json",
        "json,text/json",
        "xml,application/xml",
        "xml,text/xml",
        "html,text/html",
        "htm,text/html",
        "yaml,application/yaml",
        "yml,application/x-yaml",
        "yaml,text/yaml",
        "yml,text/x-yaml"
    })
    void acceptsTextMimeAliasesAndExtractsContent(String extension, String mime) {
        LlmService llm = mock(LlmService.class);
        when(llm.summarize("上传测试", null)).thenReturn("summary");
        FileUploadController controller =
                new FileUploadController(new FileParserService(), llm, new UsageStats());
        MockMultipartFile file =
                new MockMultipartFile(
                        "file",
                        "notes." + extension,
                        mime + "; charset=utf-8",
                        "上传测试".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        var response = controller.summarizeFile(file);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("summary", response.getBody().getResult());
    }

    @ParameterizedTest
    @CsvSource({"pdf", "docx", "doc", "xlsx", "xls"})
    void genericMimeDoesNotBypassBinarySignatureValidation(String extension) {
        LlmService llm = mock(LlmService.class);
        FileUploadController controller =
                new FileUploadController(new FileParserService(), llm, new UsageStats());
        var file =
                new MockMultipartFile(
                        "file",
                        "fake." + extension,
                        "application/octet-stream",
                        "not a document".getBytes());

        var response = controller.summarizeFile(file);

        assertEquals(400, response.getStatusCode().value());
        assertTrue(response.getBody().getError().contains("valid"));
        verifyNoInteractions(llm);
    }

    @Test
    void summarizeRejectsEmptyFile() {
        FileParserService parser = mock(FileParserService.class);
        LlmService llm = mock(LlmService.class);
        FileUploadController controller = new FileUploadController(parser, llm, new UsageStats());
        MockMultipartFile file =
                new MockMultipartFile("file", "notes.txt", "text/plain", new byte[0]);

        var response = controller.summarizeFile(file);

        assertEquals(400, response.getStatusCode().value());
        assertTrue(response.getBody().getError().contains("empty"));
        verifyNoInteractions(parser, llm);
    }

    @Test
    void summarizeRejectsFileLargerThanTenMegabytes() {
        FileParserService parser = mock(FileParserService.class);
        LlmService llm = mock(LlmService.class);
        FileUploadController controller = new FileUploadController(parser, llm, new UsageStats());
        MultipartFile file = mock(MultipartFile.class);
        when(file.isEmpty()).thenReturn(false);
        when(file.getSize()).thenReturn(10L * 1024 * 1024 + 1);

        var response = controller.summarizeFile(file);

        assertEquals(400, response.getStatusCode().value());
        assertTrue(response.getBody().getError().contains("10MB"));
        verifyNoInteractions(parser, llm);
    }

    @Test
    void summarizeRejectsContentTypeExtensionMismatch() {
        FileParserService parser = mock(FileParserService.class);
        LlmService llm = mock(LlmService.class);
        FileUploadController controller = new FileUploadController(parser, llm, new UsageStats());
        MockMultipartFile file =
                new MockMultipartFile(
                        "file", "report.pdf", "application/x-msdownload", "%PDF".getBytes());

        var response = controller.summarizeFile(file);

        assertEquals(400, response.getStatusCode().value());
        assertTrue(response.getBody().getError().contains("content type"));
        verifyNoInteractions(parser, llm);
    }

    @Test
    void summarizeRejectsUnsupportedExtension() {
        FileParserService parser = mock(FileParserService.class);
        LlmService llm = mock(LlmService.class);
        FileUploadController controller = new FileUploadController(parser, llm, new UsageStats());
        MockMultipartFile file =
                new MockMultipartFile("file", "run.exe", "application/pdf", "%PDF".getBytes());

        var response = controller.summarizeFile(file);

        assertEquals(400, response.getStatusCode().value());
        assertTrue(response.getBody().getError().contains("Unsupported file extension"));
        verifyNoInteractions(parser, llm);
    }

    @Test
    void summarizeAcceptsMatchingTextFile() throws Exception {
        FileParserService parser = mock(FileParserService.class);
        LlmService llm = mock(LlmService.class);
        FileUploadController controller = new FileUploadController(parser, llm, new UsageStats());
        MockMultipartFile file =
                new MockMultipartFile(
                        "file", "notes.txt", "text/plain; charset=utf-8", "hello".getBytes());
        when(parser.extractText(any())).thenReturn("hello");
        when(llm.summarize("hello", null)).thenReturn("summary");

        var response = controller.summarizeFile(file);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("summary", response.getBody().getResult());
    }

    @Test
    void summarizeAnswersQuestionWhenQuestionParamProvided() throws Exception {
        FileParserService parser = mock(FileParserService.class);
        LlmService llm = mock(LlmService.class);
        FileUploadController controller = new FileUploadController(parser, llm, new UsageStats());
        MockMultipartFile file =
                new MockMultipartFile(
                        "file",
                        "contract.txt",
                        "text/plain; charset=utf-8",
                        "penalty=500".getBytes());
        when(parser.extractText(any())).thenReturn("penalty=500");
        when(llm.chat(any(), any(), any(), any(), (String) any()))
                .thenReturn("The penalty is 500.");

        var response = controller.summarizeFile(file, "What is the penalty?", "gpt-4o-mini");

        assertEquals(200, response.getStatusCode().value());
        assertEquals("The penalty is 500.", response.getBody().getResult());
    }

    @Test
    void summarizePdfUsesClientModelWithoutServerConfiguration() throws Exception {
        String baseUrl = "https://deepseek.test/v1";
        com.aiassistant.config.AiAssistantProperties props =
                new com.aiassistant.config.AiAssistantProperties();
        FileParserService parser = mock(FileParserService.class);
        LlmService llm = mock(LlmService.class);
        FileUploadController controller =
                new FileUploadController(
                        parser,
                        llm,
                        new UsageStats(),
                        new UpstreamConfigResolver(
                                props, uri -> assertEquals(baseUrl, uri.toString())));

        MockMultipartFile pdf =
                new MockMultipartFile(
                        "file", "report.pdf", "application/pdf", "%PDF-1.4\nhello".getBytes());
        org.springframework.mock.web.MockHttpServletRequest httpReq =
                new org.springframework.mock.web.MockHttpServletRequest();
        httpReq.addHeader(
                com.aiassistant.service.llm.UpstreamConfigResolver.HEADER_PROTOCOL, "openai");
        httpReq.addHeader(UpstreamConfigResolver.HEADER_BASE_URL, baseUrl);
        httpReq.addHeader(
                com.aiassistant.service.llm.UpstreamConfigResolver.HEADER_API_KEY, "sk-user");
        httpReq.addHeader(
                com.aiassistant.service.llm.UpstreamConfigResolver.HEADER_MODEL, "deepseek-chat");

        when(parser.extractText(any())).thenReturn("Annual revenue grew 28%.");
        when(llm.chatWithUpstream(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn("Revenue grew 28% per the PDF.");

        var response = controller.summarizeFile(pdf, "Summarize growth", null, httpReq);
        assertEquals(200, response.getStatusCode().value());
        assertEquals("Revenue grew 28% per the PDF.", response.getBody().getResult());
    }

    @Test
    void summarizeRejectsIncompleteClientModelBeforeParsingFile() {
        com.aiassistant.config.AiAssistantProperties props =
                new com.aiassistant.config.AiAssistantProperties();
        FileParserService parser = mock(FileParserService.class);
        LlmService llm = mock(LlmService.class);
        FileUploadController controller =
                new FileUploadController(
                        parser,
                        llm,
                        new UsageStats(),
                        new com.aiassistant.service.llm.UpstreamConfigResolver(props));
        MockMultipartFile file =
                new MockMultipartFile("file", "notes.txt", "text/plain", "hello".getBytes());
        org.springframework.mock.web.MockHttpServletRequest httpReq =
                new org.springframework.mock.web.MockHttpServletRequest();
        httpReq.addHeader(
                com.aiassistant.service.llm.UpstreamConfigResolver.HEADER_PROTOCOL, "openai");

        var response = controller.summarizeFile(file, null, "gpt-4o", httpReq);
        assertEquals(400, response.getStatusCode().value());
        assertEquals("INVALID_UPSTREAM_CONFIG", response.getBody().getErrorCode());
        verifyNoInteractions(parser, llm);
    }
}
