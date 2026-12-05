package com.rally;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Testing Plan section 3.3, "Black-Box & REST Integration Testing: API & Validation"
 * (TC-BB-01 to TC-BB-09).
 *
 * <p>Every case goes through real HTTP to the full Spring Boot application started on a random
 * port (see {@link SpringTestSupport}), so request parsing, validation, the error handler, and
 * the database are all exercised. Cases are written from the specification only: they check
 * status codes and the JSON error format, not internal state.
 */
@Tag("black-box")
@Tag("integration")
@Tag("testplan")
@SuppressWarnings({"rawtypes", "unchecked"})
class TestPlanApiTest extends SpringTestSupport {

    static final String PLAN_PASSWORD = "SecurePass1!";
    /** A valid 1 x 1 PNG. */
    static final byte[] PNG = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aE9sAAAAASUVORK5CYII=");
    static final Path IMAGE_DIR = Path.of("./target/test-images");

    @Autowired TestRestTemplate rest;

    // ---------------------------------------------------------------- HTTP helpers

    ResponseEntity<Map> send(HttpMethod method, String path, Object body, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (body != null) headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) headers.setBearerAuth(token);
        return rest.exchange(path, method, new HttpEntity<>(body, headers), Map.class);
    }

    Map registerOverHttp(String prefix) {
        String name = uniqueName(prefix);
        ResponseEntity<Map> response = send(HttpMethod.POST, "/api/auth/register",
            Map.of("username", name, "email", name + "@usc.edu", "password", PLAN_PASSWORD), null);
        assertEquals(201, response.getStatusCode().value(), String.valueOf(response.getBody()));
        return response.getBody();
    }

    String tokenFor(String prefix) {
        return (String) registerOverHttp(prefix).get("token");
    }

    static Map<String, Object> optionJson(String text, boolean correct) {
        return Map.of("text", text, "correct", correct);
    }

    static Map<String, Object> questionJson(String text, int limitSec, int optionCount) {
        List<Map<String, Object>> options = IntStream.range(0, optionCount)
            .mapToObj(i -> optionJson("Option " + (i + 1), i == 0)).toList();
        return Map.of("text", text, "type", "SINGLE", "timeLimitSec", limitSec, "options", options);
    }

    static Map<String, Object> quizJson(String title, Map<String, Object> question) {
        return Map.of("title", title, "description", "Black-box test", "questions", List.of(question));
    }

    ResponseEntity<Map> upload(byte[] bytes, String filename, String contentType, String token) {
        HttpHeaders partHeaders = new HttpHeaders();
        partHeaders.setContentType(MediaType.parseMediaType(contentType));
        ByteArrayResource resource = new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return filename;
            }
        };
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("file", new HttpEntity<>(resource, partHeaders));
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        if (token != null) headers.setBearerAuth(token);
        return rest.exchange("/api/images", HttpMethod.POST, new HttpEntity<>(form, headers), Map.class);
    }

    static void assertError(ResponseEntity<Map> response, int status, String code) {
        assertEquals(status, response.getStatusCode().value(), String.valueOf(response.getBody()));
        assertEquals(code, response.getBody().get("code"));
        assertFalse(String.valueOf(response.getBody().get("message")).isBlank(), "every error has a message");
    }

    static long imageFileCount() throws IOException {
        if (!Files.isDirectory(IMAGE_DIR)) return 0;
        try (Stream<Path> files = Files.list(IMAGE_DIR)) {
            return files.count();
        }
    }

    // ---------------------------------------------------------------- TC-BB-01
    @Test
    @DisplayName("TC-BB-01: valid registration returns 201 Created with a working JWT")
    void validRegistration() {
        String name = uniqueName("testuser");
        ResponseEntity<Map> response = send(HttpMethod.POST, "/api/auth/register",
            Map.of("username", name, "email", name + "@usc.edu", "password", PLAN_PASSWORD), null);

        assertEquals(201, response.getStatusCode().value(), String.valueOf(response.getBody()));
        String token = (String) response.getBody().get("token");
        assertNotNull(token);
        assertTrue(token.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"), "header.payload.signature: " + token);
        Map user = (Map) response.getBody().get("user");
        assertEquals(name.toLowerCase(Locale.ROOT), user.get("username"));
        assertFalse(response.getBody().toString().contains(PLAN_PASSWORD), "the password is never echoed");

        ResponseEntity<Map> me = send(HttpMethod.GET, "/api/auth/me", null, token);
        assertEquals(200, me.getStatusCode().value(), "the returned token is accepted");
        assertEquals(user.get("id"), me.getBody().get("id"));
    }

    // ---------------------------------------------------------------- TC-BB-02
    @Test
    @DisplayName("TC-BB-02: registering an existing username returns 409 Conflict with error JSON")
    void duplicateUsername() {
        String existing = (String) ((Map) registerOverHttp("taken").get("user")).get("username");

        ResponseEntity<Map> sameName = send(HttpMethod.POST, "/api/auth/register",
            Map.of("username", existing, "email", uniqueName("other") + "@usc.edu", "password", PLAN_PASSWORD), null);
        assertError(sameName, 409, "CONFLICT");

        ResponseEntity<Map> differentCase = send(HttpMethod.POST, "/api/auth/register",
            Map.of("username", existing.toUpperCase(Locale.ROOT), "email", uniqueName("case") + "@usc.edu", "password", PLAN_PASSWORD), null);
        assertError(differentCase, 409, "CONFLICT");
    }

    // ---------------------------------------------------------------- TC-BB-03
    @Test
    @DisplayName("TC-BB-03: a question with only 1 option returns 400 Bad Request with a validation message")
    void quizWithOneOption() {
        String token = tokenFor("bb03");
        ResponseEntity<Map> response = send(HttpMethod.POST, "/api/quizzes",
            quizJson("Too few options", questionJson("Pick one", 20, 1)), token);

        assertError(response, 400, "INVALID_INPUT");
        assertTrue(response.getBody().get("message").toString().contains("options"),
            "the message names the invalid field: " + response.getBody().get("message"));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        List saved = rest.exchange("/api/quizzes", HttpMethod.GET, new HttpEntity<>(headers), List.class).getBody();
        assertEquals(List.of(), saved, "the invalid quiz was not saved");
    }

    @ParameterizedTest(name = "{0} option(s), {1} s limit -> HTTP {2}")
    @DisplayName("TC-BB-03 boundaries: 2-4 options and 5-120 second limits are accepted; 1, 5 options and 4, 121 seconds are not")
    @CsvSource({
        "1,  20, 400",
        "2,  20, 200",
        "4,  20, 200",
        "5,  20, 400",
        "2,   4, 400",
        "2,   5, 200",
        "2, 120, 200",
        "2, 121, 400",
    })
    void quizBoundaries(int optionCount, int limitSec, int expectedStatus) {
        ResponseEntity<Map> response = send(HttpMethod.POST, "/api/quizzes",
            quizJson("Boundary", questionJson("Boundary question", limitSec, optionCount)), tokenFor("bound"));
        assertEquals(expectedStatus, response.getStatusCode().value(), String.valueOf(response.getBody()));
        if (expectedStatus == 400) assertEquals("INVALID_INPUT", response.getBody().get("code"));
    }

    // ---------------------------------------------------------------- TC-BB-04
    @Test
    @DisplayName("TC-BB-04: editing a quiz already used in a completed game leaves that game's history unchanged")
    void quizImmutableAfterCompletedGame() throws Exception {
        Map registered = registerOverHttp("bb04");
        String token = (String) registered.get("token");
        Models.User owner = auth.token(token);
        Map created = send(HttpMethod.POST, "/api/quizzes",
            quizJson("Original title", questionJson("Original question?", 20, 2)), token).getBody();
        long quizId = ((Number) created.get("id")).longValue();
        long correctOption = ((Number) ((Map) ((List) ((Map) ((List) created.get("questions")).get(0)).get("options")).get(0)).get("id")).longValue();

        // Play the quiz to completion through the real game engine and history service.
        GameSession game = games.create(quizId, owner);
        WebSocketSession host = openSocket();
        WebSocketSession player = openSocket();
        game.connectHost(host, owner);
        game.join(player, "Player", null);
        game.command(host, "START", -1, Set.of());
        game.command(player, "ANSWER", 0, Set.of(correctOption));
        game.command(host, "NEXT", 0, Set.of());
        assertEquals("COMPLETED", game.phase);
        assertTrue(game.historySaved);
        long historyId = game.historyId;

        // The owner edits the quiz.
        ResponseEntity<Map> edited = send(HttpMethod.PUT, "/api/quizzes/" + quizId,
            quizJson("Edited title", questionJson("Edited question?", 30, 3)), token);
        assertEquals(200, edited.getStatusCode().value(), String.valueOf(edited.getBody()));
        assertEquals("Edited title", edited.getBody().get("title"));

        // The completed game's record still shows the quiz exactly as it was played.
        Map detail = send(HttpMethod.GET, "/api/history/" + historyId, null, token).getBody();
        Map snapshot = (Map) detail.get("quiz");
        assertEquals("Original title", snapshot.get("title"));
        Map playedQuestion = (Map) ((List) snapshot.get("questions")).get(0);
        assertEquals("Original question?", playedQuestion.get("text"));
        assertEquals(2, ((List) playedQuestion.get("options")).size());
        assertEquals("COMPLETED", detail.get("status"));

        // NOTE: The Testing Plan expects the PUT to clone the quiz and return a NEW id.
        // The implementation instead edits in place and protects history with an immutable
        // JSON snapshot taken when the game is saved. This assertion records the current
        // behavior; change it if the team implements clone-on-edit.
        assertEquals(quizId, ((Number) edited.getBody().get("id")).longValue());

        // Only the owner may edit.
        assertError(send(HttpMethod.PUT, "/api/quizzes/" + quizId,
            quizJson("Hijack", questionJson("Hijack?", 20, 2)), tokenFor("bb04x")), 404, "NOT_FOUND");
    }

    static WebSocketSession openSocket() {
        WebSocketSession socket = mock(WebSocketSession.class);
        when(socket.isOpen()).thenReturn(true);
        when(socket.getId()).thenReturn(UUID.randomUUID().toString());
        return socket;
    }

    // ---------------------------------------------------------------- TC-BB-05
    @Test
    @DisplayName("TC-BB-05: GET /api/quizzes without a Bearer token returns 401 Unauthorized")
    void unauthorizedAccess() {
        assertError(send(HttpMethod.GET, "/api/quizzes", null, null), 401, "UNAUTHORIZED");
        assertError(send(HttpMethod.GET, "/api/quizzes", null, "not.a.jwt"), 401, "UNAUTHORIZED");
        String tampered = tokenFor("bb05");
        tampered = tampered.substring(0, tampered.length() - 2) + (tampered.endsWith("AA") ? "BB" : "AA");
        assertError(send(HttpMethod.GET, "/api/quizzes", null, tampered), 401, "UNAUTHORIZED");
    }

    // ---------------------------------------------------------------- TC-BB-06
    @Test
    @DisplayName("TC-BB-06: a user cannot update, read, or delete another user's private quiz, and the quiz is unchanged")
    void forbiddenQuizAccess() {
        String ownerToken = tokenFor("bb06owner");
        String intruderToken = tokenFor("bb06intruder");
        Map created = send(HttpMethod.POST, "/api/quizzes",
            quizJson("Private quiz", questionJson("Secret?", 20, 2)), ownerToken).getBody();
        String path = "/api/quizzes/" + created.get("id");

        // NOTE: The Testing Plan expects 403 Forbidden. The implementation deliberately answers
        // 404 Not Found so that other users cannot tell which quiz IDs exist (see QUIZ-10 in
        // QuizServiceTest). Either way the request must be refused; this test checks 404.
        assertError(send(HttpMethod.PUT, path, quizJson("Hacked", questionJson("Hacked?", 20, 2)), intruderToken), 404, "NOT_FOUND");
        assertError(send(HttpMethod.GET, path, null, intruderToken), 404, "NOT_FOUND");
        assertError(send(HttpMethod.DELETE, path, null, intruderToken), 404, "NOT_FOUND");

        Map unchanged = send(HttpMethod.GET, path, null, ownerToken).getBody();
        assertEquals("Private quiz", unchanged.get("title"));
    }

    // ---------------------------------------------------------------- TC-BB-07
    @Test
    @DisplayName("TC-BB-07: a PNG under 5 MB returns 200 OK with a stored image URL that serves the same bytes")
    void validImageUpload() {
        String token = tokenFor("bb07");
        for (byte[] image : List.of(PNG, Arrays.copyOf(PNG, 4 * 1024 * 1024))) {
            ResponseEntity<Map> response = upload(image, "picture.png", "image/png", token);
            assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
            String url = (String) response.getBody().get("url");
            assertTrue(url.matches("/images/[0-9a-f-]{36}\\.png"), url);

            ResponseEntity<byte[]> served = rest.getForEntity(url, byte[].class);
            assertEquals(200, served.getStatusCode().value());
            assertArrayEquals(image, served.getBody());
        }
    }

    // ---------------------------------------------------------------- TC-BB-08
    @Test
    @DisplayName("TC-BB-08: an executable renamed to .png is rejected with 400 and nothing is stored")
    void executableDisguisedAsPng() throws Exception {
        String token = tokenFor("bb08");
        byte[] windowsExe = Arrays.copyOf("MZ\u0090\u0000".getBytes(StandardCharsets.ISO_8859_1), 64);
        byte[] linuxElf = Arrays.copyOf(new byte[]{0x7F, 'E', 'L', 'F', 2, 1, 1}, 64);
        byte[] shellScript = "#!/bin/sh\nrm -rf /\n#padding".getBytes(StandardCharsets.UTF_8);
        long before = imageFileCount();

        for (byte[] payload : List.of(windowsExe, linuxElf, shellScript)) {
            assertError(upload(payload, "cute-cat.png", "image/png", token), 400, "INVALID_INPUT");
        }
        assertEquals(before, imageFileCount(), "no rejected file was written to disk");
    }

    // ---------------------------------------------------------------- TC-BB-09
    @Test
    @DisplayName("TC-BB-09: GET /images/../../etc/passwd is refused with 400 or 404 and returns no file contents")
    void pathTraversal() {
        String root = rest.getRootUri();
        for (String path : List.of(
            "/images/../../etc/passwd",
            "/images/%2e%2e/%2e%2e/etc/passwd",
            "/images/..%2F..%2Fetc%2Fpasswd",
            "/images/..%2Fapplication.properties")) {
            ResponseEntity<String> response = rest.getForEntity(URI.create(root + path), String.class);
            int status = response.getStatusCode().value();
            assertTrue(status == 400 || status == 404, path + " returned " + status);
            String body = String.valueOf(response.getBody());
            assertFalse(body.contains("root:"), path + " leaked /etc/passwd");
            assertFalse(body.contains("spring.datasource"), path + " leaked application.properties");
        }
    }
}
