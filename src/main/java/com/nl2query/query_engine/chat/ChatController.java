package com.nl2query.query_engine.chat;

import com.nl2query.query_engine.audit.QueryAuditService;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import tools.jackson.databind.JsonNode;

import java.util.*;

/**
 * Exposes the local REST endpoints for sessions, questions, query history, and refinements. It
 * validates request bodies and sends both guest and session questions to ChatOrchestrator.
 */
@Profile("local")
@RestController
@RequestMapping("/api/v1")
public class ChatController {
    private static final String CACHE_OPTION =
            "Set false to skip exact and semantic SQL reuse and cached examples. Five-star feedback still indexes SQL.";
    private final ChatOrchestrator chatOrchestrator;
    private final RedisSessionStore redisSessionStore;
    private final QueryAuditService queryAuditService;

    // Wires the session, query processing, and history services for the API.
    public ChatController(
            ChatOrchestrator chatOrchestrator, RedisSessionStore redisSessionStore, QueryAuditService queryAuditService) {
        this.chatOrchestrator = chatOrchestrator;
        this.redisSessionStore = redisSessionStore;
        this.queryAuditService = queryAuditService;
    }

    /**
     * Supplies the local user ID used to group a new session.
     */
    public record User(
            @NotBlank @Schema(description = "Local grouping ID", example = "demo-user")
                    String userId) {}

    /**
     * Carries an independent question and the user and session IDs used for message history.
     */
    public record Request(
            @NotBlank @Schema(example = "demo-user") String userId,
            @NotNull @Schema(description = "UUID from POST /sessions") UUID sessionId,
            @NotBlank @Size(max = 2000) @Schema(example = "Count all records in [table]")
                    String question,
            @Schema(description = CACHE_OPTION, defaultValue = "true") Boolean readSemanticCache) {}

    /**
     * Carries a standalone guest question that can be processed without a Redis session.
     */
    public record Question(
            @NotBlank @Size(max = 2000) @Schema(example = "Count all records in [table]")
                    String question,
            @Schema(description = CACHE_OPTION, defaultValue = "true") Boolean readSemanticCache) {}

    /**
     * Identifies the session and describes how the caller wants to revise a previous query.
     */
    public record Refinement(
            @NotBlank @Schema(example = "demo-user") String userId,
            @NotNull UUID sessionId,
            @NotBlank @Size(max = 2000) @Schema(example = "Sort by [column]")
                    String correction,
            @Schema(description = CACHE_OPTION, defaultValue = "true") Boolean readSemanticCache) {}

    // Starts a session for the supplied user.
    @PostMapping("/sessions")
    public RedisSessionStore.Session create(@Valid @RequestBody User request) {
        return redisSessionStore.create(request.userId());
    }

    // Returns the saved messages for a session.
    @GetMapping("/sessions/{sessionId}/messages")
    public List<JsonNode> messages(@PathVariable UUID sessionId, @RequestParam String userId) {
        return redisSessionStore.activity(userId, sessionId, "read", null);
    }

    // Closes the specified user session.
    @DeleteMapping("/sessions/{sessionId}")
    public void close(@PathVariable UUID sessionId, @RequestParam String userId) {
        redisSessionStore.activity(userId, sessionId, "delete", null);
    }

    // Submits a question using a session and the requested cache setting.
    @PostMapping("/chat/query")
    public ChatOrchestrator.Response ask(@Valid @RequestBody Request request) {
        return chatOrchestrator.ask(request.userId(), request.sessionId(), request.question(), null,
                !Boolean.FALSE.equals(request.readSemanticCache()));
    }

    // Submits a standalone guest question.
    @PostMapping("/chat/query/guest")
    public ChatOrchestrator.Response askAsGuest(@Valid @RequestBody Question request) {
        return chatOrchestrator.askAsGuest(request.question(), !Boolean.FALSE.equals(request.readSemanticCache()));
    }

    // Returns one query execution from the caller's history.
    @GetMapping("/queries/{queryId}")
    public QueryAuditService.Execution get(
            @PathVariable UUID queryId, @RequestParam String userId) {
        return queryAuditService.get(queryId, userId);
    }

    // Submits a correction for a prior execution.
    @PostMapping("/queries/{queryId}/refine")
    public ChatOrchestrator.Response refine(
            @PathVariable UUID queryId, @Valid @RequestBody Refinement request) {
        return chatOrchestrator.ask(request.userId(), request.sessionId(), request.correction(), queryId,
                !Boolean.FALSE.equals(request.readSemanticCache()));
    }
}
