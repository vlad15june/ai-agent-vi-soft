package com.visoft.assistant;

import com.anthropic.core.JsonValue;
import com.anthropic.models.beta.messages.BetaTool;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Tool definitions the model sees, and the dispatcher that runs them against AppApi. */
public final class AgentTools {
    private AgentTools() {}

    private static final List<String> ITEM_TYPES =
            List.of("inspection", "defect", "checklist", "work_stage", "document");

    public static List<BetaTool> definitions() {
        return List.of(
            tool("get_user_context",
                "Returns the current user's role, permissions, active project, current screen and UI language. "
                    + "Call it at the start of a conversation and whenever the answer depends on who the user is "
                    + "or where they are in the app.",
                Map.of(), List.of()),

            tool("get_item",
                "Returns one inspection, defect, checklist, work stage or document: status, assignee, due date, "
                    + "a short history, and allowed_actions, the actions this user may take on it right now. "
                    + "Use it when the user asks about a specific item or why an action is unavailable.",
                Map.of(
                    "item_type", Map.of("type", "string", "enum", ITEM_TYPES),
                    "item_id", Map.of("type", "string", "description", "The item's id as shown in the app")),
                List.of("item_type", "item_id")),

            tool("search_my_items",
                "Finds items visible to the user. Use it when the user refers to an item without its id, e.g. "
                    + "'my inspection from Tuesday' or 'open defects on floor 3'. Returns up to `limit` matches "
                    + "with id, type, title, status and location.",
                Map.of(
                    "query", Map.of("type", "string", "description", "Free text: title, location, trade, etc."),
                    "item_type", Map.of("type", "string", "enum", ITEM_TYPES),
                    "status", Map.of("type", "string", "description", "Status filter, e.g. open, closed, overdue"),
                    "limit", Map.of("type", "integer", "minimum", 1, "maximum", 20)),
                List.of("query")),

            tool("search_knowledge_base",
                "Searches construction standards, the customer's quality procedures and the project's documents. "
                    + "Returns passages with document title, section and link. Use it before stating any "
                    + "requirement, tolerance, test method or clause.",
                Map.of(
                    "query", Map.of("type", "string"),
                    "scope", Map.of("type", "string",
                        "enum", List.of("standards", "company_procedures", "project_documents", "all"))),
                List.of("query", "scope")),

            tool("handoff_to_support",
                "Prepares a draft request to the support team when the documentation does not answer the "
                    + "question or the user reports a bug. The user sees the draft and decides whether to send it.",
                Map.of(
                    "summary", Map.of("type", "string", "description", "One-line summary for the support team"),
                    "user_question", Map.of("type", "string", "description", "The user's question in their words")),
                List.of("summary", "user_question"))
        );
    }

    /** Runs one tool call. Returns the result JSON; throws IllegalArgumentException for bad input. */
    public static String execute(AppApi api, String name, Map<String, Object> in) {
        return switch (name) {
            case "get_user_context" -> api.getUserContext();
            case "get_item" -> api.getItem(str(in, "item_type"), str(in, "item_id"));
            case "search_my_items" -> {
                Map<String, String> filters = new HashMap<>();
                if (in.get("item_type") != null) filters.put("item_type", str(in, "item_type"));
                if (in.get("status") != null) filters.put("status", str(in, "status"));
                int limit = in.get("limit") instanceof Number n ? Math.min(n.intValue(), 20) : 10;
                yield api.searchMyItems(str(in, "query"), filters, limit);
            }
            case "search_knowledge_base" -> api.searchKnowledgeBase(str(in, "query"), str(in, "scope"));
            case "handoff_to_support" -> api.draftSupportRequest(str(in, "summary"), str(in, "user_question"));
            default -> throw new IllegalArgumentException("Unknown tool: " + name);
        };
    }

    private static String str(Map<String, Object> in, String key) {
        Object v = in.get(key);
        if (v == null) throw new IllegalArgumentException("Missing required field: " + key);
        return v.toString();
    }

    private static BetaTool tool(String name, String description,
                                 Map<String, Object> properties, List<String> required) {
        Map<String, Object> props = new HashMap<>(properties);
        return BetaTool.builder()
            .name(name)
            .description(description)
            .inputSchema(BetaTool.InputSchema.builder()
                .properties(JsonValue.from(props))
                .required(required)
                .build())
            .build();
    }
}
