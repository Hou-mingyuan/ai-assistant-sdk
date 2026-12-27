package com.aiassistant.knowledge.grounding;

import com.aiassistant.knowledge.KnowledgeModels;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Strict syntax, exact quotation and rendering boundaries. Exact quotations are not semantic
 * support; a separate model review must assess the current proposal against the supplied sources.
 */
public final class KnowledgeGroundingContract {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> VERDICTS = Set.of("supported", "unsupported", "uncertain");
    private static final Pattern CLAIM_ID =
            Pattern.compile(
                    "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-c(?:[1-9]|[12][0-9]|3[0-2])");
    private static final Pattern SOURCE = Pattern.compile("来源(?:[1-9]|[1-4][0-9]|50)");
    private static final Pattern LONG_DIGIT_RUN = Pattern.compile("[0-9]{11}");
    private static final Pattern FORGED_CITATION = Pattern.compile("\\[\\s*(?:来源|数据表)");

    private KnowledgeGroundingContract() {}

    // The opaque key is echoed verbatim during review. A UUID's last group can
    // resemble a phone number. Keep the normal filters on for the entire exchange.
    private static String claimPrefix() {
        for (int attempt = 0; attempt < 8; attempt++) {
            String id = UUID.randomUUID().toString();
            if (!LONG_DIGIT_RUN.matcher(id).find()) return id + "-c";
        }
        throw failed();
    }

    public record Proposal(String status, List<KnowledgeModels.Claim> claims) {
        public Proposal {
            List<KnowledgeModels.Claim> snapshot = new ArrayList<>();
            for (var claim : claims) {
                snapshot.add(
                        new KnowledgeModels.Claim(
                                claim.id(), claim.text(), List.copyOf(claim.citations())));
            }
            claims = List.copyOf(snapshot);
        }
    }

    /** For no_answer, supported means that the reviewer agrees the sources are insufficient. */
    public record Assessment(String verdict) {}

    public static Proposal parseProposal(
            String raw,
            List<KnowledgeModels.Evidence> evidence,
            String databaseResult,
            GroundingProperties props) {
        settings(props);
        JsonNode root = json(raw, props.getMaxProposalChars());
        keys(root, Set.of("status", "claims"));
        String status = string(root.get("status"));
        JsonNode proposed = root.get("claims");
        if ((!status.equals("answered") && !status.equals("no_answer"))
                || !proposed.isArray()
                || proposed.size() > props.getMaxClaims()
                || (status.equals("answered") && proposed.isEmpty())
                || (status.equals("no_answer") && !proposed.isEmpty())) {
            throw failed();
        }
        Map<String, Source> sources = sources(evidence, databaseResult);
        String prefix = claimPrefix();
        List<KnowledgeModels.Claim> claims = new ArrayList<>();
        for (var claim : proposed) {
            checkCancelled();
            keys(claim, Set.of("text", "citations"));
            String text = string(claim.get("text"));
            claimText(text, props.getMaxClaimChars());
            var citations = claim.get("citations");
            if (!citations.isArray()
                    || citations.isEmpty()
                    || citations.size() > props.getMaxQuotesPerClaim()) {
                throw failed();
            }
            Set<QuoteKey> seen = new HashSet<>();
            List<KnowledgeModels.ClaimCitation> checked = new ArrayList<>();
            for (var citation : citations) {
                checkCancelled();
                keys(citation, Set.of("source", "quote"));
                String source = string(citation.get("source"));
                String quote = string(citation.get("quote"));
                if (!seen.add(new QuoteKey(source, quote))) {
                    throw failed();
                }
                checked.add(
                        quote(
                                source,
                                quote,
                                sources,
                                props.getMaxQuoteChars(),
                                KnowledgeCitationMismatchException::new));
            }
            claims.add(new KnowledgeModels.Claim(prefix + (claims.size() + 1), text, checked));
        }
        checkCancelled();
        return new Proposal(status, claims);
    }

    /** Complete source texts and proposal objects are supplied without implicit truncation. */
    public static String verificationContext(
            String question,
            Proposal proposal,
            List<KnowledgeModels.Evidence> evidence,
            String databaseResult,
            GroundingProperties props) {
        return verificationContext(question, proposal, evidence, databaseResult, props, null);
    }

    public static String verificationContext(
            String question,
            Proposal proposal,
            List<KnowledgeModels.Evidence> evidence,
            String databaseResult,
            GroundingProperties props,
            String asOf) {
        return verificationContext(question, proposal, evidence, databaseResult, props, asOf, null);
    }

