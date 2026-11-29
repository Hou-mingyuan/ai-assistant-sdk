package com.aiassistant.controller;

import com.aiassistant.model.ChatResponse;
import com.aiassistant.service.FileParserService;
import com.aiassistant.service.LlmService;
import com.aiassistant.stats.UsageStats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 文件上传端点：接收 PDF/Word/Excel/CSV 等文件，提取纯文本后调用 LLM 进行摘要或翻译。 文件大小上限由 {@link FileParserService} 内 10MB
 * 硬限控制。
 */
@RestController
@RequestMapping("${ai-assistant.context-path:/ai-assistant}")
public class FileUploadController {

    private static final Logger log = LoggerFactory.getLogger(FileUploadController.class);
    private static final long MAX_FILE_SIZE = 10 * 1024 * 1024;

    private static final java.util.Map<String, java.util.Set<String>> ALLOWED_TYPES_BY_EXTENSION =
            java.util.Map.of(
                    ".pdf", java.util.Set.of("application/pdf"),
                    ".docx",
                            java.util.Set.of(
                                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
                    ".xlsx",
                            java.util.Set.of(
                                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
                    ".doc", java.util.Set.of("application/msword"),
                    ".xls", java.util.Set.of("application/vnd.ms-excel"),
                    ".csv", java.util.Set.of("text/csv", "text/plain", "application/vnd.ms-excel"),
                    ".txt", java.util.Set.of("text/plain"),
                    ".md",
                            java.util.Set.of(
                                    "text/markdown", "text/plain", "application/octet-stream"));

    private final FileParserService fileParserService;
    private final LlmService llmService;
    private final UsageStats usageStats;
    private final com.aiassistant.service.llm.UpstreamConfigResolver upstreamConfigResolver;

    public FileUploadController(
            FileParserService fileParserService, LlmService llmService, UsageStats usageStats) {
        this(
                fileParserService,
                llmService,
                usageStats,
                new com.aiassistant.service.llm.UpstreamConfigResolver(null));
    }

    public FileUploadController(
            FileParserService fileParserService,
            LlmService llmService,
            UsageStats usageStats,
            com.aiassistant.service.llm.UpstreamConfigResolver upstreamConfigResolver) {
        this.fileParserService = fileParserService;
        this.llmService = llmService;
        this.usageStats = usageStats;
        this.upstreamConfigResolver =
                upstreamConfigResolver != null
                        ? upstreamConfigResolver
                        : new com.aiassistant.service.llm.UpstreamConfigResolver(null);
    }

    private String validateFileType(MultipartFile file) {
        if (file == null || file.isEmpty()) return "File is empty";
        if (file.getSize() > MAX_FILE_SIZE) return "File size exceeds 10MB limit";

        String name = file.getOriginalFilename();
        String ext = extensionOf(name);
        java.util.Set<String> allowedTypes = ALLOWED_TYPES_BY_EXTENSION.get(ext);
        if (allowedTypes == null) {
            return "Unsupported file extension. Allowed: pdf, docx, xlsx, doc, xls, csv, txt, md";
        }

        String contentType = normalizeContentType(file.getContentType());
        if (contentType != null && !allowedTypes.contains(contentType)) {
            return "File content type does not match extension";
        }
        return null;
    }

    private String extensionOf(String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot).toLowerCase(java.util.Locale.ROOT) : "";
    }

    private String normalizeContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return null;
        }
        int semicolon = contentType.indexOf(';');
        String normalized = semicolon >= 0 ? contentType.substring(0, semicolon) : contentType;
        normalized = normalized.trim().toLowerCase(java.util.Locale.ROOT);
        return normalized.isBlank() ? null : normalized;
    }

    public ResponseEntity<ChatResponse> summarizeFile(MultipartFile file) {
        return summarizeFile(file, null, null, null);
    }

    public ResponseEntity<ChatResponse> summarizeFile(
            MultipartFile file, String question, String model) {
        return summarizeFile(file, question, model, null);
    }

    @PostMapping("/file/summarize")
    public ResponseEntity<ChatResponse> summarizeFile(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "question", required = false) String question,
            @RequestParam(value = "model", required = false) String model,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        com.aiassistant.service.llm.UpstreamTarget upstream = null;
        try {
            String typeError = validateFileType(file);
            if (typeError != null) {
                return ResponseEntity.badRequest().body(ChatResponse.fail(typeError));
            }
            upstream = upstreamConfigResolver.resolveOptional(httpRequest, model);
            String text = fileParserService.extractText(file);
            String trimmedQuestion = question != null ? question.trim() : "";
            String result;
            if (!trimmedQuestion.isEmpty()) {
                String safeName =
                        file.getOriginalFilename() != null && !file.getOriginalFilename().isBlank()
                                ? file.getOriginalFilename()
                                : "uploaded-file";
                String prompt =
                        "请严格基于以下上传文件《"
                                + safeName
                                + "》的内容回答用户问题。\n\n问题："
                                + trimmedQuestion
                                + "\n\n文件内容：\n"
                                + text;
                if (upstream != null) {
                    result =
                            llmService.chatWithUpstream(
                                    prompt,
                                    java.util.Collections.emptyList(),
                                    null,
                                    upstream,
                                    null,
                                    null,
                                    null);
                } else {
                    result =
                            llmService.chat(
                                    prompt,
                                    java.util.Collections.emptyList(),
                                    null,
                                    model,
                                    (String) null);
                }
                usageStats.recordCall("file_qa");
            } else {
                result =
                        upstream != null
                                ? llmService.summarizeWithUpstream(text, upstream)
                                : llmService.summarize(text, model);
                usageStats.recordCall("file_summarize");
            }
            return ResponseEntity.ok(ChatResponse.ok(result));
        } catch (com.aiassistant.service.llm.UpstreamConfigResolver.InvalidUpstreamException e) {
            usageStats.recordError();
            return ResponseEntity.status(e.getStatusCode())
                    .body(ChatResponse.fail(e.getErrorCode(), e.getMessage()));
        } catch (IllegalArgumentException e) {
            usageStats.recordError();
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ChatResponse.fail(e.getMessage()));
        } catch (IllegalStateException e) {
            usageStats.recordError();
            log.warn("File summarize upstream failed: {}", e.getMessage());
            String errorMsg =
                    upstream != null && e.getMessage() != null && !e.getMessage().isBlank()
                            ? e.getMessage()
                            : "File processing failed. Check server logs for details.";
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ChatResponse.fail("UPSTREAM_ERROR", errorMsg));
        } catch (Exception e) {
            usageStats.recordError();
            log.warn("File summarize failed", e);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(
                            ChatResponse.fail(
                                    "File processing failed. Check server logs for details."));
        }
    }

    public ResponseEntity<ChatResponse> translateFile(MultipartFile file, String targetLang) {
        return translateFile(file, targetLang, null, null);
    }

    @PostMapping("/file/translate")
    public ResponseEntity<ChatResponse> translateFile(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "targetLang", defaultValue = "zh") String targetLang,
            @RequestParam(value = "model", required = false) String model,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        com.aiassistant.service.llm.UpstreamTarget upstream = null;
        try {
            String typeError = validateFileType(file);
            if (typeError != null) {
                return ResponseEntity.badRequest().body(ChatResponse.fail(typeError));
            }
            upstream = upstreamConfigResolver.resolveOptional(httpRequest, model);
            String text = fileParserService.extractText(file);
            String result =
                    upstream != null
                            ? llmService.translateWithUpstream(text, targetLang, upstream)
                            : llmService.translate(text, targetLang, model);
            usageStats.recordCall("file_translate");
            return ResponseEntity.ok(ChatResponse.ok(result));
        } catch (com.aiassistant.service.llm.UpstreamConfigResolver.InvalidUpstreamException e) {
            usageStats.recordError();
            return ResponseEntity.status(e.getStatusCode())
                    .body(ChatResponse.fail(e.getErrorCode(), e.getMessage()));
        } catch (IllegalArgumentException e) {
            usageStats.recordError();
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ChatResponse.fail(e.getMessage()));
        } catch (IllegalStateException e) {
            usageStats.recordError();
            log.warn("File translate upstream failed: {}", e.getMessage());
            String errorMsg =
                    upstream != null && e.getMessage() != null && !e.getMessage().isBlank()
                            ? e.getMessage()
                            : "File processing failed. Check server logs for details.";
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ChatResponse.fail("UPSTREAM_ERROR", errorMsg));
        } catch (Exception e) {
            usageStats.recordError();
            log.warn("File translate failed", e);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(
                            ChatResponse.fail(
                                    "File processing failed. Check server logs for details."));
        }
    }
}
