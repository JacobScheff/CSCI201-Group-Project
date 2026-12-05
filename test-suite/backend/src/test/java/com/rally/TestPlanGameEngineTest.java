package com.rally;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.*;

import static com.rally.Models.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Testing Plan section 3.2, "White-Box & Concurrency Testing: GameSession & GameManager"
 * (TC-WB-01 to TC-WB-07), and section 3.4, "Leaderboard & Ranking Tie-Breaker Tests"
 * (TC-LB-01 to TC-LB-03).
 *
 * <p>Runs the real {@link GameManager} and {@link GameSession}. The quiz DAO, the history DAO,
 * and every WebSocket are Mockito mocks (see {@link GameTestSupport}); no database is needed.
 */
@Tag("testplan")
class TestPlanGameEngineTest extends GameTestSupport {

    static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    /** Runs closeQuestion exactly the way the scheduled timer task does: under the game lock. */
    static void timerFires(GameSession game, int index) {
        game.lock.lock();
        try {
            game.closeQuestion(index);
        } finally {
            game.lock.unlock();
        }
    }

    // =====================================================================================
    @Nested
    @Tag("white-box")
    @DisplayName("3.2 White-box and concurrency")
    class WhiteBox {

        // ---------------------------------------------------------------- TC-WB-01
        @Test
        @DisplayName("TC-WB-01a: nine code collisions in a row are retried and the 10th draw returns a unique 6-digit code")
        void codeCollisionRetriesThenSucceeds() throws Exception {
            when(quizzes.owned(anyLong(), anyLong())).thenReturn(defaultQuiz());
            manager.games.put("123456", new GameSession("123456", 99, defaultQuiz(), manager));
            int[] draws = new int[10];
            Arrays.fill(draws, 0, 9, 23456); // 23456 + 100000 = "123456", already taken
            draws[9] = 54321;                // 10th attempt: "154321", free
            GameManagerTest.ScriptedRandom random = new GameManagerTest.ScriptedRandom(draws);
            setField(manager, "random", random);

            GameSession game = manager.create(1, hostUser);

            assertEquals("154321", game.code);
            assertTrue(game.code.matches("\\d{6}"));
            assertSame(game, manager.games.get("154321"));
            assertTrue(random.values.isEmpty(), "exactly ten draws were used");
        }

        @Test
        @DisplayName("TC-WB-01b: ten collisions in a row stop the retry loop with 503 CODE_UNAVAILABLE; an 11th draw is never made")
        void codeCollisionGivesUpAfterTenAttempts() throws Exception {
            when(quizzes.owned(anyLong(), anyLong())).thenReturn(defaultQuiz());
            manager.games.put("123456", new GameSession("123456", 99, defaultQuiz(), manager));
            int[] draws = new int[11];
            Arrays.fill(draws, 0, 10, 23456); // ten collisions
            draws[10] = 54321;                // an 11th, free code that must NOT be reached
            GameManagerTest.ScriptedRandom random = new GameManagerTest.ScriptedRandom(draws);
            setField(manager, "random", random);

            ApiException error = expectError(503, () -> manager.create(1, hostUser));

            assertEquals("CODE_UNAVAILABLE", error.code);
            assertEquals(List.of(54321), List.copyOf(random.values), "the loop stops after 10 attempts");
            assertEquals(Set.of("123456"), manager.games.keySet(), "no half-created game is left behind");
        }

