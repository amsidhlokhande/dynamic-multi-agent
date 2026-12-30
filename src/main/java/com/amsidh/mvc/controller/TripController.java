package com.amsidh.mvc.controller;

import com.amsidh.mvc.dto.TripRequest;
import com.amsidh.mvc.dto.TripResponse;
import com.amsidh.mvc.service.DynamicTripOrchestrator;
import com.amsidh.mvc.util.TripChecks;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/trips")
@Tag(
        name = "Trip Planning",
        description = "Dynamic multi-agent INR trip planning orchestrated by a supervisor loop."
)
public class TripController {

    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String CORRELATION_ID_HEADER = "X-Correlation-Id";
    static final String REQUEST_ID_ATTRIBUTE = TripController.class.getName() + ".requestId";
    private static final String MDC_REQUEST_ID_KEY = "requestId";
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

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
                    headers = @Header(
                            name = REQUEST_ID_HEADER,
                            description = "Sanitized request correlation identifier (echoed or server-generated UUID).",
                            schema = @Schema(type = "string")
                    ),
                    content = @Content(
                            mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = TripResponse.class)
                    )
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "Invalid trip request or malformed JSON (RFC 7807 Problem Details)",
                    content = @Content(
                            mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                            schema = @Schema(implementation = ProblemDetail.class)
                    )
            ),
            @ApiResponse(
                    responseCode = "401",
                    description = "Missing or invalid X-API-Key header (when API key authentication is enabled)",
                    content = @Content
            ),
            @ApiResponse(
                    responseCode = "405",
                    description = "HTTP method not allowed (RFC 7807 Problem Details)",
                    content = @Content(
                            mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                            schema = @Schema(implementation = ProblemDetail.class)
                    )
            ),
            @ApiResponse(
                    responseCode = "413",
                    description = "Request body exceeds maximum allowed size",
                    content = @Content
            ),
            @ApiResponse(
                    responseCode = "415",
                    description = "Unsupported media type; Content-Type must be application/json (RFC 7807 Problem Details)",
                    content = @Content(
                            mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                            schema = @Schema(implementation = ProblemDetail.class)
                    )
            ),
            @ApiResponse(
                    responseCode = "429",
                    description = "Rate limit or concurrency limit exceeded",
                    content = @Content
            ),
            @ApiResponse(
                    responseCode = "500",
                    description = "Unexpected internal server error (RFC 7807 Problem Details, no internal details leaked)",
                    content = @Content(
                            mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                            schema = @Schema(implementation = ProblemDetail.class)
                    )
            ),
            @ApiResponse(
                    responseCode = "504",
                    description = "Upstream planning request timed out (RFC 7807 Problem Details)",
                    content = @Content(
                            mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                            schema = @Schema(implementation = ProblemDetail.class)
                    )
            )
    })
    public TripResponse plan(
            @RequestBody TripRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse
    ) {
        String requestId = resolveAndEchoRequestId(httpRequest, httpResponse);
        MDC.put(MDC_REQUEST_ID_KEY, requestId);
        try {
            List<String> errors = TripChecks.validateRequest(request);
            if (!errors.isEmpty()) {
                throw new GlobalExceptionHandler.RequestValidationException(errors);
            }
            return orchestrator.plan(normalizeRequest(request));
        } finally {
            MDC.remove(MDC_REQUEST_ID_KEY);
        }
    }

    static String resolveAndEchoRequestId(HttpServletRequest request, HttpServletResponse response) {
        Object existing = request == null ? null : request.getAttribute(REQUEST_ID_ATTRIBUTE);
        String requestId;
        if (existing instanceof String id && SAFE_REQUEST_ID.matcher(id).matches()) {
            requestId = id;
        } else {
            String candidate = request == null ? null : request.getHeader(REQUEST_ID_HEADER);
            if (candidate == null || candidate.isEmpty()) {
                candidate = request == null ? null : request.getHeader(CORRELATION_ID_HEADER);
            }
            requestId = sanitizeRequestId(candidate);
            if (request != null) {
                request.setAttribute(REQUEST_ID_ATTRIBUTE, requestId);
            }
        }
        if (response != null) {
            response.setHeader(REQUEST_ID_HEADER, requestId);
        }
        return requestId;
    }

    static String sanitizeRequestId(String candidate) {
        if (candidate != null && SAFE_REQUEST_ID.matcher(candidate).matches()) {
            return candidate;
        }
        return UUID.randomUUID().toString();
    }

    private static TripRequest normalizeRequest(TripRequest request) {
        String destination = request.destination().strip();
        String preferences = request.preferences() == null ? null : request.preferences().strip();
        return new TripRequest(
                destination,
                request.numberOfDays(),
                request.budget(),
                preferences,
                request.adults(),
                request.children(),
                request.requestedRooms()
        );
    }
}