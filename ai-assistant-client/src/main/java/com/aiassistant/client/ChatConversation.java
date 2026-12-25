package com.aiassistant.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * One caller-owned conversation. Create one per user and task, and close it on logout. Only
 * complete ordinary exchanges are kept, in memory. No server session identifier is sent. Use the
 * original client's chat methods for a separate question.
 */
public final class ChatConversation implements AutoCloseable {
    static final int MAX_CHARS = 48_000;
    private static final int MAX_PAIRS = 6;
    private final AiAssistantClient client;
    private final int limit;
    private final ArrayDeque<Exchange> history = new ArrayDeque<>();
    private int retained;
    private ConversationRequest active;
    private boolean closed;

    public record Exchange(String question, String answer) {
        private int length() {
            return question.length() + answer.length();
        }
    }

    ChatConversation(AiAssistantClient client, int limit) {
        if (limit < 0 || limit > MAX_CHARS)
            throw new IllegalArgumentException("maxHistoryChars must be between 0 and 48000");
        this.client = client;
        this.limit = limit;
    }

    /** Oldest to newest. The returned snapshot does not change after subsequent calls. */
    public synchronized List<Exchange> history() {
        return List.copyOf(history);
    }

    public String chat(String text) throws Exception {
        return execute(text, null);
    }

    public void chatStream(String text, Consumer<String> onChunk) throws Exception {
        if (onChunk == null) throw new IllegalArgumentException("onChunk is required");
        execute(text, onChunk);
    }

    private String execute(String text, Consumer<String> onChunk) throws Exception {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("text is required");
        boolean query = AiAssistantClient.isDatabaseQuestion(text);
        var body = AiAssistantClient.chatBody(text, null, null);
        var call = new ConversationRequest();
        synchronized (this) {
            if (closed) throw new IllegalStateException("Conversation is closed");
            if (active != null)
                throw new IllegalStateException("A conversation request is already in progress");
            if (!query && !history.isEmpty()) body.put("history", messages());
            active = call;
        }
        try {
            String answer;
            if (onChunk == null) answer = client.completeTurn(body, call);
            else {
                StringBuilder collected = new StringBuilder();
                client.streamTurn(
                        body,
                        part -> {
                            call.check();
                            onChunk.accept(part);
                            if (!query && collected.length() <= limit)
                                collected.append(
                                        part,
                                        0,
                                        Math.min(part.length(), limit + 1 - collected.length()));
                        },
                        call);
                answer = collected.toString();
            }
            synchronized (this) {
                call.check();
                if (active != call) throw new java.util.concurrent.CancellationException();
                if (!query && !answer.isBlank()) remember(text, answer);
                active = null;
            }
            return answer;
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            call.check();
            throw failure;
        } finally {
            synchronized (this) {
                if (active == call) active = null;
            }
        }
    }

    private List<Map<String, String>> messages() {
        List<Map<String, String>> messages = new ArrayList<>(history.size() * 2);
        for (Exchange exchange : history) {
            messages.add(Map.of("role", "user", "content", exchange.question()));
            messages.add(Map.of("role", "assistant", "content", exchange.answer()));
        }
        return messages;
    }

    private void remember(String text, String answer) {
        if ((long) text.length() + answer.length() > limit) {
            // Never keep older conditions in place of a more recent oversized correction.
            history.clear();
            retained = 0;
            return;
        }
        Exchange next = new Exchange(text, answer);
        while (history.size() >= MAX_PAIRS || retained + next.length() > limit) {
            retained -= history.removeFirst().length();
        }
        history.addLast(next);
        retained += next.length();
    }

    /** Cancel only the active call. Completed exchanges remain available. */
    public void cancel() {
        reset(false, false);
    }

    /** Cancel and discard the conversation history. A new question can start immediately. */
    public void clear() {
        reset(true, false);
    }

    @Override
    public void close() {
        reset(true, true);
    }

    private void reset(boolean clear, boolean close) {
        ConversationRequest previous;
        synchronized (this) {
            if (close) closed = true;
            previous = active;
            if (previous != null) previous.invalidate();
            active = null;
            if (clear) {
                history.clear();
                retained = 0;
            }
        }
        if (previous != null) previous.cancel();
    }
}
