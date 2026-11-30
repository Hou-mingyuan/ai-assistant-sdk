package com.aiassistant.service;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Shared file types for upload validation and text extraction. */
public enum UploadedFileType {
    TXT(".txt", true, "text/plain"),
    MD(".md", true, "text/markdown", "text/x-markdown"),
    MARKDOWN(".markdown", true, "text/markdown", "text/x-markdown"),
    CSV(".csv", true, "text/csv", "application/csv", "application/vnd.ms-excel"),
    TSV(".tsv", true, "text/tab-separated-values"),
    LOG(".log", true, "text/x-log"),
    JSON(".json", true, "application/json", "text/json"),
    XML(".xml", true, "application/xml", "text/xml"),
    HTML(".html", true, "text/html"),
    HTM(".htm", true, "text/html"),
    YML(".yml", true, "application/yaml", "application/x-yaml", "text/yaml", "text/x-yaml"),
    YAML(".yaml", true, "application/yaml", "application/x-yaml", "text/yaml", "text/x-yaml"),
    PDF(".pdf", false, "application/pdf"),
    DOCX(".docx", false, "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    DOC(".doc", false, "application/msword"),
    XLSX(".xlsx", false, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    XLS(".xls", false, "application/vnd.ms-excel");

    private final String extension;
    private final boolean text;
    private final Set<String> contentTypes;

    UploadedFileType(String extension, boolean text, String... contentTypes) {
        this.extension = extension;
        this.text = text;
        this.contentTypes = Set.of(contentTypes);
    }

    public String extension() {
        return extension;
    }

    public boolean isText() {
        return text;
    }

    public boolean acceptsContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) return true;
        String normalized = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        // Browsers may omit MIME types or use a generic binary type for local files.
        // PDF/Office still pass signature checks in FileParserService before parsing.
        return normalized.isEmpty()
                || normalized.equals("application/octet-stream")
                || (text && normalized.equals("text/plain"))
                || contentTypes.contains(normalized);
    }

    public static UploadedFileType fromFilename(String filename) {
        if (filename == null) return null;
        int dot = filename.lastIndexOf('.');
        if (dot < 0) return null;
        String extension = filename.substring(dot).toLowerCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(type -> type.extension.equals(extension))
                .findFirst()
                .orElse(null);
    }

    public static String supportedExtensions() {
        return Arrays.stream(values())
                .map(type -> type.extension.substring(1))
                .collect(Collectors.joining(", "));
    }
}
