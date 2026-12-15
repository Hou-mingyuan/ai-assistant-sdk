package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class KnowledgePolicyControllerTest {
    private static final String BASE = "/ai-assistant/knowledge";
    @TempDir Path directory;

    private MockMultipartFile file() {
        return new MockMultipartFile(
                "file",
                "policy.txt",
                "text/plain",
                "POLICY-123 declared amount".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void multipartPolicyRoundTripsInSummaryAndSearchAndUsesExclusiveEndDate() throws Exception {
        var properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        var service =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()));
        var mvc =
                MockMvcBuilders.standaloneSetup(
                                new KnowledgeController(
                                        service,
                                        KnowledgeIdentityResolver.authenticatedPrincipal()))
                        .build();
        mvc.perform(
                        multipart(BASE + "/documents")
                                .file(file())
                                .principal(() -> "owner")
                                .param("policyKey", "travel")
                                .param("effectiveFrom", "2024-01-01")
                                .param("effectiveUntil", "2025-01-01"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.policy.key").value("travel"))
                .andExpect(jsonPath("$.policy.effectiveFrom").value("2024-01-01"));
        mvc.perform(
                        post(BASE + "/search")
                                .principal(() -> "owner")
                                .contentType("application/json")
                                .content("{\"query\":\"POLICY-123\",\"asOf\":\"2024-01-01\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evidence[0].policy.key").value("travel"));
        mvc.perform(
                        post(BASE + "/search")
                                .principal(() -> "owner")
                                .contentType("application/json")
                                .content("{\"query\":\"POLICY-123\",\"asOf\":\"2025-01-01\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evidence").isEmpty());
        mvc.perform(
                        post(BASE + "/search")
                                .principal(() -> "owner")
                                .contentType("application/json")
                                .content("{\"query\":\"POLICY-123\",\"asOf\":\"2024-02-30\"}"))
                .andExpect(status().isBadRequest());
    }

    static Stream<Arguments> invalidMetadata() {
        return Stream.of(
                Arguments.of(null, "2024-01-01", null),
                Arguments.of("travel", null, null),
                Arguments.of("travel", "2024-02-30", null),
                Arguments.of("travel", "2024-01-01", "2024-01-01"),
                Arguments.of("travel", "2025-01-01", "2024-01-01"),
                Arguments.of(" ", "2024-01-01", null),
                Arguments.of(null, null, "2025-01-01"));
    }

    private MockMultipartHttpServletRequestBuilder upload(
            String path, String key, String from, String until) {
        var request = multipart(path).file(file());
        request.principal(() -> "owner");
        if (key != null) request.param("policyKey", key);
        if (from != null) request.param("effectiveFrom", from);
        if (until != null) request.param("effectiveUntil", until);
        return request;
    }

    @ParameterizedTest
    @MethodSource("invalidMetadata")
    void invalidSyncMetadataIsRejectedBeforeServiceParsing(String key, String from, String until)
            throws Exception {
        var service = mock(KnowledgeService.class);
        var mvc =
                MockMvcBuilders.standaloneSetup(
                                new KnowledgeController(
                                        service,
                                        KnowledgeIdentityResolver.authenticatedPrincipal()))
                        .build();
        mvc.perform(upload(BASE + "/documents", key, from, until))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @MethodSource("invalidMetadata")
    void invalidAsyncMetadataIsRejectedBeforeQueueAdmission(String key, String from, String until)
            throws Exception {
        var service = mock(KnowledgeIngestionService.class);
        var mvc =
                MockMvcBuilders.standaloneSetup(
                                new KnowledgeIngestionController(
                                        service,
                                        KnowledgeIdentityResolver.authenticatedPrincipal()))
                        .build();
        mvc.perform(upload(BASE + "/ingestions", key, from, until))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @EnumSource(KnowledgePolicy.Audience.class)
    void declaredAudienceRoundTripsInSyncSourcesAndReachesAsyncAdmission(
            KnowledgePolicy.Audience audience) throws Exception {
        var properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        var service =
                new KnowledgeService(
                        properties, new FileKnowledgeStore(properties, new ObjectMapper()));
        var mvc =
                MockMvcBuilders.standaloneSetup(
                                new KnowledgeController(
                                        service,
                                        KnowledgeIdentityResolver.authenticatedPrincipal()))
                        .build();
        mvc.perform(
                        upload(BASE + "/documents", "travel", "2025-01-01", null)
                                .param("policyAudience", audience.value()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.policy.audience").value(audience.value()));
        mvc.perform(
                        post(BASE + "/search")
                                .principal(() -> "owner")
                                .contentType("application/json")
                                .content("{\"query\":\"POLICY-123\",\"asOf\":\"2025-06-01\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evidence[0].policy.audience").value(audience.value()));
        var jobs = mock(KnowledgeIngestionService.class);
        var async =
                MockMvcBuilders.standaloneSetup(
                                new KnowledgeIngestionController(
                                        jobs, KnowledgeIdentityResolver.authenticatedPrincipal()))
                        .build();
        async.perform(
                        upload(BASE + "/ingestions", "travel", "2025-01-01", null)
                                .param("policyAudience", audience.value()))
                .andExpect(status().isAccepted());
        verify(jobs)
                .submit(
                        any(),
                        eq("default"),
                        any(),
                        isNull(),
                        isNull(),
                        eq(new KnowledgePolicy("travel", "2025-01-01", null, audience)));
    }

    static Stream<Arguments> invalidAudienceMetadata() {
        return Stream.concat(
                Stream.of(
                                "",
                                " ",
                                "PROBATION",
                                "Permanent",
                                " probation",
                                "permanent ",
                                "intern",
                                "all\n",
                                "all\u0000",
                                "all".repeat(100))
                        .map(audience -> Arguments.of("travel", "2025-01-01", null, audience)),
                Stream.of(
                        Arguments.of(null, null, null, "probation"),
                        Arguments.of("travel", null, null, "permanent"),
                        Arguments.of(null, "2025-01-01", null, "all"),
                        Arguments.of("travel", "2025-02-30", null, "all")));
    }

    @ParameterizedTest
    @MethodSource("invalidAudienceMetadata")
    void invalidSyncAudienceIsRejectedBeforeDocumentParsing(
            String key, String from, String until, String audience) throws Exception {
        var service = mock(KnowledgeService.class);
        var mvc =
                MockMvcBuilders.standaloneSetup(
                                new KnowledgeController(
                                        service,
                                        KnowledgeIdentityResolver.authenticatedPrincipal()))
                        .build();
        mvc.perform(upload(BASE + "/documents", key, from, until).param("policyAudience", audience))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @MethodSource("invalidAudienceMetadata")
    void invalidAsyncAudienceIsRejectedBeforeQueueAdmission(
            String key, String from, String until, String audience) throws Exception {
        var service = mock(KnowledgeIngestionService.class);
        var mvc =
                MockMvcBuilders.standaloneSetup(
                                new KnowledgeIngestionController(
                                        service,
                                        KnowledgeIdentityResolver.authenticatedPrincipal()))
                        .build();
        mvc.perform(
                        upload(BASE + "/ingestions", key, from, until)
                                .param("policyAudience", audience))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void bothLegacyJavaControllerOverloadsKeepAudienceUnspecified() {
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(() -> "owner");
        var input = file();
        var service = mock(KnowledgeService.class);
        var sync =
                new KnowledgeController(
                        service, KnowledgeIdentityResolver.authenticatedPrincipal());
        sync.upload(request, input, "default", null);
        sync.upload(request, input, "default", null, "travel", "2025-01-01", null);
        verify(service).upload(any(), eq("default"), same(input), isNull(), isNull());
        verify(service)
                .upload(
                        any(),
                        eq("default"),
                        same(input),
                        isNull(),
                        eq(new KnowledgePolicy("travel", "2025-01-01", null)));
        var jobs = mock(KnowledgeIngestionService.class);
        var async =
                new KnowledgeIngestionController(
                        jobs, KnowledgeIdentityResolver.authenticatedPrincipal());
        async.submit(request, input, "default", null, null);
        async.submit(request, input, "default", null, null, "travel", "2025-01-01", null);
        verify(jobs).submit(any(), eq("default"), same(input), isNull(), isNull(), isNull());
        verify(jobs)
                .submit(
                        any(),
                        eq("default"),
                        same(input),
                        isNull(),
                        isNull(),
                        eq(new KnowledgePolicy("travel", "2025-01-01", null)));
    }

    @Test
    void omittedMetadataRetainsNullAndOldSearchRequestConstructorsStillWork() throws Exception {
        var service = mock(KnowledgeIngestionService.class);
        var controller =
                new KnowledgeIngestionController(
                        service, KnowledgeIdentityResolver.authenticatedPrincipal());
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var file = file();
        mvc.perform(multipart(BASE + "/ingestions").file(file).principal(() -> "owner"))
                .andExpect(status().isAccepted());
        verify(service).submit(any(), eq("default"), any(), isNull(), isNull(), isNull());
        assertNull(new KnowledgeController.SearchRequest(null, "question", 3).asOf());
        assertNull(new KnowledgeController.SearchRequest(null, "question", 3, "lexical").asOf());
    }
}
