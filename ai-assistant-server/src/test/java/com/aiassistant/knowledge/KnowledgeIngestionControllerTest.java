package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.aiassistant.config.AiAssistantAuthFilter;
import com.aiassistant.service.FileParserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.Principal;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class KnowledgeIngestionControllerTest {
    @TempDir Path directory;
    private static final String BASE = "/ai-assistant/knowledge/ingestions";
    private static final Principal ALICE = () -> "alice";
    private final ObjectMapper mapper = new ObjectMapper();
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch parsing = new CountDownLatch(1);
    private KnowledgeIngestionService jobs;
    private MockMvc mvc;

    @BeforeEach
    void setup() throws Exception {
        var properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        var parser = mock(FileParserService.class);
        when(parser.extractDocument(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            parsing.countDown();
                            release.await(5, TimeUnit.SECONDS);
                            return KnowledgeStructuredFixtures.plain("PRIVATE-991 protected data");
                        });
        var knowledge =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, mapper), parser);
        jobs = new KnowledgeIngestionService(properties, knowledge);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new KnowledgeIngestionController(
                                        jobs, KnowledgeIdentityResolver.authenticatedPrincipal()))
                        .build();
    }

    @AfterEach
    void close() {
        release.countDown();
        jobs.close();
    }

    private MockMultipartFile file(String text) {
        return new MockMultipartFile(
                "file", "private.txt", "text/plain", text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void authenticationIsRecheckedForSubmitListReadAndCancel() throws Exception {
        mvc.perform(multipart(BASE).file(file("source")).header("X-User-Id", "alice"))
                .andExpect(status().isUnauthorized());
        var submitted =
                mvc.perform(
                                multipart(BASE)
                                        .file(file("source"))
                                        .principal(ALICE)
                                        .header("Idempotency-Key", "request-1"))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.state").value("queued"))
                        .andExpect(jsonPath("$.document").isEmpty())
                        .andReturn();
        String id =
                mapper.readTree(submitted.getResponse().getContentAsByteArray())
                        .path("id")
                        .asText();
        assertTrue(parsing.await(5, TimeUnit.SECONDS));
        mvc.perform(get(BASE)).andExpect(status().isUnauthorized());
        mvc.perform(get(BASE + "/" + id).header("X-User-Id", "alice"))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete(BASE + "/" + id).header("X-User-Id", "alice"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(BASE + "/" + id).principal(ALICE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("parsing"));
        mvc.perform(delete(BASE + "/" + id).principal(ALICE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("cancelled"));
        mvc.perform(delete(BASE + "/" + id).principal(ALICE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("cancelled"));
    }

    @Test
    void verifiedTenantAndUserOwnPollingAndCancellationRegardlessOfSpoofedHeaders()
            throws Exception {
        var submitted =
                mvc.perform(
                                multipart(BASE)
                                        .file(file("source"))
                                        .principal(ALICE)
                                        .requestAttr(
                                                AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE,
                                                "tenant-a"))
                        .andExpect(status().isAccepted())
                        .andReturn();
        String id =
                mapper.readTree(submitted.getResponse().getContentAsByteArray())
                        .path("id")
                        .asText();
        mvc.perform(
                        get(BASE + "/" + id)
                                .principal(() -> "bob")
                                .requestAttr(
                                        AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, "tenant-a")
                                .header("X-User-Id", "alice"))
                .andExpect(status().isNotFound());
        mvc.perform(
                        delete(BASE + "/" + id)
                                .principal(ALICE)
                                .requestAttr(
                                        AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, "tenant-b")
                                .header("X-Tenant-Id", "tenant-a"))
                .andExpect(status().isNotFound());
        mvc.perform(
                        get(BASE)
                                .principal(ALICE)
                                .requestAttr(
                                        AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE,
                                        "tenant-b"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        mvc.perform(get(BASE + "/" + id).principal(ALICE).header("X-Tenant-Id", "tenant-a"))
                .andExpect(status().isForbidden());
        mvc.perform(get(BASE + "/invalid").principal(ALICE)).andExpect(status().isBadRequest());
    }

    @Test
    void publicIdempotencyContractReturnsExistingJobAndRejectsChangedUpload() throws Exception {
        var first =
                mvc.perform(
                                multipart(BASE)
                                        .file(file("same"))
                                        .principal(ALICE)
                                        .header("Idempotency-Key", "http-request"))
                        .andExpect(status().isAccepted())
                        .andReturn();
        String id =
                mapper.readTree(first.getResponse().getContentAsByteArray()).path("id").asText();
        mvc.perform(
                        multipart(BASE)
                                .file(file("same"))
                                .principal(ALICE)
                                .header("Idempotency-Key", "http-request"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").value(id));
        mvc.perform(
                        multipart(BASE)
                                .file(file("changed"))
                                .principal(ALICE)
                                .header("Idempotency-Key", "http-request"))
                .andExpect(status().isConflict());
        mvc.perform(
                        multipart(BASE)
                                .file(file("same"))
                                .principal(ALICE)
                                .header("Idempotency-Key", "bad key"))
                .andExpect(status().isBadRequest());
    }
}
