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
    private final ChatOrchestrator chat;
    private final ConversationService sessions;
    private final QueryAuditService history;

    public ChatController(
            ChatOrchestrator chat, ConversationService sessions, QueryAuditService history) {
        this.chat = chat;
        this.sessions = sessions;
        this.history = history;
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
            @NotBlank @Size(max = 2000) @Schema(example = "Show employees earning more than 1 lakh")
                    String question) {}

    /**
     * Carries a standalone guest question that can be processed without a Redis session.
     */
    public record Question(
            @NotBlank @Size(max = 2000) @Schema(example = "Show employees earning more than 1 lakh")
                    String question) {}

    /**
     * Identifies the session and describes how the caller wants to revise a previous query.
     */
    public record Refinement(
            @NotBlank @Schema(example = "demo-user") String userId,
            @NotNull UUID sessionId,
            @NotBlank @Size(max = 2000) @Schema(example = "Exclude inactive employees")
                    String correction) {}

    @PostMapping("/sessions")
    public ConversationService.Session create(@Valid @RequestBody User request) {
        return sessions.create(request.userId());
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public List<JsonNode> messages(@PathVariable UUID sessionId, @RequestParam String userId) {
        return sessions.activity(userId, sessionId, "read", null);
    }

    @DeleteMapping("/sessions/{sessionId}")
    public void close(@PathVariable UUID sessionId, @RequestParam String userId) {
        sessions.activity(userId, sessionId, "delete", null);
    }

    @PostMapping("/chat/query")
    public ChatOrchestrator.Response ask(@Valid @RequestBody Request request) {
        return chat.ask(request.userId(), request.sessionId(), request.question(), null);
    }

    @PostMapping("/chat/query/guest")
    public ChatOrchestrator.Response askAsGuest(@Valid @RequestBody Question request) {
        return chat.askAsGuest(request.question());
    }

    @GetMapping("/queries/{queryId}")
    public QueryAuditService.Execution get(
            @PathVariable UUID queryId, @RequestParam String userId) {
        return history.get(queryId, userId);
    }

    @PostMapping("/queries/{queryId}/refine")
    public ChatOrchestrator.Response refine(
            @PathVariable UUID queryId, @Valid @RequestBody Refinement request) {
        return chat.ask(request.userId(), request.sessionId(), request.correction(), queryId);
    }
}
