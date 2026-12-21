package com.amsidh.mvc.controller;

import com.amsidh.mvc.dto.TripRequest;
import com.amsidh.mvc.dto.TripResponse;
import com.amsidh.mvc.service.DynamicTripOrchestrator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/trips")
@Tag(
        name = "Trip Planning",
        description = "Dynamic multi-agent INR trip planning orchestrated by a supervisor loop."
)
public class TripController {

    private final DynamicTripOrchestrator orchestrator;

    public TripController(
            DynamicTripOrchestrator orchestrator
    ) {
        this.orchestrator = orchestrator;
    }

    @PostMapping(
            value = "/plan",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    @Operation(
            summary = "Plan a trip within an INR budget",
            description = "Runs a bounded supervisor loop across Research, Budget, Itinerary, and Review agents "
                    + "with deterministic Java validation and BigDecimal cost calculation. "
                    + "All returned prices and availability are unverified estimates."
    )
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "Workflow completed, stopped, hit step limit, or ended with an agent/supervisor error status",
                    content = @Content(
                            mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = TripResponse.class)
                    )
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "Invalid trip request (destination, 1–14 days, positive INR budget <= 100000000, or preferences > 4000 chars)",
                    content = @Content
            ),
            @ApiResponse(
                    responseCode = "401",
                    description = "Missing or invalid X-API-Key header (when API key authentication is enabled)",
                    content = @Content
            ),
            @ApiResponse(
                    responseCode = "413",
                    description = "Request body exceeds maximum allowed size",
                    content = @Content
            ),
            @ApiResponse(
                    responseCode = "429",
                    description = "Rate limit or concurrency limit exceeded",
                    content = @Content
            )
    })
    public TripResponse plan(
            @RequestBody TripRequest request
    ) {
        return orchestrator.plan(request);
    }
}