        // ---------------------------------------------------------------- TC-WB-02
        @RepeatedTest(value = 200, name = "TC-WB-02 round {currentRepetition}/{totalRepetitions}")
        @Tag("concurrency")
        @DisplayName("TC-WB-02: the deadline timer races the last answer; the lock lets exactly one caller close the question")
        void timerRacesLastAnswer() throws Exception {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession early = guest(game, "Early");
            WebSocketSession last = guest(game, "Last");
            game.command(host, "START", -1, Set.of());
            answer(game, early, 0, 11L);
            elapse(game, 119_950); // 50 ms before the 120 s deadline

            CyclicBarrier barrier = new CyclicBarrier(2);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<Boolean> answerCall = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        answer(game, last, 0, 11L);
                        return true;
                    } catch (ApiException closed) {
                        assertEquals("This question is closed.", closed.getMessage());
                        return false;
                    }
                });
                Future<?> timerCall = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    timerFires(game, 0);
                    return null;
                });
                boolean accepted = answerCall.get(5, TimeUnit.SECONDS);
                timerCall.get(5, TimeUnit.SECONDS);

                game.lock.lock();
                try {
                    assertEquals("REVEAL", game.phase);
                    assertEquals(1, count(host, "REVEAL"), "only the first caller changed the state and broadcast");
                    for (GameSession.Player player : game.players.values()) {
                        GameSession.Answer given = player.answers.get(0);
                        assertEquals(given == null ? 0 : given.points(), player.score, player.name + " is scored exactly once");
                    }
                    assertEquals(accepted, game.playerFor(last).answers.containsKey(0));
                } finally {
                    game.lock.unlock();
                }
                assertFalse(game.lock.isLocked(), "the lock is always released");
            }
        }

        @Test
        @Tag("concurrency")
        @DisplayName("TC-WB-02 (extra): timer and host NEXT both try to close the same question; it closes once")
        void timerRacesHostReveal() throws Exception {
            for (int round = 0; round < 200; round++) {
                GameSession game = newGame();
                WebSocketSession host = connectHost(game);
                WebSocketSession player = guest(game, "P");
                guest(game, "Q");
                game.command(host, "START", -1, Set.of());
                answer(game, player, 0, 11L);

                CyclicBarrier barrier = new CyclicBarrier(2);
                try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                    Future<?> hostCall = pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        game.command(host, "NEXT", 0, Set.of());
                        return null;
                    });
                    Future<?> timerCall = pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        timerFires(game, 0);
                        return null;
                    });
                    hostCall.get(5, TimeUnit.SECONDS);
                    timerCall.get(5, TimeUnit.SECONDS);
                }
                // If the timer wins, the host's click (same question index) counts as "advance",
                // so the game may already be on question 1. Either way the question closed once.
                String phase = phase(game);
                int index = locked(game, () -> game.index);
                assertTrue(phase.equals("REVEAL") && index == 0 || phase.equals("QUESTION") && index == 1,
                    "round " + round + ": " + phase + " " + index);
                assertEquals(1, count(host, "REVEAL"), "round " + round + ": question 0 closed exactly once");
                int score = locked(game, () -> game.playerFor(player).score);
                assertEquals(game.playerFor(player).answers.get(0).points(), score, "round " + round + ": scored once");
                manager.games.remove(game.code);
            }
        }

        // ---------------------------------------------------------------- TC-WB-03
        @Test
        @DisplayName("TC-WB-03: a second answer to the same question is rejected (409 ALREADY_ANSWERED) and the first is kept")
        void duplicateAnswerRejected() {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession player = guest(game, "Twice");
            guest(game, "Other"); // keeps the question open after the first answer
            game.command(host, "START", -1, Set.of());

            elapse(game, 1_000);
            answer(game, player, 0, 11L);
            GameSession.Answer first = game.playerFor(player).answers.get(0);

            ApiException sameAgain = expectError(409, () -> answer(game, player, 0, 11L));
            ApiException changed = expectError(409, () -> answer(game, player, 0, 12L));
            assertEquals("ALREADY_ANSWERED", sameAgain.code);
            assertEquals("ALREADY_ANSWERED", changed.code);

            assertSame(first, game.playerFor(player).answers.get(0), "the first answer is locked in");
            assertEquals(Set.of(11L), first.optionIds());
            assertEquals(1, count(player, "ANSWER_ACK"), "only the first submission is acknowledged");
            assertEquals("QUESTION", game.phase);
        }

        @Test
        @DisplayName("TC-WB-03 (socket): the duplicate reaches the client as an ERROR message with code ALREADY_ANSWERED")
        void duplicateAnswerOverSocket() throws Exception {
            GameSocket handler = new GameSocket(manager, mock(AuthService.class), json);
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession raw = socket();
            handler.connections.put(raw.getId(), new GameSocket.Connection(raw, game));
            guest(game, "Other");

            handler.handleTextMessage(raw, new TextMessage("{\"type\":\"JOIN\",\"displayName\":\"Twice\"}"));
            game.command(host, "START", -1, Set.of());
            String answerJson = "{\"type\":\"ANSWER\",\"questionIndex\":0,\"optionIds\":[11]}";
            handler.handleTextMessage(raw, new TextMessage(answerJson));
            handler.handleTextMessage(raw, new TextMessage(answerJson));

            JsonNode ack = last(raw, "ANSWER_ACK");
            assertTrue(ack.path("accepted").asBoolean());
            assertEquals(1, count(raw, "ANSWER_ACK"));
            JsonNode error = last(raw, "ERROR");
            assertEquals("ALREADY_ANSWERED", error.path("code").asText());
            verify(raw, never()).close(any());
        }

        @Test
        @Tag("concurrency")
        @DisplayName("TC-WB-03 (concurrent): 50 simultaneous submissions from one player produce exactly one accepted answer")
        void duplicateAnswersAtTheSameInstant() throws Exception {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession player = guest(game, "Spammer");
            guest(game, "Other");
            game.command(host, "START", -1, Set.of());

            int threads = 50;
            CyclicBarrier barrier = new CyclicBarrier(threads);
            List<Future<String>> outcomes = new ArrayList<>();
            try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
                for (int i = 0; i < threads; i++) {
                    long option = 11 + (i % 4);
                    outcomes.add(pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        try {
                            answer(game, player, 0, option);
                            return "ACCEPTED";
                        } catch (ApiException e) {
                            return e.code;
                        }
                    }));
                }
                List<String> results = new ArrayList<>();
                for (Future<String> outcome : outcomes) results.add(outcome.get(10, TimeUnit.SECONDS));
                assertEquals(1, Collections.frequency(results, "ACCEPTED"));
                assertEquals(threads - 1, Collections.frequency(results, "ALREADY_ANSWERED"));
            }
            int stored = locked(game, () -> game.playerFor(player).answers.size());
            assertEquals(1, stored, "one answer is stored");
        }

        // ---------------------------------------------------------------- TC-WB-04
        @Test
        @DisplayName("TC-WB-04: when every connected player answers early, the question closes at once, cancels its timer, and broadcasts the reveal")
        void earlyQuestionClosure() {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession a = guest(game, "A");
            WebSocketSession b = guest(game, "B");
            WebSocketSession c = guest(game, "C");
            game.command(host, "START", -1, Set.of());
            ScheduledFuture<?> deadlineTimer = game.timer;

            elapse(game, 2_000);
            answer(game, a, 0, 11L);
            answer(game, b, 0, 12L);
            assertEquals("QUESTION", game.phase, "branch: one connected player has not answered yet");
            answer(game, c, 0, 11L);

            assertEquals("REVEAL", game.phase, "branch: everyone answered, so the question closes before 120 s");
            assertTrue(deadlineTimer.isCancelled(), "the 120 s deadline timer is cancelled");
            assertEquals(1, count(host, "REVEAL"));

            JsonNode state = last(host, "REVEAL").path("state");
            assertEquals("REVEAL", state.path("status").asText());
            assertEquals(3, state.path("leaderboard").size(), "the reveal carries the updated leaderboard");
            assertEquals("[11]", state.path("correctOptionIds").toString());
            for (WebSocketSession player : List.of(a, b, c)) {
                assertEquals(3, last(player, "REVEAL").path("state").path("leaderboard").size());
            }
        }

        // ---------------------------------------------------------------- TC-WB-05
        @Test
        @DisplayName("TC-WB-05: the host's socket closing mid-question terminates the game and broadcasts GAME_TERMINATED with a reason")
        void hostDisconnectTerminatesGame() {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession answered = guest(game, "Answered");
            WebSocketSession waiting = member(game, "Waiting", alice);
            game.command(host, "START", -1, Set.of());
            elapse(game, 1_000);
            answer(game, answered, 0, 11L);

            drop(game, host);

            assertEquals("TERMINATED", game.phase);
            assertEquals("The host disconnected. This game has ended.", game.reason);
            for (WebSocketSession player : List.of(answered, waiting)) {
                JsonNode state = last(player, "GAME_TERMINATED").path("state");
                assertEquals("TERMINATED", state.path("status").asText());
                assertEquals("The host disconnected. This game has ended.", state.path("reason").asText());
            }
            assertTrue(game.playerFor(answered).score > 0, "answers already given are still scored");
            assertFalse(manager.games.containsKey(game.code), "the room and code are released");
            verify(history, times(1)).save(game);
            assertEquals(400, assertThrows(ApiException.class, () -> guest(game, "Latecomer")).status,
                "nobody can join a terminated game");
        }

        @Test
        @DisplayName("TC-WB-05 (lobby branch): a host who disconnects in the lobby also terminates the game")
        void hostDisconnectInLobby() {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession player = guest(game, "Early");
            drop(game, host);
            assertEquals("TERMINATED", game.phase);
            assertEquals("The host disconnected. This game has ended.",
                last(player, "GAME_TERMINATED").path("state").path("reason").asText());
        }

        // ---------------------------------------------------------------- TC-WB-06
        @Test
        @DisplayName("TC-WB-06: a signed-in player who disconnects is marked disconnected, keeps score and rank, and can reconnect")
        void registeredPlayerDisconnect() {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession aliceSocket = member(game, "Alice", alice);
            WebSocketSession gus = guest(game, "Gus");
            game.command(host, "START", -1, Set.of());
            elapse(game, 1_000);
            answer(game, aliceSocket, 0, 11L); // correct
            answer(game, gus, 0, 12L);         // wrong
            game.command(host, "NEXT", 0, Set.of()); // REVEAL -> question 1

            GameSession.Player player = game.playerFor(aliceSocket);
            int scoreBefore = player.score;
            assertTrue(scoreBefore > 0);

            drop(game, aliceSocket);

            assertTrue(game.players.containsValue(player), "the player keeps their slot");
            assertNull(player.socket);
            assertEquals(scoreBefore, player.score);
            JsonNode board = last(host, "LOBBY_UPDATE").path("state").path("leaderboard");
            assertEquals("Alice", board.get(0).path("name").asText());
            assertEquals(1, board.get(0).path("rank").asInt(), "rank is preserved");
            assertFalse(board.get(0).path("connected").asBoolean(), "isConnected = false");
            assertEquals("QUESTION", game.phase, "the game keeps running for the others");

            // Reconnect with a new socket under the same account.
            WebSocketSession again = member(game, "Alice", alice);
            assertSame(player, game.playerFor(again), "the same player record is resumed");
            assertEquals(scoreBefore, player.score);
            JsonNode me = last(again, "STATE_SYNC").path("state").path("me");
            assertEquals(scoreBefore, me.path("score").asInt());
            assertEquals(1, me.path("rank").asInt());
            assertTrue(last(host, "STATE_SYNC").path("state").path("leaderboard").get(0).path("connected").asBoolean());
            assertDoesNotThrow(() -> answer(game, again, 1, 21L, 23L), "the reconnected player can answer");

            // A second live tab for the same account is refused.
            assertEquals("ALREADY_JOINED", expectError(409, () -> member(game, "Alice", alice)).code);
        }

        // ---------------------------------------------------------------- TC-WB-07
        @Test
        @DisplayName("TC-WB-07: a guest who disconnects is removed from the session and cannot reclaim their old score")
        void guestDisconnect() {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession guestSocket = guest(game, "Guest");
            member(game, "Alice", alice);
            game.command(host, "START", -1, Set.of());
            elapse(game, 1_000);
            answer(game, guestSocket, 0, 11L);
            GameSession.Player old = game.playerFor(guestSocket);
            assertTrue(old.answers.containsKey(0));

            drop(game, guestSocket);

            assertFalse(game.players.containsValue(old), "the guest is removed");
            assertNull(game.playerFor(guestSocket));
            JsonNode board = last(host, "LOBBY_UPDATE").path("state").path("leaderboard");
            for (JsonNode entry : board) assertNotEquals("Guest", entry.path("name").asText());
            assertThrows(ApiException.class, () -> answer(game, guestSocket, 0, 11L), "the old socket can no longer act");

            // Joining again with the same name creates a brand-new player at zero.
            WebSocketSession rejoined = guest(game, "Guest");
            GameSession.Player fresh = game.playerFor(rejoined);
            assertNotSame(old, fresh);
            assertNotEquals(old.id, fresh.id);
            assertEquals(0, fresh.score);
            assertTrue(fresh.answers.isEmpty());
        }
    }

    // =====================================================================================
    @Nested
    @Tag("unit")
    @DisplayName("3.4 Leaderboard and ranking tie-breakers")
    class Leaderboard {

        void set(GameSession game, WebSocketSession socket, int score, long totalMs) {
            GameSession.Player player = game.playerFor(socket);
            player.score = score;
            player.totalResponseMs = totalMs;
        }

        List<String> rankedNames(GameSession game) {
            return game.ranked().stream().map(p -> p.name).toList();
        }

        /** The leaderboard exactly as clients receive it, as "name:rank" strings. */
        @SuppressWarnings("unchecked")
        List<String> clientBoard(GameSession game, WebSocketSession viewer) {
            List<String> rows = new ArrayList<>();
            for (Map<String, Object> row : (List<Map<String, Object>>) game.view(viewer).get("leaderboard")) {
                rows.add(row.get("name") + ":" + row.get("rank"));
            }
            return rows;
        }

        @Test
        @DisplayName("TC-LB-01: primary sort by score - B (2000 pts, 15 s) ranks above A (1500 pts, 12 s)")
        void primaryScore() {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession a = guest(game, "Player A");
            WebSocketSession b = guest(game, "Player B");
            set(game, a, 1500, 12_000);
            set(game, b, 2000, 15_000);

            assertEquals(List.of("Player B", "Player A"), rankedNames(game));
            assertEquals(List.of("Player B:1", "Player A:2"), clientBoard(game, host));
        }

        @Test
        @DisplayName("TC-LB-02: score tie broken by lower cumulative time - A (1500, 10 s) above B (1500, 15 s)")
        void secondaryTime() {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession b = guest(game, "Player B"); // B joins first so join order cannot explain the result
            WebSocketSession a = guest(game, "Player A");
            set(game, a, 1500, 10_000);
            set(game, b, 1500, 15_000);

            assertEquals(List.of("Player A", "Player B"), rankedNames(game));
            assertEquals(List.of("Player A:1", "Player B:2"), clientBoard(game, host));
            Map<?, ?> me = (Map<?, ?>) game.view(a).get("me");
            assertEquals(1, me.get("rank"), "each client sees its own rank");
        }

        @Test
        @DisplayName("TC-LB-02 (played): two wrong answers tie at 0 points and the faster responder ranks first")
        void secondaryTimeInPlay() {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession b = guest(game, "Player B");
            WebSocketSession a = guest(game, "Player A");
            game.command(host, "START", -1, Set.of());
            elapse(game, 10_000);
            answer(game, a, 0, 12L);
            elapse(game, 15_000);
            answer(game, b, 0, 12L);

            assertEquals("REVEAL", game.phase);
            assertEquals(0, game.playerFor(a).score);
            assertEquals(0, game.playerFor(b).score);
            assertEquals(List.of("Player A", "Player B"), rankedNames(game));
        }

        @Test
        @DisplayName("TC-LB-03: score and time tie broken by join order - B (joined 1st) above A (joined 2nd)")
        void tertiaryJoinOrder() {
            GameSession game = newGame();
            WebSocketSession host = connectHost(game);
            WebSocketSession b = guest(game, "Player B"); // join order 1
            WebSocketSession a = guest(game, "Player A"); // join order 2
            set(game, a, 1500, 10_000);
            set(game, b, 1500, 10_000);

            assertTrue(game.playerFor(b).order < game.playerFor(a).order);
            assertEquals(List.of("Player B", "Player A"), rankedNames(game));
            assertEquals(List.of("Player B:1", "Player A:2"), clientBoard(game, host));
        }

        @Test
        @DisplayName("TC-LB-03 (white-box): the join-order key decides the tie, not the order players are stored in")
        void tertiaryJoinOrderIsReallyCompared() {
            // The player map normally stores players in join order, and a stable sort would then
            // hide a missing tie-breaker. Store A first but give B the earlier join order.
            GameSession game = newGame();
            GameSession.Player a = new GameSession.Player(null, "Player A", 2, null);
            GameSession.Player b = new GameSession.Player(null, "Player B", 1, null);
            game.players.put(a.id, a);
            game.players.put(b.id, b);
            for (GameSession.Player p : List.of(a, b)) {
                p.score = 1500;
                p.totalResponseMs = 10_000;
            }
            assertEquals(List.of("Player B", "Player A"), rankedNames(game));
        }
    }
}
