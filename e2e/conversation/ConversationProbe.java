import com.aiassistant.client.AiAssistantClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;

/** Standalone JDK 21 consumer. The Python fixture checks the actual upstream request. */
public final class ConversationProbe {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid fixture port");
        var client = AiAssistantClient.builder()
                .baseUrl("http://127.0.0.1:" + port + "/ai-assistant")
                .tenantId("synthetic")
                .timeout(Duration.ofSeconds(15))
                .build();
        var turns = new ObjectMapper().readTree(Path.of(args[1]).toFile());
        try (var conversation = client.newConversation()) {
            for (int i = 0; i < turns.size(); i++) {
                var turn = turns.get(i);
                if (turn.path("clear").asBoolean()) conversation.clear();
                String question = turn.path("question").asText();
                String answer;
                if (turn.path("separate").asBoolean()) answer = client.chat(question);
                else if (i % 2 == 0) answer = conversation.chat(question);
                else {
                    var result = new StringBuilder();
                    conversation.chatStream(question, result::append);
                    answer = result.toString();
                }
                if (!turn.path("answer").asText().equals(answer)) {
                    throw new AssertionError("Unexpected Java answer at turn " + (i + 1));
                }
            }
            if (conversation.history().size() != 1) throw new AssertionError("Reset failed");
        }
        System.out.println("CONVERSATION_JAVA_OK");
    }
}