    public static String verificationContext(
            String question,
            Proposal proposal,
            List<KnowledgeModels.Evidence> evidence,
            String databaseResult,
            GroundingProperties props,
            String asOf,
            Integer effectiveYear) {
        return verificationContext(
                question, proposal, evidence, databaseResult, props, asOf, effectiveYear, null);
    }

    /** The optional original task preserves mixed-task purpose alongside current subquestions. */
    public static String verificationContext(
            String question,
            Proposal proposal,
            List<KnowledgeModels.Evidence> evidence,
            String databaseResult,
            GroundingProperties props,
            String asOf,
            Integer effectiveYear,
            String originalTask) {
        settings(props);
        validateProposal(proposal, props);
        if (question == null || question.isBlank() || !wellFormed(question)) {
            throw failed();
        }
        validateOriginalTask(originalTask);
        if (originalTask != null && (databaseResult == null || databaseResult.isBlank())) {
            throw failed();
        }
        var available = sources(evidence, databaseResult);
        var context = MAPPER.createObjectNode().put("question", question);
        if (originalTask != null) {
            context.put("originalTask", originalTask);
        }
        if (asOf != null) {
            context.put("asOf", com.aiassistant.knowledge.KnowledgePolicy.selectedAsOf(asOf));
        }
        if (effectiveYear != null) {
            new com.aiassistant.knowledge.KnowledgeApplicability(asOf, effectiveYear);
            context.put("effectiveYear", effectiveYear);
        }
        var selected = context.putArray("sources");
        for (var entry : available.entrySet()) {
            checkCancelled();
            if (!entry.getKey().equals("database")) {
                var source =
                        selected.addObject()
                                .put("citation", entry.getKey())
                                .put("text", entry.getValue().text());
                int ordinal = Integer.parseInt(entry.getKey().substring(2)) - 1;
                var policy = evidence.get(ordinal).policy();
                if (policy != null) source.set("policy", MAPPER.valueToTree(policy));
            }
        }
        if (available.containsKey("database")) {
            context.put("databaseResult", databaseResult);
        }
        ObjectNode body = context.putObject("proposal").put("status", proposal.status());
        var claims = body.putArray("claims");
        for (var claim : proposal.claims()) {
            checkCancelled();
            var row = claims.addObject().put("id", claim.id()).put("text", claim.text());
            var citations = row.putArray("citations");
            for (var citation : claim.citations()) {
                var expected =
                        quote(
                                citation.source(),
                                citation.quote(),
                                available,
                                props.getMaxQuoteChars(),
                                KnowledgeGroundingContract::failed);
                if (!expected.equals(citation)) {
                    throw failed();
                }
                citations
                        .addObject()
                        .put("source", citation.source())
                        .put("quote", citation.quote());
            }
        }
        checkCancelled();
        String result = context.toString();
        checkCancelled();
        if (result.length() > props.getMaxVerifierContextChars()) {
            throw new ResponseStatusException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "Complete knowledge verification context exceeds the character budget");
        }
        return result;
    }

    /** Validate optional caller text without changing, truncating or exposing its content. */
    public static void validateOriginalTask(String originalTask) {
        checkCancelled();
        if (originalTask != null
                && (originalTask.isBlank()
                        || originalTask.length() > 4000
                        || !wellFormed(originalTask))) {
            throw failed();
        }
    }

    public static Assessment parseAssessment(
            String raw, Proposal proposal, GroundingProperties props) {
        settings(props);
        validateProposal(proposal, props);
        var root = json(raw, props.getMaxReviewChars());
        keys(root, Set.of("verdict", "claims"));
        String verdict = verdict(root.get("verdict"));
        var reviewed = root.get("claims");
        if (!reviewed.isArray() || reviewed.size() != proposal.claims().size()) {
            throw failed();
        }
        Set<String> remaining = new HashSet<>();
        for (var claim : proposal.claims()) {
            remaining.add(claim.id());
        }
        for (var assessment : reviewed) {
            checkCancelled();
            keys(assessment, Set.of("id", "verdict"));
            String id = string(assessment.get("id"));
            String supported = verdict(assessment.get("verdict"));
            if (!remaining.remove(id)
                    || (verdict.equals("supported") && !supported.equals("supported"))) {
                throw failed();
            }
        }
        if (!remaining.isEmpty()) {
            throw failed();
        }
        checkCancelled();
        return new Assessment(verdict);
    }

    /** Render claim text as visible text and append only server-controlled citation markers. */
    public static String render(Proposal proposal) {
        var limits = new GroundingProperties();
        limits.setMaxClaims(32);
        limits.setMaxClaimChars(8000);
        limits.setMaxQuotesPerClaim(8);
        limits.setMaxQuoteChars(8000);
        validateProposal(proposal, limits);
        StringBuilder result = new StringBuilder();
        for (var claim : proposal.claims()) {
            checkCancelled();
            if (!result.isEmpty()) {
                result.append("\n\n");
            }
            appendVisible(result, claim.text().strip());
            Set<String> labels = new LinkedHashSet<>();
            for (var citation : claim.citations()) {
                labels.add(citation.source().equals("database") ? "数据表" : citation.source());
            }
            for (String label : labels) {
                result.append(" [").append(label).append(']');
            }
        }
        checkCancelled();
        return result.toString();
    }

    private static JsonNode json(String raw, int maximum) {
        checkCancelled();
        if (raw == null || raw.isBlank() || raw.length() > maximum || !wellFormed(raw)) {
            throw failed();
        }
        var factory =
                JsonFactory.builder()
                        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                        .streamReadConstraints(
                                StreamReadConstraints.builder()
                                        .maxNestingDepth(12)
                                        .maxStringLength(maximum)
                                        .maxNumberLength(32)
                                        .build())
                        .build();
        var mapper = new ObjectMapper(factory);
        try (var parser = factory.createParser(raw)) {
            JsonNode result = mapper.readTree(parser);
            if (result == null || !result.isObject() || parser.nextToken() != null) {
                throw failed();
            }
            checkCancelled();
            return result;
        } catch (IOException | IllegalArgumentException failure) {
            checkCancelled();
            throw failed();
        }
    }

    private static void keys(JsonNode object, Set<String> expected) {
        checkCancelled();
        if (object == null || !object.isObject() || object.size() != expected.size()) {
            throw failed();
        }
        var fields = object.fieldNames();
        while (fields.hasNext()) {
            if (!expected.contains(fields.next())) {
                throw failed();
            }
        }
    }

    private static String string(JsonNode value) {
        if (value == null || !value.isTextual() || !wellFormed(value.textValue())) {
            throw failed();
        }
        return value.textValue();
    }

    private static String verdict(JsonNode value) {
        String verdict = string(value);
        if (!VERDICTS.contains(verdict)) {
            throw failed();
        }
        return verdict;
    }

    private static Map<String, Source> sources(
            List<KnowledgeModels.Evidence> evidence, String databaseResult) {
        checkCancelled();
        if (evidence == null || evidence.size() > 50) {
            throw failed();
        }
        Map<String, Source> result = new LinkedHashMap<>();
        for (int index = 0; index < evidence.size(); index++) {
            checkCancelled();
            var item = evidence.get(index);
            if (item == null
                    || item.text() == null
                    || item.charStart() < 0
                    || item.charEnd() < item.charStart()
                    || (long) item.charEnd() - item.charStart() != item.text().length()
                    || !wellFormed(item.text())) {
                throw failed();
            }
            result.put("来源" + (index + 1), new Source(item.text(), item.charStart()));
        }
        if (databaseResult != null) {
            if (!wellFormed(databaseResult)) {
                throw failed();
            }
            if (!databaseResult.isBlank()) {
                result.put("database", new Source(databaseResult, 0));
            }
        }
        return result;
    }

    private static KnowledgeModels.ClaimCitation quote(
            String label,
            String quote,
            Map<String, Source> sources,
            int maximum,
            Supplier<ResponseStatusException> mismatch) {
        checkCancelled();
        if (label == null
                || quote == null
                || quote.isBlank()
                || quote.length() > maximum
                || !wellFormed(quote)) {
            throw failed();
        }
        Source source = sources.get(label);
        if (source == null) {
            throw mismatch.get();
        }
        int position = source.text().indexOf(quote);
        if (position < 0) {
            throw mismatch.get();
        }
        if (!boundary(source.text(), position)
                || !boundary(source.text(), position + quote.length())) {
            throw failed();
        }
        long start = (long) source.offset() + position;
        long end = start + quote.length();
        if (end > Integer.MAX_VALUE) {
            throw failed();
        }
        checkCancelled();
        return new KnowledgeModels.ClaimCitation(label, quote, (int) start, (int) end);
    }

    private static void validateProposal(Proposal proposal, GroundingProperties props) {
        checkCancelled();
        if (proposal == null
                || (!"answered".equals(proposal.status()) && !"no_answer".equals(proposal.status()))
                || proposal.claims().size() > props.getMaxClaims()
                || (proposal.status().equals("answered") && proposal.claims().isEmpty())
                || (proposal.status().equals("no_answer") && !proposal.claims().isEmpty())) {
            throw failed();
        }
        String prefix = null;
        int ordinal = 1;
        for (var claim : proposal.claims()) {
            checkCancelled();
            if (claim.id() == null || !CLAIM_ID.matcher(claim.id()).matches()) {
                throw failed();
            }
            if (prefix == null) {
                prefix = claim.id().substring(0, 38);
            }
            if (!claim.id().equals(prefix + ordinal++)) {
                throw failed();
            }
            claimText(claim.text(), props.getMaxClaimChars());
            if (claim.citations().isEmpty()
                    || claim.citations().size() > props.getMaxQuotesPerClaim()) {
                throw failed();
            }
            Set<QuoteKey> seen = new HashSet<>();
            for (var citation : claim.citations()) {
                if (citation.source() == null
                        || (!citation.source().equals("database")
                                && !SOURCE.matcher(citation.source()).matches())
                        || citation.quote() == null
                        || citation.quote().isBlank()
                        || citation.quote().length() > props.getMaxQuoteChars()
                        || !wellFormed(citation.quote())
                        || citation.quoteCharStart() < 0
                        || (long) citation.quoteCharEnd() - citation.quoteCharStart()
                                != citation.quote().length()
                        || !seen.add(new QuoteKey(citation.source(), citation.quote()))) {
                    throw failed();
                }
            }
        }
    }

    private static void claimText(String value, int maximum) {
        if (value == null
                || value.isBlank()
                || value.length() > maximum
                || !wellFormed(value)
                || FORGED_CITATION.matcher(value).find()) {
            throw failed();
        }
        for (int index = 0; index < value.length(); index++) {
            if ((index & 255) == 0) {
                checkCancelled();
            }
            char unit = value.charAt(index);
            if (Character.isISOControl(unit)
                    || unit == '\u2028'
                    || unit == '\u2029'
                    || Character.getType(value.codePointAt(index)) == Character.FORMAT) {
                throw failed();
            }
        }
    }

    private static void appendVisible(StringBuilder result, String value) {
        for (int index = 0; index < value.length(); index++) {
            if ((index & 255) == 0) {
                checkCancelled();
            }
            char unit = value.charAt(index);
            switch (unit) {
                case '&' -> result.append("&amp;");
                case '<' -> result.append("&lt;");
                case '>' -> result.append("&gt;");
                default -> {
                    if ((unit >= '!' && unit <= '/')
                            || (unit >= ':' && unit <= '@')
                            || (unit >= '[' && unit <= '`')
                            || (unit >= '{' && unit <= '~')) {
                        result.append('\\');
                    }
                    result.append(unit);
                }
            }
        }
    }

    private static boolean wellFormed(String value) {
        int nextInterruptionCheck = 0;
        for (int index = 0; index < value.length(); index++) {
            if (index >= nextInterruptionCheck) {
                checkCancelled();
                nextInterruptionCheck = index + 256;
            }
            char unit = value.charAt(index);
            if (Character.isHighSurrogate(unit)) {
                if (++index >= value.length() || !Character.isLowSurrogate(value.charAt(index))) {
                    return false;
                }
            } else if (Character.isLowSurrogate(unit)) {
                return false;
            }
        }
        return true;
    }

    private static boolean boundary(String text, int position) {
        return position == 0
                || position == text.length()
                || !Character.isHighSurrogate(text.charAt(position - 1))
                || !Character.isLowSurrogate(text.charAt(position));
    }

    private static void settings(GroundingProperties props) {
        checkCancelled();
        if (props == null) {
            throw new IllegalArgumentException("Knowledge grounding settings are required");
        }
        props.validate();
    }

    private static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Knowledge grounding cancelled");
        }
    }

    private static ResponseStatusException failed() {
        return new ResponseStatusException(
                HttpStatus.BAD_GATEWAY, "Invalid knowledge grounding response");
    }

    private record Source(String text, int offset) {}

    private record QuoteKey(String source, String quote) {}
}
