package com.aiassistant.security;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantAuthFilter;
import com.aiassistant.knowledge.KnowledgeIdentityResolver;
import java.util.HashSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

class ConversationOwnerTest {
    record Person(String tenantId, String name)
            implements KnowledgeIdentityResolver.TenantPrincipal {
        @Override
        public String getName() {
            return name;
        }
    }

    private MockHttpServletRequest principal(String tenant, String name) {
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(new Person(tenant, name));
        return request;
    }

    @Test
    void ownerIsStableWhenATokenOrAddressChangesAndOpaqueToTheStorageProvider() {
        var first = principal("tenant:alpha", "员工-一");
        first.addHeader("X-AI-Token", "credential-one");
        first.setRemoteAddr("192.0.2.12");
        var next = principal("tenant:alpha", "员工-一");
        next.addHeader("X-AI-Token", "credential-two");
        next.setRemoteAddr("192.0.2.13");
        var a = ConversationOwner.require(first);
        var b = ConversationOwner.require(next);
        assertEquals(a.storageKey(), b.storageKey());
        String key = a.memoryKey("tab/one:longer-id");
        assertEquals(key, b.memoryKey("tab/one:longer-id"));
        assertEquals(key, ConversationOwner.optionalMemoryKey(next, "tab/one:longer-id"));
        assertNotEquals(a.storageKey(), key);
        assertFalse(
                ConversationOwner.supportsMemory(key),
                "A legacy chat ID cannot be a scoped provider key");
        for (var storage : new String[] {key, a.storageKey()}) {
            assertTrue(storage.length() <= 128);
            for (String source :
                    new String[] {"tenant", "员工", "credential", "longer-id", "192.0."}) {
                assertFalse(storage.contains(source));
            }
        }
    }

    @Test
    void tenantUserAndSessionBoundariesDoNotDependOnDelimitersOrCaseFolding() {
        var identities = new HashSet<String>();
        var memories = new HashSet<String>();
        for (String tenant : new String[] {"a", "a:b", "A", "a/b", "🚅", "ab"}) {
            for (String user : new String[] {"b:c", "c", "bc", "C", "b/c", "用户", "🚇"}) {
                var owner = ConversationOwner.require(principal(tenant, user));
                assertTrue(identities.add(owner.storageKey()));
                for (String id :
                        new String[] {"x", "x/y", "X", "x:y", "tab.4", "-z", "9".repeat(128)}) {
                    assertTrue(memories.add(owner.memoryKey(id)));
                }
            }
        }
        assertEquals(42, identities.size());
        assertEquals(294, memories.size());
    }

    @Test
    void neverSelectsATenantFromUnsignedHeaders() {
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(() -> "user");
        request.addHeader("X-Tenant-Id", "other");
        var denied =
                assertThrows(
                        ResponseStatusException.class, () -> ConversationOwner.require(request));
        assertEquals(403, denied.getStatusCode().value());
        assertNull(ConversationOwner.optionalMemoryKey(request, "id"));
        request.setAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, "verified");
        assertEquals(
                ConversationOwner.require(principal("verified", "user")).storageKey(),
                ConversationOwner.require(request).storageKey());
        request.setAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, 123);
        assertThrows(ResponseStatusException.class, () -> ConversationOwner.require(request));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\ud800", "\udfff"})
    void missingAndInvalidIdentityCannotReachTheProvider(String invalid) {
        for (var request :
                new MockHttpServletRequest[] {
                    principal(invalid, "verified"), principal("verified", invalid)
                }) {
            assertThrows(ResponseStatusException.class, () -> ConversationOwner.require(request));
            assertNull(ConversationOwner.optionalMemoryKey(request, "valid"));
        }
        assertNull(ConversationOwner.optionalMemoryKey(null, "valid"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "foo#bar", "xx~yy", "my id", "a|b", "网络"})
    void protectsDirectIntegrationsFromInvalidSessionIds(String invalid) {
        var request = principal("tenant", "user");
        var owner = ConversationOwner.require(request);
        assertNull(ConversationOwner.optionalMemoryKey(request, invalid));
        assertThrows(IllegalArgumentException.class, () -> owner.memoryKey(invalid));
        assertThrows(IllegalArgumentException.class, () -> owner.memoryKey("a".repeat(129)));
    }
}
