package com.amsidh.mvc.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Details for a child traveler (age 0–17).")
public record ChildInfo(
        @Schema(description = "Child's age in years (0–17 inclusive). Required.", example = "4")
        Integer age,
        @Schema(
                description = "Whether the child needs separate accommodation instead of sharing with adults. "
                        + "Children under 5 share an adult room when false; children aged 5+ always require separate bed/room capacity.",
                example = "false"
        )
        boolean separateAccommodation
) {
}
