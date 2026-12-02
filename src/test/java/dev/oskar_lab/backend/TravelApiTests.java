package dev.oskar_lab.backend;

import dev.oskar_lab.backend.auth.*;
import dev.oskar_lab.backend.storage.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.*;
import tools.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"auth.bridge-secret=synthetic-travel-test-bridge-at-least-32-characters",
        "spring.servlet.multipart.max-file-size=5MB", "spring.servlet.multipart.max-request-size=6MB", "server.tomcat.max-swallow-size=6MB"})
class TravelApiTests {
    private static final String BRIDGE = "synthetic-travel-test-bridge-at-least-32-characters";
    @Value("${local.server.port}") int port;
    @MockitoBean OrbitStorageClient orbit;
    private final Map<UUID, byte[]> cloudFiles = new java.util.concurrent.ConcurrentHashMap<>();
    private void configureCloud() {
        when(orbit.upload(anyString(), anyString(), anyString(), any(byte[].class))).thenAnswer(call -> {
            UUID id = UUID.randomUUID(); byte[] bytes = call.getArgument(3); cloudFiles.put(id, bytes.clone());
            return new OrbitStorageClient.StoredFile(id, call.getArgument(2), bytes.length);
        });
        when(orbit.download(anyString(), any(UUID.class), anyLong(), anyString())).thenAnswer(call -> cloudFiles.get(call.getArgument(1)));
    }
    @Autowired AccountRepository accounts;
    @Autowired AccountService accountService;
    private final ObjectMapper json = new ObjectMapper();
    private UUID owner;

    @BeforeEach void setup() { configureCloud(); owner = account(false).id; }

    private Account account(boolean verified) {
        Account account = new Account();
        account.username = UUID.randomUUID().toString().substring(0, 30);
        account.usernameKey = account.username;
        account.email = account.username + "@example.invalid";
        account.termsAcceptedAt = Instant.now();
        if (verified) account.verifiedEmail = account.email;
        return accounts.saveAndFlush(account);
    }

    private HttpResponse<String> call(String method, String path, String body, UUID user) throws Exception {
        return call(method, path, body, user, true);
    }

    private HttpResponse<String> call(String method, String path, String body, UUID user, boolean trusted) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/internal/travel/trips" + path))
            .header("Content-Type", "application/json");
        if (trusted) builder.header("X-Auth-Bridge", BRIDGE);
        if (user != null) builder.header("X-User-Id", user.toString());
        return HttpClient.newHttpClient().send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private ObjectNode tripInput() {
        var input = json.createObjectNode();
        input.put("title", "Synthetic journey"); input.put("startDate", "2030-12-01"); input.put("endDate", "2030-12-10"); input.put("version", 0);
        return input;
    }

    private String createTrip() throws Exception {
        var response = call("POST", "", tripInput().toString(), owner);
        assertEquals(201, response.statusCode(), response.body());
        return "/" + json.readTree(response.body()).get("id").asText();
    }

    private ObjectNode entryInput(String type) {
        var input = json.createObjectNode(); input.put("type", type); input.put("title", "Synthetic booking"); input.put("version", 0);
        var points = input.putArray("points");
        String[] roles = switch(type) {
            case "FLIGHT", "BOAT", "TRAIN", "BUS", "TRANSFER" -> new String[]{"DEPARTURE", "ARRIVAL"};
            case "HOTEL", "APARTMENT" -> new String[]{"CHECK_IN", "CHECK_OUT"};
            default -> new String[]{"START"};
        };
        for (int i = 0; i < roles.length; i++) {
            var point = points.addObject(); point.put("role", roles[i]); point.put("date", i == 0 ? "2030-12-02" : "2030-12-05");
            point.put("time", "10:00:00"); point.put("timeZone", "Asia/Bangkok"); point.put("timeMeaning", "EXACT");
            point.put("placeName", "Synthetic place"); point.put("address", "Synthetic address");
        }
        return input;
    }

