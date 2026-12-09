package com.visoft.assistant;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * {@link AppApi} over HTTP: calls the platform backend with the CURRENT USER's access token,
 * so the backend's own RBAC decides what the assistant can see. Create one instance per user request.
 *
 * <p>Endpoint contract the backend has to provide (a thin "assistant" facade over existing services;
 * it should return compact JSON shaped for the model, not full entities):
 * <pre>
 * GET  /api/assistant/me                              role, permissions, project, current screen, UI language
 * GET  /api/assistant/items/{type}/{id}               item + allowed_actions for this user
 * GET  /api/assistant/items?q=&type=&status=&limit=   items visible to the user
 * POST /api/assistant/knowledge/search                {"query", "scope"} -> passages with document, section, link
 * POST /api/assistant/support-drafts                  {"summary", "userQuestion"} -> draft id and link
 * </pre>
 */
public final class HttpAppApi implements AppApi {
    /** Tool results go into the model's context and are paid for: cap their size. */
    static final int MAX_RESULT_CHARS = 20_000;

    private static final Pattern ITEM_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http;
    private final URI baseUrl;
    private final String accessToken;
    private final Duration timeout;

    /**
     * @param http        shared client, e.g. {@code HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()}
     * @param baseUrl     backend base URL, e.g. {@code https://api.example.com}
     * @param accessToken the current user's token (the same one the web app sends), never a service account
     */
    public HttpAppApi(HttpClient http, URI baseUrl, String accessToken, Duration timeout) {
        this.http = http;
        this.baseUrl = baseUrl;
        this.accessToken = accessToken;
        this.timeout = timeout;
    }

    @Override
    public String getUserContext() {
        return get("/api/assistant/me");
    }

    @Override
    public String getItem(String itemType, String itemId) {
        if (!AgentTools.ITEM_TYPES.contains(itemType)) {
            throw new IllegalArgumentException("Unknown item_type: " + itemType);
        }
        if (!ITEM_ID.matcher(itemId).matches()) {
            throw new IllegalArgumentException("Invalid item_id: " + itemId);
        }
        return get("/api/assistant/items/" + itemType + "/" + itemId);
    }

    @Override
    public String searchMyItems(String query, Map<String, String> filters, int limit) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("q", query);
        if (filters.containsKey("item_type")) params.put("type", filters.get("item_type"));
        if (filters.containsKey("status")) params.put("status", filters.get("status"));
        params.put("limit", Integer.toString(Math.max(1, Math.min(limit, 20))));
        return get("/api/assistant/items?" + queryString(params));
    }

    @Override
    public String searchKnowledgeBase(String query, String scope) {
        return post("/api/assistant/knowledge/search", Map.of("query", query, "scope", scope));
    }

    @Override
    public String draftSupportRequest(String summary, String userQuestion) {
        return post("/api/assistant/support-drafts", Map.of("summary", summary, "userQuestion", userQuestion));
    }

    private String get(String pathAndQuery) {
        return send(request(pathAndQuery).GET().build());
    }

    private String post(String path, Map<String, String> body) {
        try {
            return send(request(path)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize request body", e);
        }
    }

    private HttpRequest.Builder request(String pathAndQuery) {
        return HttpRequest.newBuilder(baseUrl.resolve(pathAndQuery))
            .timeout(timeout)
            .header("Authorization", "Bearer " + accessToken)
            .header("Accept", "application/json");
    }

    /**
     * Sends the request and maps failures to short messages. The agent passes an exception's message to the
     * model as an error tool result, so messages must be safe to show: no backend bodies, no stack traces.
     */
    private String send(HttpRequest request) {
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new AppApiException("The platform did not respond. Try again in a moment.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AppApiException("The request was interrupted.");
        }

        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return truncate(response.body());
        }
        throw new AppApiException(switch (status) {
            case 400 -> "The platform rejected the request parameters.";
            case 401 -> "The user's session has expired; they need to sign in again.";
            case 403 -> "This user does not have permission to see this.";
            case 404 -> "Not found, or not visible to this user.";
            case 429 -> "Too many requests to the platform; try again shortly.";
            default -> "The platform returned an error (HTTP " + status + ").";
        });
    }

    static String truncate(String body) {
        if (body.length() <= MAX_RESULT_CHARS) return body;
        return body.substring(0, MAX_RESULT_CHARS)
            + "\n[Result truncated: narrow the search to see more.]";
    }

    private static String queryString(Map<String, String> params) {
        return params.entrySet().stream()
            .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
            .collect(Collectors.joining("&"));
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** A backend failure with a message that is safe to show to the model and the user. */
    public static final class AppApiException extends RuntimeException {
        public AppApiException(String message) { super(message); }
    }
}
