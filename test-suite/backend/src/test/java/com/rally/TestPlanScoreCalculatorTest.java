package com.rally;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.Set;

import static com.rally.Models.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Testing Plan section 3.1, "Unit Testing: ScoreCalculator" (TC-SC-01 to TC-SC-08).
 *
 * <p>Each case is checked twice:
 * <ol>
 *   <li>directly against {@link ScoreCalculator#score}, the pure unit, and</li>
 *   <li>through a real {@link GameSession}, so the points the player actually receives
 *       (after answer validation and question closing) match the plan.</li>
 * </ol>
 *
 * <p>Mapping from the plan's inputs to the code: {@code isCorrect = true} means the selected
 * option set equals the answer key; {@code isCorrect = false} means it does not. The plan's
 * {@code elapsedMs = null} (no answer) never reaches ScoreCalculator: {@link GameSession#closeQuestion}
 * gives 0 points and charges the full time limit instead, so TC-SC-05 is tested at the session level.
 */
@Tag("unit")
@Tag("testplan")
class TestPlanScoreCalculatorTest extends GameTestSupport {

    static final long LIMIT_20S = 20_000;
    static final Set<Long> KEY = Set.of(1L);
    static final Set<Long> WRONG = Set.of(2L);

    // =====================================================================================
    @Nested
    @DisplayName("ScoreCalculator in isolation")
    class Unit {

        @ParameterizedTest(name = "{0}: elapsed {1} ms of 20 s, correct={2} -> {3} points")
        @DisplayName("TC-SC-01 to TC-SC-04: single-select scoring")
        @CsvSource({
            "TC-SC-01 instant correct answer,          0, true,  1000",
            "TC-SC-02 half-time correct answer,    10000, true,   750",
            "TC-SC-03 deadline-edge correct answer, 20000, true,   500",
            "TC-SC-04 incorrect answer,             5000, false,    0",
        })
        void singleSelect(String id, long elapsedMs, boolean isCorrect, int expected) {
            Set<Long> selected = isCorrect ? KEY : WRONG;
            assertEquals(expected, ScoreCalculator.score(KEY, selected, elapsedMs, LIMIT_20S), id);
        }

        @Test
        @DisplayName("TC-SC-04 (extra): an incorrect answer earns 0 even at 0 ms")
        void incorrectInstantIsStillZero() {
            assertEquals(0, ScoreCalculator.score(KEY, WRONG, 0, LIMIT_20S));
        }

        @Test
        @DisplayName("TC-SC-06: multi-select exact set {101,103} at 5 s earns the calculated 875 points")
        void multiExactMatch() {
            int points = ScoreCalculator.score(Set.of(101L, 103L), Set.of(101L, 103L), 5_000, LIMIT_20S);
            // round(1000 * (1 - 5000 / (2 * 20000))) = round(875.0)
            assertEquals(875, points);
            assertEquals(points, ScoreCalculator.score(Set.of(101L, 103L), Set.of(103L, 101L), 5_000, LIMIT_20S),
                "selection order must not matter");
        }

        @Test
        @DisplayName("TC-SC-07: multi-select partial match {101} of {101,103} earns 0")
        void multiPartialMatch() {
            assertEquals(0, ScoreCalculator.score(Set.of(101L, 103L), Set.of(101L), 5_000, LIMIT_20S));
        }

        @Test
        @DisplayName("TC-SC-08: multi-select superset {101,102} of {101} earns 0")
        void multiSupersetMatch() {
            assertEquals(0, ScoreCalculator.score(Set.of(101L), Set.of(101L, 102L), 5_000, LIMIT_20S));
        }
    }

    // =====================================================================================
    @Nested
    @DisplayName("Same cases through a live GameSession")
    class ThroughGameSession {

        /** Q0 SINGLE 20 s (1 correct); Q1 MULTI 20 s (101 and 103 correct); Q2 MULTI 20 s (only 101 correct). */
        Quiz planQuiz() {
            return new Quiz(1L, "Plan 3.1", "", false, List.of(
                question(1, "SINGLE", 20, option(1, true), option(2, false), option(3, false), option(4, false)),
                question(2, "MULTI", 20, option(101, true), option(102, false), option(103, true), option(104, false)),
                question(3, "MULTI", 20, option(101, true), option(102, false), option(103, false))));
        }

        /** Answers question {@code index} at exactly {@code ms} of server time and returns the ACK's points after reveal. */
        int pointsAfterReveal(GameSession game, WebSocketSession host, WebSocketSession player, int index, long ms, Long... options) {
            elapse(game, ms);
            answer(game, player, index, options);
            if (phase(game).equals("QUESTION")) game.command(host, "NEXT", index, Set.of());
            return last(player, "REVEAL").path("state").path("me").path("points").asInt();
        }

        @Test
        @DisplayName("TC-SC-01 to TC-SC-04 in a game: the player receives 1000 / 750 / 0 points")
        void singleSelectInGame() {
            Quiz quiz = new Quiz(1L, "Plan 3.1 single", "", false, List.of(
                question(1, "SINGLE", 20, option(1, true), option(2, false)),
                question(2, "SINGLE", 20, option(1, true), option(2, false)),
                question(3, "SINGLE", 20, option(1, true), option(2, false))));
            GameSession game = newGame(quiz);
            WebSocketSession host = connectHost(game);
            WebSocketSession player = guest(game, "Solo");
            game.command(host, "START", -1, Set.of());

            assertEquals(1000, pointsAfterReveal(game, host, player, 0, 0, 1L), "TC-SC-01");
            game.command(host, "NEXT", 0, Set.of());
            assertEquals(750, pointsAfterReveal(game, host, player, 1, 10_000, 1L), "TC-SC-02");
            game.command(host, "NEXT", 1, Set.of());
            assertEquals(0, pointsAfterReveal(game, host, player, 2, 5_000, 2L), "TC-SC-04");
            assertEquals(1750, game.playerFor(player).score);
        }

        @Test
        @DisplayName("TC-SC-03 in a game: an answer just before 20 s earns 500 points; one at 20 s is closed")
        void deadlineEdgeInGame() {
            GameSession game = newGame(planQuiz());
            WebSocketSession host = connectHost(game);
            WebSocketSession late = guest(game, "Late");
            WebSocketSession tooLate = guest(game, "TooLate");
            game.command(host, "START", -1, Set.of());

            // The server rejects answers at elapsed >= limit, so the plan's "500 points at 20000 ms"
            // is reachable only by ScoreCalculator itself. Inside a game, any answer from 19,981 ms
            // to 19,999 ms rounds to 500; starting at 19,990 ms leaves headroom for test execution time.
            elapse(game, 19_990);
            answer(game, late, 0, 1L);
            assertEquals(500, game.playerFor(late).answers.get(0).points());

            elapse(game, 20_000);
            ApiException closed = expectError(400, () -> answer(game, tooLate, 0, 1L));
            assertEquals("This question is closed.", closed.getMessage());
        }

        @Test
        @DisplayName("TC-SC-05: an unanswered question earns 0 points and charges the full time limit")
        void unansweredTimeout() {
            GameSession game = newGame(planQuiz());
            WebSocketSession host = connectHost(game);
            WebSocketSession idle = guest(game, "Idle");
            game.command(host, "START", -1, Set.of());

            // Exactly what the scheduled timer does when the time limit expires.
            game.lock.lock();
            try {
                game.closeQuestion(0);
            } finally {
                game.lock.unlock();
            }

            GameSession.Player player = game.playerFor(idle);
            assertEquals("REVEAL", game.phase);
            assertEquals(0, player.score);
            assertNull(player.answers.get(0), "no answer is invented for the player");
            assertEquals(20_000, player.totalResponseMs, "the full limit is charged for tie-breaking");
            JsonNode me = last(idle, "REVEAL").path("state").path("me");
            assertEquals(0, me.path("points").asInt());
            assertFalse(me.path("submitted").asBoolean());
        }

        @Test
        @DisplayName("TC-SC-06 to TC-SC-08 in a game: exact multi-select scores, partial and superset score 0")
        void multiSelectInGame() {
            GameSession game = newGame(planQuiz());
            WebSocketSession host = connectHost(game);
            WebSocketSession exact = guest(game, "Exact");
            WebSocketSession partial = guest(game, "Partial");
            game.command(host, "START", -1, Set.of());
            elapse(game, 1_000);
            answer(game, exact, 0, 1L);
            answer(game, partial, 0, 1L);
            game.command(host, "NEXT", 0, Set.of()); // REVEAL -> Q1

            // Q1 (key {101,103})
            elapse(game, 5_000);
            answer(game, exact, 1, 101L, 103L);   // TC-SC-06
            answer(game, partial, 1, 101L);       // TC-SC-07
            assertEquals("REVEAL", game.phase, "everyone answered, so the question closed");
            assertEquals(875, last(exact, "REVEAL").path("state").path("me").path("points").asInt(), "TC-SC-06");
            assertEquals(0, last(partial, "REVEAL").path("state").path("me").path("points").asInt(), "TC-SC-07");
            game.command(host, "NEXT", 1, Set.of()); // -> Q2

            // Q2 (key {101}); a superset of the key earns nothing.
            elapse(game, 5_000);
            answer(game, exact, 2, 101L);
            answer(game, partial, 2, 101L, 102L); // TC-SC-08
            assertEquals(0, last(partial, "REVEAL").path("state").path("me").path("points").asInt(), "TC-SC-08");
        }
    }
}