    private String createEntry(String trip, String type) throws Exception {
        var response = call("POST", trip + "/entries", entryInput(type).toString(), owner);
        assertEquals(201, response.statusCode(), response.body());
        return trip + "/entries/" + json.readTree(response.body()).get("id").asText();
    }

    private String invite(String trip, String email) throws Exception {
        var input = json.createObjectNode().put("email", email);
        var response = call("POST", trip + "/viewers", input.toString(), owner);
        assertEquals(201, response.statusCode(), response.body());
        return json.readTree(response.body()).get("id").asText();
    }

    @Test void isolatesTripsAndRejectsMissingOrForgedCallers() throws Exception {
        var trip = createTrip();
        UUID other = account(false).id;
        assertEquals(404, call("GET", trip, null, other).statusCode());
        assertEquals(0, json.readTree(call("GET", "", null, other).body()).get("trips").size());
        assertEquals(403, call("GET", trip, null, owner, false).statusCode());
        assertEquals(400, call("GET", trip, null, null).statusCode());
        assertEquals(401, call("GET", trip, null, UUID.randomUUID()).statusCode());
        assertEquals(400, call("GET", "/not-a-uuid", null, owner).statusCode());
        assertEquals(400, call("POST", "", "{", owner).statusCode());
        assertEquals(400, call("GET", "?page=-1", null, owner).statusCode());
        var loaded = call("GET", trip, null, owner);
        assertEquals("private, no-store", loaded.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(owner.toString(), json.readTree(loaded.body()).get("ownerId").asText());
    }

    @Test void sharesReadOnlyByVerifiedEmailAndRevokesEveryRead() throws Exception {
        var trip = createTrip();
        var entry = createEntry(trip, "FLIGHT");
        Account viewer = account(true);
        String grant = invite(trip, "  " + viewer.email.toUpperCase(Locale.ROOT) + "  ");
        assertEquals(409, call("POST", trip + "/viewers", json.createObjectNode().put("email", viewer.email).toString(), owner).statusCode());
        assertEquals(200, call("GET", entry, null, viewer.id).statusCode());
        assertFalse(json.readTree(call("GET", trip, null, viewer.id).body()).get("canEdit").asBoolean());
        assertEquals(1, json.readTree(call("GET", "", null, viewer.id).body()).get("trips").size());
        assertEquals(403, call("PUT", trip, tripInput().toString(), viewer.id).statusCode());
        assertEquals(403, call("POST", trip + "/entries", entryInput("ACTIVITY").toString(), viewer.id).statusCode());
        assertEquals(403, call("GET", trip + "/viewers", null, viewer.id).statusCode());
        assertEquals(403, call("DELETE", trip + "/viewers/" + grant, null, viewer.id).statusCode());
        assertEquals(403, call("DELETE", entry + "?version=0", null, viewer.id).statusCode());
        assertEquals(204, call("DELETE", trip + "/viewers/" + grant, null, owner).statusCode());
        assertEquals(404, call("GET", entry, null, viewer.id).statusCode());
        assertEquals(0, json.readTree(call("GET", "", null, viewer.id).body()).get("trips").size());
    }

    @Test void cannotClaimAnInvitationByRegisteringAnUnverifiedAddress() throws Exception {
        var trip = createTrip();
        Account unverified = account(false);
        invite(trip, unverified.email);
        assertEquals(404, call("GET", trip, null, unverified.id).statusCode());
        assertEquals(0, json.readTree(call("GET", "", null, unverified.id).body()).get("trips").size());
    }

    @Test void acceptsInvitationsCreatedBeforeTheAccountExistsAfterVerifiedOnboarding() throws Exception {
        var trip = createTrip();
        String address = UUID.randomUUID() + "@example.invalid";
        invite(trip, address);
        var login = accountService.google(Map.of("subject", UUID.randomUUID().toString(), "email", address, "emailVerified", true));
        var identity = accountService.complete((String) login.get("token"), Map.of("username", "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 20),
            "acceptTerms", true, "termsVersion", AccountService.TERMS_VERSION));
        assertEquals(200, call("GET", trip, null, UUID.fromString((String)identity.get("id"))).statusCode());
    }

    @Test void rejectsStaleTripAndPointOnlyEditsAndKeepsOtherActivitiesIndependent() throws Exception {
        var trip = createTrip();
        var input = tripInput(); input.put("title", "Updated journey");
        assertEquals(200, call("PUT", trip, input.toString(), owner).statusCode());
        assertEquals(409, call("PUT", trip, input.toString(), owner).statusCode());
        assertEquals(409, call("DELETE", trip + "?version=0", null, owner).statusCode());
        var hotel = createEntry(trip, "HOTEL");
        var activity = entryInput("ACTIVITY"); ((ObjectNode)activity.get("points").get(0)).put("date", "2030-12-03");
        assertEquals(201, call("POST", trip + "/entries", activity.toString(), owner).statusCode());
        var hotelInput = entryInput("HOTEL"); ((ObjectNode)hotelInput.get("points").get(0)).put("time", "15:00:00");
        assertEquals(200, call("PUT", hotel, hotelInput.toString(), owner).statusCode());
        assertEquals(409, call("PUT", hotel, hotelInput.toString(), owner).statusCode());
        var loaded = json.readTree(call("GET", hotel, null, owner).body());
        assertEquals("15:00:00", loaded.get("points").get(0).get("time").asText());
        assertEquals(2, json.readTree(call("GET", trip + "/entries", null, owner).body()).get("entries").size());
        var otherTrip = createTrip();
        assertEquals(404, call("GET", otherTrip + "/entries/" + loaded.get("id").asText(), null, owner).statusCode());
    }

    @Test void validatesEveryBookingKindAndNestedInputs() throws Exception {
        var trip = createTrip();
        for (var type : List.of("FLIGHT", "BOAT", "TRAIN", "BUS", "TRANSFER", "HOTEL", "APARTMENT", "ACTIVITY", "RESTAURANT", "TOUR")) createEntry(trip, type);
        var invalid = entryInput("FLIGHT"); invalid.withArray("points").remove(1);
        assertEquals(400, call("POST", trip + "/entries", invalid.toString(), owner).statusCode());
        invalid = entryInput("FLIGHT"); invalid.withArray("points").set(1, json.nullNode());
        assertEquals(400, call("POST", trip + "/entries", invalid.toString(), owner).statusCode());
        invalid = entryInput("ACTIVITY"); ((ObjectNode)invalid.get("points").get(0)).put("timeZone", "not-a-zone");
        assertEquals(400, call("POST", trip + "/entries", invalid.toString(), owner).statusCode());
        var dates = tripInput(); dates.put("endDate", "2029-01-01");
        assertEquals(400, call("POST", "", dates.toString(), owner).statusCode());
        assertEquals(400, call("POST", trip + "/viewers", "{\"email\":\"invalid\"}", owner).statusCode());
    }

    @Test void paginatesWithoutExposingOtherTrips() throws Exception {
        for (int i = 0; i < 21; i++) createTrip();
        var first = json.readTree(call("GET", "", null, owner).body());
        assertEquals(20, first.get("trips").size()); assertTrue(first.get("hasMore").asBoolean());
        assertEquals(1, json.readTree(call("GET", "?page=1", null, owner).body()).get("trips").size());
        assertEquals(0, json.readTree(call("GET", "?page=1", null, account(false).id).body()).get("trips").size());
    }

    private HttpResponse<String> upload(String entry, UUID user, String filename, String type, byte[] bytes, String query) throws Exception {
        String boundary = "synthetic-travel-boundary";
        byte[] header = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\nContent-Type: " + type + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] footer = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        var body = new java.io.ByteArrayOutputStream(); body.write(header); body.write(bytes); body.write(footer);
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/internal/travel/trips" + entry + "/attachments" + query))
            .header("X-Auth-Bridge", BRIDGE).header("X-User-Id", user.toString()).header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test void protectsUploadsDownloadsAndDeletionAndRemovesAllTripData() throws Exception {
        var trip = createTrip(); var entry = createEntry(trip, "FLIGHT");
        byte[] pdf = "%PDF-1.7 synthetic fixture".getBytes(StandardCharsets.UTF_8);
        var created = upload(entry, owner, "ticket.pdf", "application/pdf", pdf, "?pointRole=DEPARTURE");
        assertEquals(201, created.statusCode(), created.body());
        var attachment = entry + "/attachments/" + json.readTree(created.body()).get("id").asText();
        Account viewer = account(true); String grant = invite(trip, viewer.email);
        var response = call("GET", attachment, null, viewer.id);
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(new String(pdf, StandardCharsets.UTF_8), response.body());
        assertTrue(response.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment;"));
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertEquals("sandbox", response.headers().firstValue("Content-Security-Policy").orElseThrow());
        assertEquals(403, upload(entry, viewer.id, "ticket.pdf", "application/pdf", pdf, "").statusCode());
        assertEquals(403, call("DELETE", attachment, null, viewer.id).statusCode());
        assertEquals(404, call("GET", attachment, null, account(false).id).statusCode());
        call("DELETE", trip + "/viewers/" + grant, null, owner);
        assertEquals(404, call("GET", attachment, null, viewer.id).statusCode());
        assertEquals(204, call("DELETE", trip + "?version=0", null, owner).statusCode());
        assertEquals(404, call("GET", attachment, null, owner).statusCode());
        assertEquals(404, call("GET", trip, null, owner).statusCode());
    }

    @Test void rejectsUnsafeFilesAndCrossEntryDocumentIds() throws Exception {
        var trip = createTrip(); var entry = createEntry(trip, "FLIGHT");
        byte[] pdf = "%PDF-1.7 synthetic fixture".getBytes(StandardCharsets.UTF_8);
        assertEquals(415, upload(entry, owner, "fake.pdf", "application/pdf", "<script>no</script>".getBytes(StandardCharsets.UTF_8), "").statusCode());
        assertEquals(415, upload(entry, owner, "file.svg", "image/svg+xml", "<svg/>".getBytes(StandardCharsets.UTF_8), "").statusCode());
        assertEquals(400, upload(entry, owner, "../ticket.pdf", "application/pdf", pdf, "").statusCode());
        assertEquals(400, upload(entry, owner, "ticket.pdf", "application/pdf", pdf, "?pointRole=CHECK_IN").statusCode());
        assertEquals(413, upload(entry, owner, "large.pdf", "application/pdf", new byte[5 * 1024 * 1024 + 1], "").statusCode());
        var uploaded = upload(entry, owner, "ticket.pdf", "application/pdf", pdf, "");
        String id = json.readTree(uploaded.body()).get("id").asText();
        var other = createEntry(trip, "ACTIVITY");
        assertEquals(404, call("GET", other + "/attachments/" + id, null, owner).statusCode());
        assertEquals(204, call("DELETE", entry + "/attachments/" + id, null, owner).statusCode());
        assertEquals(0, json.readTree(call("GET", entry + "/attachments", null, owner).body()).size());
    }
    @Test void storesPrivateBookingSourcesAndPreservesThemForOlderClients() throws Exception {
        String trip = createTrip();
        ObjectNode input = entryInput("HOTEL");
        input.put("bookingSource", " Booking.com ");
        ((ObjectNode) input.withArray("points").get(0)).put("timelineTime", "17:00:00");
        var created = call("POST", trip + "/entries", input.toString(), owner);
        assertEquals(201, created.statusCode());
        var body = json.readTree(created.body());
        String entry = trip + "/entries/" + body.get("id").asText();
        assertEquals("Booking.com", body.get("bookingSource").asText());
        assertEquals("17:00:00", body.get("points").get(0).get("timelineTime").asText());
        assertTrue(body.get("points").get(0).get("timelineUtcOffset").isTextual());
        assertEquals(404, call("GET", entry, null, account(false).id).statusCode());
        input.remove("bookingSource");
        input.put("version", body.get("version").asLong());
        var updated = call("PUT", entry, input.toString(), owner);
        assertEquals(200, updated.statusCode());
        assertEquals("Booking.com", json.readTree(updated.body()).get("bookingSource").asText());
        input.put("version", json.readTree(updated.body()).get("version").asLong());
        input.put("bookingSource", "");
        assertEquals("", json.readTree(call("PUT", entry, input.toString(), owner).body()).get("bookingSource").asText());
        input.put("bookingSource", "x".repeat(161));
        assertEquals(400, call("POST", trip + "/entries", input.toString(), owner).statusCode());
    }

    @Test void storesStationEmbedLinksAndRejectsUnsafeSources() throws Exception {
        String trip = createTrip();
        ObjectNode input = entryInput("ACTIVITY");
        String embed = "https://www.google.com/maps/embed?pb=!1m18!synthetic";
        ((ObjectNode) input.withArray("points").get(0)).put("mapEmbedUrl", embed);
        var created = call("POST", trip + "/entries", input.toString(), owner);
        assertEquals(201, created.statusCode(), created.body());
        var body = json.readTree(created.body());
        assertEquals(embed, body.get("points").get(0).get("mapEmbedUrl").asText());
        String entry = trip + "/entries/" + body.get("id").asText();
        assertEquals(404, call("GET", entry, null, account(false).id).statusCode());
        var read = json.readTree(call("GET", entry, null, owner).body());
        assertEquals(embed, read.get("points").get(0).get("mapEmbedUrl").asText());
        ((ObjectNode) input.withArray("points").get(0)).put("mapEmbedUrl", "https://evil.invalid/maps/embed?pb=x");
        assertEquals(400, call("POST", trip + "/entries", input.toString(), owner).statusCode());
    }

    private ObjectNode packingInput() {
        var input = json.createObjectNode(); input.put("version", 0);
        var person = input.putArray("people").addObject(); person.put("id", UUID.randomUUID().toString()); person.put("name", "Example traveler");
        var group = person.putArray("groups").addObject(); group.put("id", UUID.randomUUID().toString()); group.put("name", "Hygiene");
        var item = group.putArray("items").addObject(); item.put("id", UUID.randomUUID().toString()); item.put("name", "Toothbrush"); item.put("checked", false);
        return input;
    }

    @Test void persistsPackingChecksAndRejectsStaleEdits() throws Exception {
        String path = createTrip() + "/packing";
        assertEquals(0, json.readTree(call("GET", path, null, owner).body()).path("people").size());
        var input = packingInput();
        var response = call("PUT", path, input.toString(), owner);
        assertEquals(200, response.statusCode(), response.body());
        var saved = (ObjectNode) json.readTree(response.body());
        assertEquals(1, saved.path("version").asLong());
        assertEquals(409, call("PUT", path, input.toString(), owner).statusCode());
        ((ObjectNode) saved.path("people").get(0).path("groups").get(0).path("items").get(0)).put("checked", true);
        assertEquals(200, call("PUT", path, saved.toString(), owner).statusCode());
        var reloaded = (ObjectNode) json.readTree(call("GET", path, null, owner).body());
        assertTrue(reloaded.path("people").get(0).path("groups").get(0).path("items").get(0).path("checked").asBoolean());
        ((ObjectNode) reloaded.path("people").get(0)).put("name", "Renamed traveler");
        ((ObjectNode) reloaded.path("people").get(0)).putArray("groups");
        assertEquals(200, call("PUT", path, reloaded.toString(), owner).statusCode());
        var latest = json.readTree(call("GET", path, null, owner).body());
        assertEquals("Renamed traveler", latest.path("people").get(0).path("name").asText());
        assertEquals(0, latest.path("people").get(0).path("groups").size());
    }

    @Test void enforcesPackingTripPermissionsAndPrivateCaching() throws Exception {
        String trip = createTrip(), path = trip + "/packing";
        var input = packingInput();
        assertEquals(403, call("GET", path, null, owner, false).statusCode());
        assertEquals(404, call("GET", path, null, account(false).id).statusCode());
        assertEquals(404, call("PUT", path, input.toString(), account(false).id).statusCode());
        var viewer = account(true);
        assertEquals(201, call("POST", trip + "/viewers", "{\"email\":\"" + viewer.email + "\"}", owner).statusCode());
        var read = call("GET", path, null, viewer.id);
        assertEquals(200, read.statusCode()); assertEquals("private, no-store", read.headers().firstValue("Cache-Control").orElse(""));
        assertEquals(403, call("PUT", path, input.toString(), viewer.id).statusCode());
    }

    @Test void rejectsInvalidPackingNamesIdsAndCrossTripRowReuse() throws Exception {
        String path = createTrip() + "/packing";
        var input = packingInput();
        ((ObjectNode) input.path("people").get(0)).put("name", " ");
        assertEquals(400, call("PUT", path, input.toString(), owner).statusCode());
        input = packingInput();
        ((ObjectNode) input.path("people").get(0).path("groups").get(0)).put("id", input.path("people").get(0).path("id").asText());
        assertEquals(400, call("PUT", path, input.toString(), owner).statusCode());
        input = packingInput();
        assertEquals(200, call("PUT", path, input.toString(), owner).statusCode());
        String other = createTrip() + "/packing";
        assertEquals(409, call("PUT", other, input.toString(), owner).statusCode());
        assertEquals(0, json.readTree(call("GET", other, null, owner).body()).path("people").size());
    }

    @Test void rejectsConcurrentPackingWritesAndExcessiveLists() throws Exception {
        String path = createTrip() + "/packing";
        var input = packingInput();
        var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try { return call("PUT", path, input.toString(), owner).statusCode(); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        var second = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try { return call("PUT", path, input.toString(), owner).statusCode(); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        assertEquals(List.of(200, 409), java.util.stream.Stream.of(first.join(), second.join()).sorted().toList());
        var excessive = json.createObjectNode(); excessive.put("version", 1);
        var people = excessive.putArray("people");
        for (int n = 0; n < 13; n++) {
            var person = people.addObject(); person.put("id", UUID.randomUUID().toString()); person.put("name", "Example"); person.putArray("groups");
        }
        assertEquals(400, call("PUT", path, excessive.toString(), owner).statusCode());
    }

    @Test void storesPrivateSavedLinksAndEnforcesVersionsAndTripBoundaries() throws Exception {
        String trip = createTrip(), path = trip + "/saved";
        String input = "{\"title\":\"Example place\",\"url\":\"https://www.instagram.com/reel/example/\",\"notes\":\"Example note\",\"version\":0}";
        var response = call("POST", path, input, owner);
        assertEquals(201, response.statusCode(), response.body());
        var saved = (ObjectNode) json.readTree(response.body()); String itemPath = path + "/" + saved.path("id").asText();
        assertEquals(1, json.readTree(call("GET", path, null, owner).body()).path("places").size());
        assertEquals(404, call("GET", path, null, account(false).id).statusCode());
        assertEquals(404, call("PUT", createTrip() + "/saved/" + saved.path("id").asText(), input, owner).statusCode());
        var viewer = account(true);
        call("POST", trip + "/viewers", "{\"email\":\"" + viewer.email + "\"}", owner);
        assertEquals(200, call("GET", path, null, viewer.id).statusCode());
        assertEquals(403, call("POST", path, input, viewer.id).statusCode());
        saved.put("title", "Updated place");
        assertEquals(200, call("PUT", itemPath, saved.toString(), owner).statusCode());
        assertEquals(409, call("PUT", itemPath, saved.toString(), owner).statusCode());
        assertEquals(409, call("DELETE", itemPath + "?version=0", null, owner).statusCode());
        assertEquals(204, call("DELETE", itemPath + "?version=1", null, owner).statusCode());
    }

    @Test void savedReferencesAndHeartsArePrivatePerAccountAndIdempotent() throws Exception {
        String trip=createTrip(), path=trip+"/saved";
        var input=json.createObjectNode(); input.put("title","Synthetic attraction");input.put("version",0);
        input.put("mapsUrl","https://www.google.com/maps/search/?api=1&query=Example");
        var refs=input.putArray("references");refs.addObject().put("title","Reel").put("url","https://www.instagram.com/reel/example/");
        refs.addObject().put("title","Official").put("url","https://example.invalid/place");
        var created=call("POST",path,input.toString(),owner);assertEquals(201,created.statusCode(),created.body());
        String item=path+"/"+json.readTree(created.body()).path("id").asText();
        assertEquals(2,json.readTree(created.body()).path("references").size());
        var viewer=account(true);call("POST",trip+"/viewers","{\"email\":\""+viewer.email+"\"}",owner);
        for(int n=0;n<2;n++)assertEquals(1,json.readTree(call("PUT",item+"/heart","{\"liked\":true}",owner).body()).path("heartCount").asInt());
        var liked=json.readTree(call("PUT",item+"/heart","{\"liked\":true}",viewer.id).body());assertEquals(2,liked.path("heartCount").asInt());assertTrue(liked.path("liked").asBoolean());
        assertEquals(404,call("PUT",item+"/heart","{\"liked\":true}",account(false).id).statusCode());
        assertEquals(1,json.readTree(call("PUT",item+"/heart","{\"liked\":false}",owner).body()).path("heartCount").asInt());
        assertEquals(403,call("PUT",item,input.toString(),viewer.id).statusCode());
        refs.get(0).toString();
        ((ObjectNode)refs.get(0)).put("url","javascript:alert(1)");assertEquals(400,call("POST",path,input.toString(),owner).statusCode());
    }

    @Test void rejectsActiveAndCredentialBearingSavedUrlsAndInvalidPages() throws Exception {
        String path = createTrip() + "/saved";
        for (String url : List.of("javascript:alert(1)", "data:text/html,x", "https://user:password@example.invalid/", "file:///tmp/private")) {
            var input = json.createObjectNode(); input.put("title", "Example"); input.put("url", url); input.put("version", 0);
            assertEquals(400, call("POST", path, input.toString(), owner).statusCode());
        }
        assertEquals(400, call("GET", path + "?page=-1", null, owner).statusCode());
        assertEquals(403, call("GET", path, null, owner, false).statusCode());
    }

    @Test void storesPlansForEveryBookingTypeWithoutChangingBookedInstants() throws Exception {
        String trip = createTrip();
        for (String type : List.of("FLIGHT", "BOAT", "HOTEL", "ACTIVITY")) {
            var input = entryInput(type);
            var point = (ObjectNode) input.path("points").get(0);
            point.put("timelineTime", "07:00:00"); point.put("timelineDate", "2030-12-01");
            var response = call("POST", trip + "/entries", input.toString(), owner);
            assertEquals(201, response.statusCode(), response.body());
            var entry = (ObjectNode) json.readTree(response.body());
            var saved = entry.path("points").get(0);
            assertEquals("2030-12-02", saved.path("date").asText());
            assertEquals("10:00:00", saved.path("time").asText());
            assertEquals("2030-12-01", saved.path("timelineDate").asText());
            assertEquals("07:00:00", saved.path("timelineTime").asText());
            String path = trip + "/entries/" + entry.path("id").asText();
            var cleared = (ObjectNode) entry.path("points").get(0);
            cleared.putNull("timelineTime"); cleared.putNull("timelineDate"); cleared.putNull("timelineUtcOffset");
            assertEquals(200, call("PUT", path, entry.toString(), owner).statusCode());
            var reloaded = json.readTree(call("GET", path, null, owner).body()).path("points").get(0);
            assertTrue(reloaded.path("timelineDate").isNull()); assertEquals("10:00:00", reloaded.path("time").asText());
        }
    }
}
