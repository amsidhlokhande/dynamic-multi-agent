package com.amsidh.mvc.controller;

import com.amsidh.mvc.dto.TripRequest;
import com.amsidh.mvc.dto.TripResponse;
import com.amsidh.mvc.service.DynamicTripOrchestrator;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/trips")
public class TripController {

    private final DynamicTripOrchestrator orchestrator;

    public TripController(
            DynamicTripOrchestrator orchestrator
    ) {
        this.orchestrator = orchestrator;
    }

    @PostMapping("/plan")
    public TripResponse plan(
            @RequestBody TripRequest request
    ) {
        return orchestrator.plan(request);
    }
}