package com.amsidh.mvc.controller;

import com.amsidh.mvc.service.DynamicTripOrchestrator;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.SocketTimeoutException;
import java.util.List;

import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "SPRING_AI_OPENAI_BASE_URL=https://api.example.com/v1",
        "OPENAI_API_KEY=test-key",
        "SPRING_AI_OPENAI_CHAT_MODEL=test-model",
        "trip.api.include-execution-trace=true",
        "trip.security.api-key=test-api-key",
        "trip.security.require-api-key=true",
        "trip.security.rate-limit-per-minute=20",
        "trip.security.max-request-body-bytes=4096"
})
@AutoConfigureMockMvc
class TripControllerIntegrationTest {

    private static final String API_KEY_HEADER = "X-API-Key";
    private static final String TEST_API_KEY = "test-api-key";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ChatModel chatModel;

    private static ChatResponse json(String content) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
    }

    @Test
    void plan_rejectsChildWithOmittedAge() throws Exception {
        String body = """
                {
                  "destination": "Goa",
                  "numberOfDays": 3,
                  "budget": 30000,
                  "preferences": "Beach",
                  "adults": 2,
                  "children": [
                    { "separateAccommodation": false }
                  ]
                }
                """;

        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    void plan_rejectsMissingAndInvalidApiKeyWithSecurityHeaders() throws Exception {
        String body = """
                { "destination": "Goa", "numberOfDays": 2, "budget": 10000 }
                """;

        mockMvc.perform(post("/trips/plan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("X-Frame-Options", "DENY"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"));

        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, "wrong-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void plan_rejectsOversizedJsonPayload() throws Exception {
        String oversized = "{\"destination\":\"Goa\",\"preferences\":\"" + "x".repeat(4200) + "\"}";

        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversized))
                .andExpect(status().isContentTooLarge());
    }

    @Test
    void plan_recoversWhenItineraryReturnsNullDaysAndComputesMultiPaxTotals() throws Exception {
        when(chatModel.getOptions()).thenReturn(ChatOptions.builder().build());
        when(chatModel.call(any(Prompt.class))).thenReturn(
                // Step 1: Supervisor -> RESEARCH
                json("""
                        {"action":"RESEARCH","reason":"Need options","instructions":"Research Jaipur"}
                        """),
                // Step 1: Research result
                json("""
                        {
                          "accommodationOptions": [{"id":"A2","description":"Heritage hotel","estimatedCostPerNight":3500}],
                          "transportOptions": [{"id":"T2","description":"Sedan","estimatedCostPerDay":1500,"maxPassengers":4}],
                          "attractions": [
                            {"id":"AT1","name":"Amber Fort","area":"North","estimatedEntryCost":500,"estimatedChildEntryCost":250},
                            {"id":"AT4","name":"Hawa Mahal","area":"Old City","estimatedEntryCost":200,"estimatedChildEntryCost":100}
                          ],
                          "estimatedFoodCostPerDay": 600,
                          "estimatedChildFoodCostPerDay": 350,
                          "assumptions": ["Unverified INR estimates."]
                        }
                        """),
                // Step 2: Supervisor -> BUDGET
                json("""
                        {"action":"BUDGET","reason":"Select options","instructions":"Pick A2, T2, AT1, AT4"}
                        """),
                // Step 2: Budget proposal
                json("""
                        {"accommodationId":"A2","transportId":"T2","attractionIds":["AT1","AT4"],"explanation":"Fits family"}
                        """),
                // Step 3: Supervisor -> ITINERARY
                json("""
                        {"action":"ITINERARY","reason":"Need schedule","instructions":"Build 3-day plan"}
                        """),
                // Step 3: Itinerary intentionally returns days=null to test compactState() null guard
                json("""
                        {"days":null,"explanation":"oops"}
                        """),
                // Step 4: Supervisor sees days=null (no NPE!) and retries ITINERARY
                json("""
                        {"action":"ITINERARY","reason":"Itinerary days missing","instructions":"Return all 3 days"}
                        """),
                // Step 4: Valid itinerary
                json("""
                        {
                          "days": [
                            {"day":1,"attractionIds":["AT1"],"morning":"Fort","afternoon":"Lunch","evening":"Rest"},
                            {"day":2,"attractionIds":["AT4"],"morning":"Palace","afternoon":"Lunch","evening":"Rest"},
                            {"day":3,"attractionIds":[],"morning":"Walk","afternoon":"Lunch","evening":"Depart"}
                          ],
                          "explanation": "Relaxed family plan"
                        }
                        """),
                // Step 5: Supervisor -> REVIEW
                json("""
                        {"action":"REVIEW","reason":"Check quality","instructions":"Review plan"}
                        """),
                // Step 5: Review approved
                json("""
                        {"valid":true,"issues":[],"recommendations":[],"summary":"Approved"}
                        """),
                // Step 6: Supervisor -> FINISH
                json("""
                        {"action":"FINISH","reason":"Complete","instructions":"Return plan"}
                        """)
        );

        String body = """
                {
                  "destination": "Jaipur",
                  "numberOfDays": 3,
                  "budget": 35000,
                  "preferences": "Kid-friendly heritage sites",
                  "adults": 2,
                  "children": [
                    { "age": 4, "separateAccommodation": false },
                    { "age": 8, "separateAccommodation": false }
                  ]
                }
                """;

        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.state.budget.rooms").value(2))
                .andExpect(jsonPath("$.state.budget.vehicles").value(1))
                .andExpect(jsonPath("$.state.budget.totalCost").value(24900))
                .andExpect(jsonPath("$.executionTrace.length()").value(6));
    }

    @Test
    void openApiDocs_exposeTripsPlanAndChildInfo() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.info.title").value("Dynamic Trip Planner API"))
                .andExpect(jsonPath("$.paths['/trips/plan'].post.summary").exists())
                .andExpect(jsonPath("$.components.schemas.ChildInfo").exists())
                .andExpect(jsonPath("$.components.securitySchemes.ApiKeyAuth.name").value("X-API-Key"));
    }

    @Test
    void plan_returnsRfc7807ProblemDetailsWithMultipleValidationErrorsAndSafeRequestId() throws Exception {
        String body = """
                {
                  "destination": "Goa\\r\\nInjected",
                  "numberOfDays": 15,
                  "budget": -100,
                  "adults": 0
                }
                """;

        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY)
                        .header("X-Request-Id", "req-abc_123.ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("X-Request-Id", "req-abc_123.ok"))
                .andExpect(jsonPath("$.title").value("Invalid Trip Request"))
                .andExpect(jsonPath("$.requestId").value("req-abc_123.ok"))
                .andExpect(jsonPath("$.errors.length()").value(4));
    }

    @Test
    void plan_replacesUnsafeRequestIdAndEchoesCorrelationIdFallback() throws Exception {
        String invalidBody = """
                { "destination": "", "numberOfDays": 2, "budget": 10000 }
                """;

        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY)
                        .header("X-Request-Id", "bad id\r\n<script>alert(1)</script>")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidBody))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("X-Request-Id", matchesPattern("^[0-9a-fA-F-]{36}$")))
                .andExpect(jsonPath("$.requestId").value(matchesPattern("^[0-9a-fA-F-]{36}$")));

        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY)
                        .header("X-Correlation-Id", "corr-42")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidBody))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("X-Request-Id", "corr-42"))
                .andExpect(jsonPath("$.requestId").value("corr-42"));
    }

    @Test
    void plan_rejectsMalformedJsonWithoutLeakingParserDetails() throws Exception {
        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"destination\": \"Goa\", \"numberOfDays\": \"not-a-number\""))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.title").value("Malformed JSON Request"))
                .andExpect(content().string(not(containsString("Jackson"))))
                .andExpect(content().string(not(containsString("Exception"))));
    }

    @Test
    void plan_rejectsControlCharsAndOversizedFields() throws Exception {
        String controlCharsInPrefs = """
                {
                  "destination": "Goa",
                  "numberOfDays": 2,
                  "budget": 10000,
                  "preferences": "veg\\u0000food"
                }
                """;
        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(controlCharsInPrefs))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0]").value(containsString("preferences")));

        String oversizedDest = "{\"destination\":\"" + "G".repeat(201) + "\",\"numberOfDays\":2,\"budget\":10000}";
        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversizedDest))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0]").value(containsString("200")));
    }

    @Test
    void plan_rejectsUnsupportedMediaTypeAndWrongMethodWithProblemDetails() throws Exception {
        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("hello"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().exists("X-Request-Id"));

        mockMvc.perform(get("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().exists("Allow"))
                .andExpect(header().exists("X-Request-Id"));
    }

    @Test
    void plan_trimsWhitespaceOnValidRequest() throws Exception {
        when(chatModel.getOptions()).thenReturn(ChatOptions.builder().build());
        when(chatModel.call(any(Prompt.class))).thenReturn(
                json("""
                        {"action":"STOP","reason":"Quick stop","instructions":""}
                        """)
        );

        String body = """
                {
                  "destination": "  Jaipur  ",
                  "numberOfDays": 2,
                  "budget": 15000,
                  "preferences": "  Heritage sites  "
                }
                """;

        mockMvc.perform(post("/trips/plan")
                        .header(API_KEY_HEADER, TEST_API_KEY)
                        .header("X-Request-Id", "trim-check-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "trim-check-1"))
                .andExpect(jsonPath("$.status").value("STOPPED"))
                .andExpect(jsonPath("$.state.request.destination").value("Jaipur"))
                .andExpect(jsonPath("$.state.request.preferences").value("Heritage sites"));
    }

    @Test
    void globalExceptionHandler_mapsTimeoutTo504AndUnexpectedErrorTo500WithoutLeaks() throws Exception {
        DynamicTripOrchestrator mockOrchestrator = mock(DynamicTripOrchestrator.class);
        MockMvc standalone = MockMvcBuilders.standaloneSetup(new TripController(mockOrchestrator))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        String validBody = """
                { "destination": "Goa", "numberOfDays": 2, "budget": 10000 }
                """;

        when(mockOrchestrator.plan(any()))
                .thenThrow(new RuntimeException("upstream failed", new SocketTimeoutException("read timed out")));

        standalone.perform(post("/trips/plan")
                        .header("X-Request-Id", "timeout-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isGatewayTimeout())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("X-Request-Id", "timeout-1"))
                .andExpect(jsonPath("$.title").value("Gateway Timeout"))
                .andExpect(content().string(not(containsString("SocketTimeoutException"))));

        doThrow(new RuntimeException("JDBC password=supersecret stacktrace leak"))
                .when(mockOrchestrator).plan(any());

        standalone.perform(post("/trips/plan")
                        .header("X-Request-Id", "boom-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("X-Request-Id", "boom-1"))
                .andExpect(jsonPath("$.title").value("Internal Server Error"))
                .andExpect(content().string(not(containsString("supersecret"))))
                .andExpect(content().string(not(containsString("JDBC"))));
    }
}
