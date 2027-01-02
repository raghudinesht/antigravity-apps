package com.raghudinesht.openchat;

/**
 * Lightweight immutable data models for conversations, messages, and OpenRouter models.
 */
public final class Models {

    private Models() {}

    public static final class Conversation {
        public final String id;
        public final String title;
        public final String modelId;
        public final long createdAt;
        public final long updatedAt;

        public Conversation(String id, String title, String modelId, long createdAt, long updatedAt) {
            this.id = id;
            this.title = title;
            this.modelId = modelId;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }
    }

    public static final class Message {
        public static final String ROLE_USER = "user";
        public static final String ROLE_ASSISTANT = "assistant";

        public static final String STATUS_OK = "ok";
        public static final String STATUS_STREAMING = "streaming";
        public static final String STATUS_ERROR = "error";
        public static final String STATUS_STOPPED = "stopped";

        public final String id;
        public final String conversationId;
        public final String role;
        public String content;
        public String reasoning;
        public long reasoningMs;
        public final String modelId;
        public String status;
        public final long createdAt;

        public Message(String id, String conversationId, String role, String content,
                       String modelId, String status, long createdAt) {
            this(id, conversationId, role, content, "", 0L, modelId, status, createdAt);
        }

        public Message(String id, String conversationId, String role, String content,
                       String reasoning, long reasoningMs,
                       String modelId, String status, long createdAt) {
            this.id = id;
            this.conversationId = conversationId;
            this.role = role;
            this.content = content == null ? "" : content;
            this.reasoning = reasoning == null ? "" : reasoning;
            this.reasoningMs = reasoningMs;
            this.modelId = modelId;
            this.status = status;
            this.createdAt = createdAt;
        }

        public boolean isUser() {
            return ROLE_USER.equals(role);
        }

        public boolean hasReasoning() {
            return reasoning != null && !reasoning.trim().isEmpty();
        }
    }

    public static final class ModelInfo {
        public final String id;
        public final String name;
        public final boolean isFree;
        public final int contextLength;
        public final String pricingSummary;

        public ModelInfo(String id, String name, boolean isFree, int contextLength, String pricingSummary) {
            this.id = id;
            this.name = name;
            this.isFree = isFree;
            this.contextLength = contextLength;
            this.pricingSummary = pricingSummary;
        }

        public String shortDisplayName() {
            if (name != null && !name.isEmpty()) {
                int colon = name.indexOf(':');
                String clean = (colon >= 0 && colon + 1 < name.length())
                        ? name.substring(colon + 1).trim()
                        : name;
                return clean.replace("(free)", "").trim();
            }
            return ChatHelpers.shortModelName(id);
        }
    }
}
