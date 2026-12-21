package com.nl2query.query_engine.feedback;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * Exposes local endpoints to submit a rating and look up feedback for an execution. It validates
 * the rating and comment before passing them to FeedbackService.
 */
@Profile("local")
@RestController
@RequestMapping("/api/v1/queries/{queryId}/feedback")
public class FeedbackController {
    private final FeedbackService service;

    // Connects the feedback endpoints to the feedback service.
    public FeedbackController(FeedbackService service) {
        this.service = service;
    }

    /**
     * Carries the demo user ID, a score from one to five, and an optional comment about an
     * execution.
     */
    public record Rating(
            @NotBlank @Schema(example = "demo-user") String userId,
            @Min(1) @Max(5) @Schema(description = "5 indexes an accepted execution", example = "5")
                    int rating,
            @Size(max = 2000) String comment) {}

    // Submits a rating for the caller's query.
    @PostMapping
    public FeedbackService.State submit(
            @PathVariable UUID queryId, @Valid @RequestBody Rating input) {
        return service.submit(queryId, input.userId(), input.rating(), input.comment());
    }

    // Returns the caller's recorded rating and processing status.
    @GetMapping
    public FeedbackService.State get(@PathVariable UUID queryId, @RequestParam String userId) {
        return service.get(queryId, userId);
    }
}
