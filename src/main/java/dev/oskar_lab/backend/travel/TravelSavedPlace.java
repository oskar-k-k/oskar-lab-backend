package dev.oskar_lab.backend.travel;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.*;

/** A manually saved place or inspiration link within one private trip. */
@Entity @Table(name = "travel_saved_places")
public class TravelSavedPlace {
    @Id public UUID id = UUID.randomUUID();
    @Column(nullable = false) public UUID tripId;
    @Column(nullable = false, length = 160) public String title;
    @Column(nullable = false, length = 2048) public String url = "";
    @Column(nullable = false, length = 8000) public String notes = "";
    @Column(nullable = false) public Instant createdAt = Instant.now();
    @Column(nullable = false, length = 2048) public String mapsUrl = "";
    @ElementCollection @CollectionTable(name="travel_saved_references", joinColumns=@JoinColumn(name="place_id"))
    @OrderColumn(name="position") public List<SavedReference> references = new ArrayList<>();
    @ElementCollection @CollectionTable(name="travel_saved_hearts", joinColumns=@JoinColumn(name="place_id"))
    @Column(name="user_id") public Set<UUID> hearts = new HashSet<>();
    @Embeddable public static class SavedReference {
        @Column(nullable=false,length=120) public String title;
        @Column(nullable=false,length=2048) public String url;
        public SavedReference() {}
        public SavedReference(String title,String url) {this.title=title;this.url=url;}
    }
    @Version public long version;
}
