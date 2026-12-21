package pvt.phgg.chess.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import pvt.phgg.chess.Position;
import pvt.phgg.chess.server.GameSessionTest.FakeWebSocketSession;
import pvt.phgg.chess.server.bot.BotDrawPolicy;
import pvt.phgg.chess.server.game.GameRecorder;
import pvt.phgg.chess.server.user.UserService;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

// Draw offers, driven through the WebSocket handler as a client would.
class DrawOfferTest {

    private static final String OFFER = "{\"type\":\"OFFER_DRAW\"}";
    private static final String ACCEPT = "{\"type\":\"RESPOND_DRAW\",\"accept\":true}";
    private static final String DECLINE = "{\"type\":\"RESPOND_DRAW\",\"accept\":false}";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final GameSessionManager manager = mock(GameSessionManager.class);
    private final GameRecorder recorder = mock(GameRecorder.class);
    private final BotDrawPolicy policy = mock(BotDrawPolicy.class);
    private final GameWebSocketHandler handler =
            new GameWebSocketHandler(manager, objectMapper, mock(UserService.class), policy);

    private FakeWebSocketSession white;
    private FakeWebSocketSession black;

    @BeforeEach
    void setUp() {
        white = new FakeWebSocketSession("white");
        black = new FakeWebSocketSession("black");
        when(manager.getSession(any())).thenAnswer(i -> session);
    }

    private GameSession session;

    private void startHumanGame() {
        session = new GameSession(objectMapper, recorder);
        session.join(white, "alice");
        session.join(black, "bob");
        session.onGameStart();
    }

    private void startBotGame() {
        session = new GameSession(objectMapper, recorder);
        session.join(white, "alice");
        session.joinBot("alan"); // never offers draws itself
        session.onGameStart();
    }

    private void send(FakeWebSocketSession from, String json) throws Exception {
        handler.handleTextMessage(from, new TextMessage(json));
    }

    private static String move(int fromRow, int fromCol, int toRow, int toCol) {
        return "{\"type\":\"MOVE\",\"fromRow\":%d,\"fromCol\":%d,\"toRow\":%d,\"toCol\":%d}"
                .formatted(fromRow, fromCol, toRow, toCol);
    }

    private static long count(FakeWebSocketSession ws, String text) {
        return ws.messages.stream().filter(m -> m.getPayload().contains(text)).count();
    }

    // --- Against a bot ---

    @Test
    void botIsAskedOncePerTurnHoweverOftenTheOfferIsSent() throws Exception {
        startBotGame();
        for (int i = 0; i < 10; i++) send(white, OFFER);

        verify(policy, times(1)).acceptsDraw(anyString(), eq(false), eq(false));
        assertEquals(10, count(white, "DRAW_DECLINED"), "every offer gets an answer");
        assertFalse(session.isGameOver());

        send(white, move(1, 4, 3, 4)); // e2-e4, and the bot replies
        send(white, OFFER);
        verify(policy, times(2)).acceptsDraw(anyString(), eq(false), eq(false));
    }

    @Test
    void anIllegalMoveDoesNotAllowAnotherOffer() throws Exception {
        startBotGame();
        send(white, OFFER);
        send(white, move(1, 4, 4, 4));
        send(white, OFFER);
        verify(policy, times(1)).acceptsDraw(anyString(), anyBoolean(), anyBoolean());
    }

    @Test
    void gameEndsWhenTheBotAcceptsAndLaterMessagesDoNotChangeIt() throws Exception {
        startBotGame();
        when(policy.acceptsDraw(anyString(), anyBoolean(), anyBoolean())).thenReturn(true);
        send(white, OFFER);
        assertTrue(white.lastPayload().contains("DRAW_AGREED"));

        // Sent while the bot was still deciding.
        send(white, move(1, 4, 3, 4));
        send(white, "{\"type\":\"RESIGN\"}");

        verify(recorder, times(1)).endGame(anyLong(), eq("DRAW_AGREED"), isNull());
        verify(recorder, never()).endGame(anyLong(), eq("RESIGNED"), any());
        verify(recorder, never()).recordMove(anyLong(), anyInt(), any(), any(), any());
    }

    @Test
    void acceptingAnOfferTheBotNeverMadeDoesNothing() throws Exception {
        startBotGame();
        send(white, ACCEPT);
        assertFalse(session.isGameOver());

        send(white, OFFER); // declined
        send(white, ACCEPT);
        assertFalse(session.isGameOver(), "a player can't accept their own offer");
    }

    // --- Between humans ---

    @Test
    void humanOpponentGetsOneOfferPerTurn() throws Exception {
        startHumanGame();
        send(white, OFFER);
        send(white, OFFER);
        assertEquals(1, count(black, "DRAW_OFFERED"));
        assertEquals(0, count(white, "DRAW_DECLINED"), "the first offer is still open");

        send(black, DECLINE);
        assertEquals(1, count(white, "DRAW_DECLINED"));
        send(white, OFFER);
        assertEquals(1, count(black, "DRAW_OFFERED"));

        session.applyMove(new Position(1, 4), new Position(3, 4));
        send(white, OFFER);
        assertEquals(2, count(black, "DRAW_OFFERED"));
    }

    @Test
    void eachPlayerHasTheirOwnOffer() throws Exception {
        startHumanGame();
        send(white, OFFER);
        send(black, DECLINE);
        send(black, OFFER);
        assertEquals(1, count(white, "DRAW_OFFERED"));
        send(white, ACCEPT);
        assertTrue(session.isGameOver());
    }

    @Test
    void anOfferLapsesWhenTheOpponentMovesInstead() throws Exception {
        startHumanGame();
        send(black, OFFER);
        send(white, move(1, 4, 3, 4));
        send(white, ACCEPT);
        assertFalse(session.isGameOver());
    }
}
