package com.visoft.assistant;

import java.util.Map;

/**
 * Your platform's own API, called on behalf of ONE user (their auth token / session).
 * The existing RBAC decides what comes back: the agent never sees more than the user does.
 * Every method returns JSON as a String, ready to hand to the model.
 */
public interface AppApi {
    /** Role, permissions, current project, current screen, UI language. */
    String getUserContext();

    /** One item with its status, assignee, history summary and the actions THIS user may take now. */
    String getItem(String itemType, String itemId);

    /** Items visible to the user that match a free-text query and optional filters. */
    String searchMyItems(String query, Map<String, String> filters, int limit);

    /** RAG over standards, the customer's procedures and project documents (scoped to the user's company). */
    String searchKnowledgeBase(String query, String scope);

    /** Creates a DRAFT support request; the UI shows it to the user, who decides whether to send it. */
    String draftSupportRequest(String summary, String userQuestion);
}
