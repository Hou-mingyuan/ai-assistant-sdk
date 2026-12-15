package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.aiassistant.config.AiAssistantAuthFilter;
import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.security.HmacTenantTokens;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.Principal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeControllerTest {
    @TempDir Path directory;
    private MockMvc mvc;
    private KnowledgeController controller;
    private final ObjectMapper mapper = new ObjectMapper();
    private static final String BASE = "/ai-assistant/knowledge";
    private static final Principal ALICE = () -> "alice";

    @BeforeEach
    void setUp() {
        var properties = new KnowledgeProperties();
        properties.setDirectory(directory.toString());
        var service = new KnowledgeService(properties, new FileKnowledgeStore(properties, mapper));
        controller =
                new KnowledgeController(
                        service, KnowledgeIdentityResolver.authenticatedPrincipal());
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void rejectsAnonymousUsersEvenWithSpoofedIdentityHeadersAndToken() throws Exception {
        mvc.perform(
                        get(BASE + "/documents")
                                .header("X-User-Id", "alice")
                                .header("X-Tenant-Id", "company-a")
                                .header("X-AI-Token", "unverified"))
                .andExpect(status().isUnauthorized());
        mvc.perform(
                        post(BASE + "/search")
                                .contentType("application/json")
                                .content("{\"query\":\"住宿报销\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void authenticatedLifecyclePreservesEvidenceAndDeletionAcrossRequests() throws Exception {
        var file =
                new MockMultipartFile(
                        "file",
                        "policy.txt",
                        "text/plain",
                        "公司住宿报销上限600元。".getBytes(StandardCharsets.UTF_8));
        var upload =
                mvc.perform(multipart(BASE + "/documents").file(file).principal(ALICE))
                        .andExpect(status().isCreated())
                        .andReturn();
        String id =
                mapper.readTree(upload.getResponse().getContentAsByteArray()).path("id").asText();
        mvc.perform(
                        post(BASE + "/search")
                                .principal(ALICE)
                                .contentType("application/json")
                                .content("{\"query\":\"住宿报销\",\"limit\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retrievalMode").value("lexical"))
                .andExpect(jsonPath("$.evidence[0].sourceName").value("policy.txt"))
                .andExpect(jsonPath("$.evidence[0].version").value(1));
        mvc.perform(delete(BASE + "/documents/" + id).principal(ALICE))
                .andExpect(status().isNoContent());
        mvc.perform(
                        post(BASE + "/search")
                                .principal(ALICE)
                                .contentType("application/json")
                                .content("{\"query\":\"住宿报销\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evidence").isEmpty());
    }

    @Test
    void verifiedTenantAndPrincipalPreventIdorAndIgnoreSpoofedHeaders() throws Exception {
        var file =
                new MockMultipartFile(
                        "file",
                        "private.txt",
                        "text/plain",
                        "SECRET-991 工资资料".getBytes(StandardCharsets.UTF_8));
        var upload =
                mvc.perform(
                                multipart(BASE + "/documents")
                                        .file(file)
                                        .principal(ALICE)
                                        .requestAttr(
                                                AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE,
                                                "tenant-a"))
                        .andReturn();
        String id =
                mapper.readTree(upload.getResponse().getContentAsByteArray()).path("id").asText();
        mvc.perform(
                        get(BASE + "/documents")
                                .principal(ALICE)
                                .requestAttr(
                                        AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, "tenant-b")
                                .header("X-Tenant-Id", "tenant-a")
                                .header("X-User-Id", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        mvc.perform(
                        delete(BASE + "/documents/" + id)
                                .principal(() -> "bob")
                                .requestAttr(
                                        AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, "tenant-a")
                                .header("X-User-Id", "alice"))
                .andExpect(status().isNotFound());
        mvc.perform(get(BASE + "/documents").principal(ALICE).header("X-Tenant-Id", "tenant-a"))
                .andExpect(status().isForbidden());
    }

    @Test
    void revokedAuthenticationCannotReadOrDeleteFormerDocuments() throws Exception {
        var file =
                new MockMultipartFile(
                        "file",
                        "private.txt",
                        "text/plain",
                        "REVOKE-01 私人资料".getBytes(StandardCharsets.UTF_8));
        var upload =
                mvc.perform(multipart(BASE + "/documents").file(file).principal(ALICE)).andReturn();
        String id =
                mapper.readTree(upload.getResponse().getContentAsByteArray()).path("id").asText();
        mvc.perform(delete(BASE + "/documents/" + id).header("X-User-Id", "alice"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(BASE + "/documents")).andExpect(status().isUnauthorized());
        mvc.perform(get(BASE + "/documents").principal(ALICE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(id));
    }

    @Test
    void conflictingVerifiedTenantCannotReadOrWriteAsTheOtherTenant() throws Exception {
        var principal = tenantPrincipal("tenant-a");
        var attr = AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE;
        var file = new MockMultipartFile("file", "file.txt", "text/plain", new byte[] {65});
        mvc.perform(
                        multipart(BASE + "/documents")
                                .file(file)
                                .principal(principal)
                                .requestAttr(attr, "tenant-b"))
                .andExpect(status().isForbidden());
        mvc.perform(get(BASE + "/documents").principal(principal).requestAttr(attr, "tenant-b"))
                .andExpect(status().isForbidden());
        mvc.perform(get(BASE + "/documents").principal(tenantPrincipal("tenant-b")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        mvc.perform(get(BASE + "/documents").principal(principal).requestAttr(attr, "tenant-a"))
                .andExpect(status().isOk());
    }

    @Test
    void malformedVerifiedAttributesNeverFallBackToSingleTenant() throws Exception {
        for (Object value : new Object[] {42L, " ", ""}) {
            mvc.perform(
                            get(BASE + "/documents")
                                    .principal(ALICE)
                                    .requestAttr(
                                            AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, value))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void readsPrincipalNameOnlyOncePerResolution() {
        var request = new MockHttpServletRequest();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        request.setUserPrincipal(() -> calls.incrementAndGet() == 1 ? "alice" : "bob");
        var actual = KnowledgeIdentityResolver.authenticatedPrincipal().resolve(request);
        assertEquals(new KnowledgeModels.Scope("default", "alice"), actual);
        assertEquals(1, calls.get());
    }

    private static Principal tenantPrincipal(String tenant) {
        return new KnowledgeIdentityResolver.TenantPrincipal() {
            public String getName() {
                return "alice";
            }

            public String tenantId() {
                return tenant;
            }
        };
    }

    @Test
    void signedTenantAndAuthenticatedUserMustAgreeEvenWithAValidToken() throws Exception {
        var config = new AiAssistantProperties();
        config.setAccessToken("local-test-only");
        config.setAuthMode("hmac");
        var auth = new AiAssistantAuthFilter(config);
        var allowed =
                HmacTenantTokens.issue(
                        "tenant-a", 3600, "local-test-only", java.time.Instant.now());
        var api = MockMvcBuilders.standaloneSetup(controller).addFilters(auth).build();
        api.perform(get(BASE + "/documents").header("X-AI-Token", allowed))
                .andExpect(status().isUnauthorized());
        api.perform(
                        get(BASE + "/documents")
                                .header("X-AI-Token", allowed)
                                .principal(tenantPrincipal("tenant-b")))
                .andExpect(status().isForbidden());
        api.perform(
                        get(BASE + "/documents")
                                .header("X-AI-Token", allowed)
                                .principal(tenantPrincipal("tenant-a")))
                .andExpect(status().isOk());
    }

    @Test
    void missingHostIdentityCannotProbeCapabilitiesOrTouchDocuments() throws Exception {
        var api =
                MockMvcBuilders.standaloneSetup(new KnowledgeController(null, request -> null))
                        .build();
        api.perform(get(BASE + "/capabilities")).andExpect(status().isUnauthorized());
        api.perform(get(BASE + "/documents")).andExpect(status().isUnauthorized());
        api.perform(delete(BASE + "/documents/any")).andExpect(status().isUnauthorized());
    }

    @Test
    void hostTenantPrincipalAndCapabilityContractAreExplicit() throws Exception {
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(
                new KnowledgeIdentityResolver.TenantPrincipal() {
                    public String getName() {
                        return "alice";
                    }

                    public String tenantId() {
                        return "host-tenant";
                    }
                });
        assertEquals(
                new KnowledgeModels.Scope("host-tenant", "alice"),
                KnowledgeIdentityResolver.authenticatedPrincipal().resolve(request));
        mvc.perform(get(BASE + "/capabilities").principal(ALICE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retrievalMode").value("lexical"))
                .andExpect(jsonPath("$.storageMode").value("single-node-file"))
                .andExpect(jsonPath("$.vectorSearch").value(false))
                .andExpect(jsonPath("$.privatePerUser").value(true));
        request.setUserPrincipal(() -> " ");
        assertThrows(
                ResponseStatusException.class,
                () -> KnowledgeIdentityResolver.authenticatedPrincipal().resolve(request));
    }
}
