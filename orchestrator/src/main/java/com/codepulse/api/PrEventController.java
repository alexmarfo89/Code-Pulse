package com.codepulse.api;

import com.codepulse.domain.AnalysisFrame;
import com.codepulse.domain.PrEventRequest;
import com.codepulse.pipeline.PipelineOrchestrator;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/** Ingest endpoint for pull-request deliveries forwarded by the gateway. */
@RestController
@RequestMapping("/api")
public class PrEventController {

    private final PipelineOrchestrator pipeline;

    public PrEventController(PipelineOrchestrator pipeline) {
        this.pipeline = pipeline;
    }

    /**
     * Runs the analysis pipeline and returns the merged frame.
     *
     * <p>Responds synchronously so the caller gets a definite outcome, while
     * the same frame is pushed to dashboards over SSE. 202 rather than 201:
     * the analysis is a derived artefact, and a repeat delivery for the same
     * pull request updates the existing row instead of creating a new one.
     */
    @PostMapping(value = "/pr-events",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<AnalysisFrame> ingest(@Valid @RequestBody PrEventRequest request) {
        return pipeline.process(request);
    }
}
