package dev.oskar_lab.backend.travel;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.*;
import java.util.*;

/** Private inspiration links are separate from dated bookings and never fetched by the server. */
public final class SavedPlaceDtos {
    private SavedPlaceDtos() {}
    @Schema(name = "TravelSavePlace")
    public record SavePlace(@NotBlank @Size(max = 160) String title, @Size(max = 2048) String url,
                            @Size(max = 8000) String notes, @NotNull @PositiveOrZero Long version,
                            @Size(max = 30) List<@NotNull @jakarta.validation.Valid Reference> references, @Size(max = 2048) String mapsUrl) {
        public SavePlace(String title, String url, String notes, Long version) { this(title,url,notes,version,null,null); }
    }
    @Schema(name = "TravelSavedReference")
    public record Reference(@NotBlank @Size(max = 120) String title, @NotBlank @Size(max = 2048) String url) {}
    @Schema(name = "TravelSavedHeart")
    public record Heart(boolean liked) {}
    @Schema(name = "TravelSavedPlace")
    public record SavedPlace(UUID id, UUID tripId, String title, String url, String notes, long version, List<Reference> references, String mapsUrl, int heartCount, boolean liked) {}
    @Schema(name = "TravelSavedPlacePage")
    public record SavedPlacePage(List<SavedPlace> places, boolean hasMore) {}
}
