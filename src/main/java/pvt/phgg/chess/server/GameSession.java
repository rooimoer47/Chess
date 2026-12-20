package pvt.phgg.chess.server;

import tools.jackson.databind.ObjectMapper;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import pvt.phgg.chess.*;
import pvt.phgg.chess.piece.APiece;
import pvt.phgg.chess.piece.King;
import pvt.phgg.chess.piece.PieceType;
import pvt.phgg.chess.server.dto.ActiveGameSummary;
import pvt.phgg.chess.server.dto.LastMoveDto;
import pvt.phgg.chess.server.dto.LegalMove;
import pvt.phgg.chess.server.dto.PieceDto;
import pvt.phgg.chess.server.dto.ServerMessage;
import pvt.phgg.chess.server.game.GameMove;
import pvt.phgg.chess.server.game.GameRecorder;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import pvt.phgg.chess.server.bot.BotStrategy;
import pvt.phgg.chess.server.bot.MinimaxBotStrategy;
import pvt.phgg.chess.server.bot.RandomBotStrategy;

public class GameSession {

    private static final int BOARD_SIZE = 8;
    private static final String WHITE = "WHITE";
    private static final String BLACK = "BLACK";
    private static final String STANDARD = "STANDARD";
    private static final String CHESS960 = "CHESS960";

    private final ObjectMapper objectMapper;
    private final String variant;            // "STANDARD" | "CHESS960"
    private final String startingPosition;   // 8-char back rank the engine was built from
    private final GameEngine engine;
    private final GameRecorder gameRecorder;  // null in unit-test context

    // Q > R > B > N > P
    private static final Comparator<PieceType> PIECE_ORDER = Comparator.comparingInt(p -> switch (p) {
        case QUEEN  -> 0;
        case ROOK   -> 1;
        case BISHOP -> 2;
        case KNIGHT -> 3;
        default     -> 4; // PAWN
    });

    private WebSocketSession whiteSession;
    private WebSocketSession blackSession;
    private String whiteUsername;
    private String blackUsername;
    private Long whitePlayerId;
    private Long blackPlayerId;
    private LastMoveDto lastMove;
    private final List<PieceType> capturedByWhite = new ArrayList<>();
    private final List<PieceType> capturedByBlack = new ArrayList<>();
    private boolean botEnabled = false;
    private boolean botIsWhite;
    private BotStrategy botStrategy;
    private String botType = "none";
    private boolean resigned = false;
    private boolean resignedWhite;
    private boolean drawAgreed = false;
    // Who has offered a draw since their own last move; they can't offer again until they move.
    private final Set<PlayerRole> drawOfferUsed = EnumSet.noneOf(PlayerRole.class);
    // Whose offer is still unanswered. It stands until the other side answers it or moves.
    private final Set<PlayerRole> openDrawOffers = EnumSet.noneOf(PlayerRole.class);
    private boolean rematchRequestedByWhite = false;
    private boolean rematchRequestedByBlack = false;
    private boolean timedOut = false;
    private boolean abandoned = false;
    private Instant disconnectedAt;
    private boolean disconnectedIsWhite;

    // Game recording state
    private Long gameId;
    private int moveCount = 0;
    private Position pendingPromotionFrom;
    private Position pendingPromotionTo;
    private boolean pendingPromotionWasWhite;

    // Used by unit tests — no recording
    public GameSession(ObjectMapper objectMapper) {
        this(objectMapper, null, STANDARD);
    }

    public GameSession(ObjectMapper objectMapper, GameRecorder gameRecorder) {
        this(objectMapper, gameRecorder, STANDARD);
    }

    // For CHESS960 this generates a fresh random back rank; for STANDARD it uses the classic one.
    public GameSession(ObjectMapper objectMapper, GameRecorder gameRecorder, String variant) {
        this(objectMapper, gameRecorder, normalizeVariant(variant), startingPositionFor(variant));
    }

    private GameSession(ObjectMapper objectMapper, GameRecorder gameRecorder,
                        String variant, String startingPosition) {
        this.objectMapper = objectMapper;
        this.gameRecorder = gameRecorder;
        this.variant = variant;
        this.startingPosition = startingPosition;
        this.engine = new GameEngine(startingPosition);
    }

    private static String normalizeVariant(String variant) {
        return CHESS960.equals(variant) ? CHESS960 : STANDARD;
    }

    private static String startingPositionFor(String variant) {
        return CHESS960.equals(variant)
                ? Chess960Generator.generateBackRank()
                : GameEngine.STANDARD_BACK_RANK;
    }

    // Rebuilds a live session from durable storage after a server restart —
    // see GameRestorationService. Replays every recorded move through the
    // same applyMove()/applyPromotion() path live play uses, so captures,
    // check/checkmate detection, and bot opponent-move tracking all come
    // out identical to the original game. gameId is set only after replay
    // completes, so the replay itself never re-records into game_moves.
    public static GameSession restore(ObjectMapper mapper, GameRecorder recorder, long gameId,
                                       String mode, String botType,
                                       String whiteUsername, Long whitePlayerId,
                                       String blackUsername, Long blackPlayerId,
                                       List<GameMove> moves) {
        return restore(mapper, recorder, gameId, mode, botType, STANDARD, GameEngine.STANDARD_BACK_RANK,
                whiteUsername, whitePlayerId, blackUsername, blackPlayerId, moves);
    }

    public static GameSession restore(ObjectMapper mapper, GameRecorder recorder, long gameId,
                                       String mode, String botType, String variant, String startingPosition,
                                       String whiteUsername, Long whitePlayerId,
                                       String blackUsername, Long blackPlayerId,
                                       List<GameMove> moves) {
        GameSession session = new GameSession(mapper, recorder, normalizeVariant(variant),
                startingPosition != null ? startingPosition : GameEngine.STANDARD_BACK_RANK);
        session.whiteUsername = whiteUsername;
        session.whitePlayerId = whitePlayerId;
        session.blackUsername = blackUsername;
        session.blackPlayerId = blackPlayerId;
        if ("BOT".equals(mode)) {
            session.botEnabled = true;
            session.botType = botType;
            session.botStrategy = selectStrategy(botType, session.variant);
            session.botIsWhite = "BOT".equals(whiteUsername);
        }

        for (GameMove move : moves) {
            Position from = new Position(move.getFromRow(), move.getFromCol());
            Position to = new Position(move.getToRow(), move.getToCol());
            MoveResult result = session.applyMove(from, to);
            if (result.type() == MoveResult.Type.PROMOTION_NEEDED) {
                session.applyPromotion(to, PromotionChoice.valueOf(move.getPromotionChoice()));
            }
        }

        session.gameId = gameId;
        session.moveCount = moves.size();
        return session;
    }

    public synchronized PlayerRole join(WebSocketSession ws, String username) {
        return join(ws, username, null, "RANDOM");
    }

    public synchronized PlayerRole join(WebSocketSession ws, String username, Long userId, String colorPreference) {
        if (username.equals(whiteUsername) || username.equals(blackUsername)) {
            return null;
        }
        // Try preferred colour first (RANDOM and WHITE both try white first)
        if (!BLACK.equals(colorPreference) && whiteSession == null && whiteUsername == null) {
            whiteSession = ws;
            whiteUsername = username;
            whitePlayerId = userId;
            return PlayerRole.WHITE;
        }
        if (!WHITE.equals(colorPreference) && blackSession == null && blackUsername == null) {
            blackSession = ws;
            blackUsername = username;
            blackPlayerId = userId;
            return PlayerRole.BLACK;
        }
        // Preferred slot taken — assign whatever is still open
        if (whiteSession == null && whiteUsername == null) {
            whiteSession = ws;
            whiteUsername = username;
            whitePlayerId = userId;
            return PlayerRole.WHITE;
        }
        if (blackSession == null && blackUsername == null) {
            blackSession = ws;
            blackUsername = username;
            blackPlayerId = userId;
            return PlayerRole.BLACK;
        }
        return null;
    }

    public synchronized boolean joinBot(String type) {
        BotStrategy strategy = selectStrategy(type, variant);
        if (whiteSession == null && whiteUsername == null) {
            whiteUsername = "BOT";
            botEnabled = true;
            botIsWhite = true;
            botStrategy = strategy;
            botType = type;
            return true;
        }
        if (blackSession == null && blackUsername == null) {
            blackUsername = "BOT";
            botEnabled = true;
            botIsWhite = false;
            botStrategy = strategy;
            botType = type;
            return true;
        }
        return false;
    }

    private static BotStrategy selectStrategy(String botType, String variant) {
        boolean useBook = !CHESS960.equals(variant); // opening book is standard-position-only
        return switch (botType) {
            case "alan"    -> new MinimaxBotStrategy(2, useBook);
            case "barbara" -> new MinimaxBotStrategy(3, useBook);
            case "claude"  -> new MinimaxBotStrategy(4, useBook);
            default        -> new RandomBotStrategy();
        };
    }

    public synchronized void onGameStart() {
        if (gameRecorder == null || gameId != null) return;
        String mode = botEnabled ? "BOT" : "HUMAN";
        gameId = gameRecorder.startGame(whitePlayerId, blackPlayerId, mode, botEnabled ? botType : null,
                variant, startingPosition);
    }

    public synchronized String getVariant() {
        return variant;
    }

    public synchronized String getStartingPosition() {
        return startingPosition;
    }

    public synchronized Long getGameId() {
        return gameId;
    }

    public synchronized boolean isBotEnabled() {
        return botEnabled;
    }

    public synchronized String getBotType() {
        return botEnabled ? botType : null;
    }

    public synchronized Long getHumanPlayerId() {
        if (!botEnabled) return null;
        return botIsWhite ? blackPlayerId : whitePlayerId;
    }

    public synchronized boolean isBotTurn() {
        return botEnabled && engine.isWhiteTurn() == botIsWhite;
    }

    @SuppressWarnings("java:S2245") // ThreadLocalRandom is fine for non-security game logic
    public synchronized void maybeBotDrawOffer() throws IOException {
        if (!botEnabled || !botStrategy.offersDraws()) return;
        if (ThreadLocalRandom.current().nextDouble() < 0.05) {
            WebSocketSession humanSession = botIsWhite ? blackSession : whiteSession;
            openDrawOffers.add(roleFor(botIsWhite));
            sendTo(humanSession, ServerMessage.drawOffered());
        }
    }

    public synchronized boolean makeBotMove() {
        Position[] chosen = botStrategy.chooseMove(engine, botIsWhite);
        if (chosen.length == 0) return false;
        MoveResult result = applyMove(chosen[0], chosen[1]);
        // Fail loudly (surfaces as "bot made no move") rather than silently freezing the game if the
        // strategy ever returns an illegal move — the board is left untouched by applyMove.
        if (!result.isValid()) return false;
        if (result.type() == MoveResult.Type.PROMOTION_NEEDED) {
            applyPromotion(chosen[1], PromotionChoice.QUEEN);
        }
        return true;
    }

    public synchronized boolean isFull() {
        return whiteUsername != null && blackUsername != null;
    }

    public synchronized boolean isGameOver() {
        if (resigned || drawAgreed || timedOut || abandoned) return true;
        GameStatus status = engine.getStatus();
        return status == GameStatus.CHECKMATE || status == GameStatus.STALEMATE
                || status == GameStatus.THREEFOLD_REPETITION || status == GameStatus.FIFTY_MOVE_RULE
                || status == GameStatus.INSUFFICIENT_MATERIAL || status == GameStatus.TIMEOUT;
    }

    // Lets a user deliberately walk away from a bot game to start a fresh
    // one for the same bot slot, without waiting for it to resolve on its
    // own. Only ever called from the lobby (no WebSocketSession attached),
    // so unlike resign/timeout there's no one left to notify.
    public synchronized void abandon() {
        if (isGameOver()) return;
        abandoned = true;
        if (gameRecorder != null && gameId != null) {
            gameRecorder.endGame(gameId, "ABANDONED", null);
        }
    }

    public synchronized boolean isClockCompatible() {
        return true;
    }

    public synchronized boolean isEmpty() {
        return whiteUsername == null && blackUsername == null;
    }

    // Callers only ever see this for sessions still in
    // GameSessionManager.sessionsByGameId, which are pruned the moment
    // isGameOver() becomes true — so "status" is always the in-progress case.
    public synchronized ActiveGameSummary summarizeFor(String username) {
        if (!username.equals(whiteUsername) && !username.equals(blackUsername)) {
            return null;
        }
        boolean isWhite = username.equals(whiteUsername);
        String mode = botEnabled ? "BOT" : "HUMAN";
        String humanOpponent = isWhite ? blackUsername : whiteUsername;
        String opponentUsername = botEnabled ? null : humanOpponent;
        return new ActiveGameSummary(gameId, mode, botEnabled ? botType : null,
                opponentUsername, isWhite ? WHITE : BLACK, "IN_PROGRESS", variant);
    }

    public synchronized PlayerRole roleOf(WebSocketSession ws) {
        if (ws.equals(whiteSession)) return PlayerRole.WHITE;
        if (ws.equals(blackSession)) return PlayerRole.BLACK;
        return null;
    }

    public synchronized void disconnect(WebSocketSession ws) throws IOException {
        PlayerRole role = roleOf(ws);
        if (role == PlayerRole.WHITE) {
            whiteSession = null;
            if (isGameOver()) {
                if (rematchRequestedByBlack) sendTo(blackSession, ServerMessage.rematchDeclined());
            } else {
                sendTo(blackSession, ServerMessage.opponentDisconnected());
                if (!botEnabled) startDisconnectTimer(true);
            }
        } else if (role == PlayerRole.BLACK) {
            blackSession = null;
            if (isGameOver()) {
                if (rematchRequestedByWhite) sendTo(whiteSession, ServerMessage.rematchDeclined());
            } else {
                sendTo(whiteSession, ServerMessage.opponentDisconnected());
                if (!botEnabled) startDisconnectTimer(false);
            }
        }
    }

    private void startDisconnectTimer(boolean isWhite) {
        disconnectedAt = Instant.now();
        disconnectedIsWhite = isWhite;
    }

    public synchronized PlayerRole rejoin(WebSocketSession ws, String username) {
        if (username.equals(whiteUsername) && whiteSession == null) {
            whiteSession = ws;
            disconnectedAt = null;
            return PlayerRole.WHITE;
        }
        if (username.equals(blackUsername) && blackSession == null) {
            blackSession = ws;
            disconnectedAt = null;
            return PlayerRole.BLACK;
        }
        return null;
    }

    /** Which side this username plays here, whether or not they are currently connected. */
    public synchronized PlayerRole slotOf(String username) {
        if (username.equals(whiteUsername)) return PlayerRole.WHITE;
        if (username.equals(blackUsername)) return PlayerRole.BLACK;
        return null;
    }

    /**
     * Binds ws to username's slot even when another socket already holds it —
     * "latest connection wins" — and returns the socket that was displaced
     * (null if the slot was free, or ws already held it).
     *
     * Only for the case {@link #rejoin} cannot serve: a second connection for a
     * player whose previous socket is dead but whose close has not been
     * processed yet. Reconnecting is inherently racy — the browser can open the
     * new socket before the old one's close reaches the server — and without
     * this the new connection falls through to matchmaking and strands the
     * player in the queue while this session waits on a socket nobody is
     * listening to.
     *
     * Safe against the displaced socket's close arriving afterwards: {@link
     * #disconnect} keys off {@link #roleOf}, which compares socket identity, so
     * the late close no longer matches a slot and is ignored.
     */
    public synchronized WebSocketSession takeOverSlot(WebSocketSession ws, String username) {
        PlayerRole slot = slotOf(username);
        if (slot == null) throw new IllegalStateException(username + " holds no slot in this game");

        WebSocketSession previous = slot == PlayerRole.WHITE ? whiteSession : blackSession;
        if (slot == PlayerRole.WHITE) whiteSession = ws; else blackSession = ws;
        disconnectedAt = null;
        return previous == ws ? null : previous;
    }

    // Called by GameSessionManager's scheduled sweep. Bot games are exempt —
    // there's no opponent waiting, so a disconnected human isn't costing
    // anyone anything.
    public synchronized boolean expireIfDisconnectedPastGrace(int graceSeconds) {
        if (disconnectedAt == null || timedOut || botEnabled) return false;
        if (Duration.between(disconnectedAt, Instant.now()).getSeconds() < graceSeconds) return false;

        timedOut = true;
        String winner = disconnectedIsWhite ? BLACK : WHITE;
        if (gameRecorder != null && gameId != null) {
            gameRecorder.endGame(gameId, "TIMEOUT", winner);
        }
        return true;
    }

    public synchronized void resign(boolean isWhite) {
        if (!resigned) {
            resigned = true;
            resignedWhite = isWhite;
            if (gameRecorder != null && gameId != null) {
                gameRecorder.endGame(gameId, "RESIGNED", isWhite ? BLACK : WHITE);
            }
        }
    }

    // BOT_DECIDES: the caller gets the bot's answer (BotDrawPolicy) and passes it to answerDrawOffer.
    // ALREADY_OFFERED: this player has used their offer for this turn.
    public enum DrawOfferOutcome { BOT_DECIDES, SENT_TO_OPPONENT, ALREADY_OFFERED }

    public enum RematchOutcome { WAITING, STARTED, OPPONENT_GONE }

    public synchronized RematchOutcome requestRematch(boolean isWhite) {
        if (isWhite) rematchRequestedByWhite = true;
        else rematchRequestedByBlack = true;
        if (botEnabled) return RematchOutcome.STARTED;
        if (rematchRequestedByWhite && rematchRequestedByBlack) return RematchOutcome.STARTED;
        WebSocketSession opponentSession = isWhite ? blackSession : whiteSession;
        if (opponentSession == null || !opponentSession.isOpen()) return RematchOutcome.OPPONENT_GONE;
        return RematchOutcome.WAITING;
    }

    public synchronized GameSession createRematch(ObjectMapper mapper, GameRecorder recorder) {
        // A Chess960 rematch is a fresh Chess960 game — the constructor generates a new back rank.
        GameSession next = new GameSession(mapper, recorder, variant);
        if (botEnabled) {
            if (botIsWhite) {
                next.whiteSession = blackSession;
                next.whiteUsername = blackUsername;
                next.whitePlayerId = blackPlayerId;
                next.blackUsername = "BOT";
            } else {
                next.blackSession = whiteSession;
                next.blackUsername = whiteUsername;
                next.blackPlayerId = whitePlayerId;
                next.whiteUsername = "BOT";
            }
            next.botEnabled = true;
            next.botIsWhite = !botIsWhite;
            next.botType = botType;
            next.botStrategy = selectStrategy(botType, next.variant);
        } else {
            next.whiteSession = blackSession;
            next.whiteUsername = blackUsername;
            next.whitePlayerId = blackPlayerId;
            next.blackSession = whiteSession;
            next.blackUsername = whiteUsername;
            next.blackPlayerId = whitePlayerId;
        }
        return next;
    }

    public synchronized void sendRematchRequestedToOpponent(boolean requestorIsWhite) throws IOException {
        sendTo(requestorIsWhite ? blackSession : whiteSession, ServerMessage.rematchRequested());
    }

    public synchronized void sendRematchStart() throws IOException {
        sendTo(whiteSession, ServerMessage.rematchStart(WHITE));
        sendTo(blackSession, ServerMessage.rematchStart(BLACK));
    }

    public synchronized void sendRematchDeclinedTo(boolean toWhite) throws IOException {
        sendTo(toWhite ? whiteSession : blackSession, ServerMessage.rematchDeclined());
    }

    public synchronized boolean hasRematchRequest(boolean isWhite) {
        return isWhite ? rematchRequestedByWhite : rematchRequestedByBlack;
    }

    public synchronized DrawOfferOutcome offerDraw(boolean isWhite) throws IOException {
        if (!drawOfferUsed.add(roleFor(isWhite))) return DrawOfferOutcome.ALREADY_OFFERED;
        openDrawOffers.add(roleFor(isWhite));
        if (botEnabled) return DrawOfferOutcome.BOT_DECIDES;
        sendTo(isWhite ? blackSession : whiteSession, ServerMessage.drawOffered());
        return DrawOfferOutcome.SENT_TO_OPPONENT;
    }

    // Answers the other side's draw offer. Does nothing if they have none open, so a client can't
    // force a draw by accepting an offer nobody made.
    public synchronized void answerDrawOffer(boolean isWhite, boolean accept) throws IOException {
        if (isGameOver() || !openDrawOffers.remove(roleFor(!isWhite))) return;
        if (!accept) {
            sendDrawDeclinedTo(!isWhite);
            return;
        }
        drawAgreed = true;
        if (gameRecorder != null && gameId != null) {
            gameRecorder.endGame(gameId, "DRAW_AGREED", null);
        }
        broadcastBoardState();
    }

    public synchronized boolean hasOpenDrawOffer(boolean isWhite) {
        return openDrawOffers.contains(roleFor(isWhite));
    }

    public synchronized void sendDrawDeclinedTo(boolean isWhite) throws IOException {
        sendTo(isWhite ? whiteSession : blackSession, ServerMessage.drawDeclined());
    }

    // The current position, for the engine.
    public synchronized String toEpd() {
        return FenSerializer.toEpd(engine, CHESS960.equals(variant));
    }

    private static PlayerRole roleFor(boolean isWhite) {
        return isWhite ? PlayerRole.WHITE : PlayerRole.BLACK;
    }

    public synchronized MoveResult applyMove(Position from, Position to) {
        if (botEnabled && !isBotTurn()) {
            botStrategy.recordOpponentMove(from.getRow(), from.getCol(), to.getRow(), to.getCol());
        }
        boolean wasWhiteTurn = engine.isWhiteTurn();
        APiece movingPiece = engine.getPiece(from.getRow(), from.getCol());
        APiece targetPiece = engine.getPiece(to.getRow(), to.getCol());

        MoveResult result = engine.applyMove(from, to);

        if (result.isValid()) {
            drawOfferUsed.remove(roleFor(wasWhiteTurn));
            openDrawOffers.remove(roleFor(!wasWhiteTurn));
            lastMove = new LastMoveDto(from.getRow(), from.getCol(), to.getRow(), to.getCol());
            if (targetPiece.isPositionOccupied()) {
                recordCapture(movingPiece.isWhite(), targetPiece.getPieceType());
            } else if (movingPiece.isPawn() && from.getCol() != to.getCol()) {
                recordCapture(movingPiece.isWhite(), PieceType.PAWN);
            }
            if (gameRecorder != null && gameId != null) {
                if (result.type() == MoveResult.Type.PROMOTION_NEEDED) {
                    pendingPromotionFrom = from;
                    pendingPromotionTo = to;
                    pendingPromotionWasWhite = wasWhiteTurn;
                } else {
                    gameRecorder.recordMove(gameId, ++moveCount, from, recordedTarget(to), null);
                    if (isTerminalResult(result.type())) {
                        endRecording(result.type(), wasWhiteTurn);
                    }
                }
            }
        }
        return result;
    }

    // Records a Chess960 castle as the king moving onto its own rook. The c/g-file target the
    // random bot passes can also be a plain one-square king step, and replay (restore, the replay
    // viewer) only sees the stored squares, so it would make that step instead of the castle.
    // Every other move is recorded exactly as requested.
    private Position recordedTarget(Position requested) {
        Position resolved = engine.getLastMoveTarget();
        if (!CHESS960.equals(variant) || !resolved.isCastle()) {
            return requested;
        }
        King king = (King) engine.getPiece(resolved.getRow(), resolved.getCol());
        int rookFile = resolved.getCol() < 4 ? king.getQueensideRookFile() : king.getKingsideRookFile();
        return new Position(resolved.getRow(), rookFile);
    }

    private void recordCapture(boolean byWhite, PieceType pieceType) {
        List<PieceType> list = byWhite ? capturedByWhite : capturedByBlack;
        list.add(pieceType);
        list.sort(PIECE_ORDER);
    }

    public synchronized MoveResult applyPromotion(Position pos, PromotionChoice choice) {
        MoveResult result = engine.applyPromotion(pos, choice);
        if (gameRecorder != null && gameId != null && pendingPromotionFrom != null) {
            gameRecorder.recordMove(gameId, ++moveCount, pendingPromotionFrom, pendingPromotionTo, choice.name());
            boolean wasWhite = pendingPromotionWasWhite;
            pendingPromotionFrom = null;
            pendingPromotionTo = null;
            if (isTerminalResult(result.type())) {
                endRecording(result.type(), wasWhite);
            }
        }
        return result;
    }

    private boolean isTerminalResult(MoveResult.Type type) {
        return type == MoveResult.Type.CHECKMATE
                || type == MoveResult.Type.STALEMATE
                || type == MoveResult.Type.DRAW;
    }

    private void endRecording(MoveResult.Type type, boolean whiteMadeLastMove) {
        String result = switch (type) {
            case CHECKMATE -> "CHECKMATE";
            case STALEMATE -> "STALEMATE";
            default -> engine.getStatus().name();
        };
        String winner = null;
        if (type == MoveResult.Type.CHECKMATE) {
            winner = whiteMadeLastMove ? WHITE : BLACK;
        }
        gameRecorder.endGame(gameId, result, winner);
    }

    public synchronized pvt.phgg.chess.piece.APiece getPiece(int row, int col) {
        return engine.getPiece(row, col);
    }

    public synchronized boolean isPlayerTurn(PlayerRole role) {
        return (role == PlayerRole.WHITE) == engine.isWhiteTurn();
    }

    public synchronized void broadcastBoardState() throws IOException {
        ServerMessage msg = buildBoardUpdate();
        sendTo(whiteSession, msg);
        sendTo(blackSession, msg);
    }

    public synchronized void sendPromotionNeeded(Position pos) throws IOException {
        ServerMessage msg = ServerMessage.promotionNeeded(pos.getRow(), pos.getCol());
        WebSocketSession current = engine.isWhiteTurn() ? whiteSession : blackSession;
        sendTo(current, msg);
    }

    public synchronized void sendError(WebSocketSession ws, String message) throws IOException {
        sendTo(ws, ServerMessage.error(message));
    }

    private ServerMessage buildBoardUpdate() {
        GameStatus currentStatus;
        if (resigned) {
            currentStatus = GameStatus.RESIGNED;
        } else if (drawAgreed) {
            currentStatus = GameStatus.DRAW_AGREED;
        } else if (timedOut) {
            currentStatus = GameStatus.TIMEOUT;
        } else {
            currentStatus = engine.getStatus();
        }
        boolean sendLegalMoves = currentStatus != GameStatus.RESIGNED
                && currentStatus != GameStatus.THREEFOLD_REPETITION
                && currentStatus != GameStatus.FIFTY_MOVE_RULE
                && currentStatus != GameStatus.INSUFFICIENT_MATERIAL
                && currentStatus != GameStatus.DRAW_AGREED
                && currentStatus != GameStatus.TIMEOUT;

        PieceDto[][] board = new PieceDto[BOARD_SIZE][BOARD_SIZE];
        List<LegalMove> legalMoves = new ArrayList<>();

        for (int row = 0; row < BOARD_SIZE; row++) {
            for (int col = 0; col < BOARD_SIZE; col++) {
                APiece piece = engine.getPiece(row, col);
                board[row][col] = PieceDto.from(piece);

                if (sendLegalMoves && piece.isPositionOccupied() && piece.isWhite() == engine.isWhiteTurn()) {
                    Position pos = new Position(row, col);
                    for (Position target : engine.getLegalMoves(pos)) {
                        legalMoves.add(toLegalMove(piece, row, col, target));
                    }
                }
            }
        }

        String turn;
        if (resigned) {
            turn = resignedWhite ? WHITE : BLACK;
        } else if (timedOut) {
            turn = disconnectedIsWhite ? WHITE : BLACK;
        } else {
            turn = engine.isWhiteTurn() ? WHITE : BLACK;
        }
        List<String> capturedW = capturedByWhite.stream().map(Enum::name).toList();
        List<String> capturedB = capturedByBlack.stream().map(Enum::name).toList();
        return ServerMessage.boardUpdate(board, turn, currentStatus.name(), legalMoves, lastMove, capturedW, capturedB, null, null);
    }

    // In Chess960 the king's castle destination (c/g-file) can coincide with a normal one-square
    // step, so a coordinate move to it is ambiguous. Express castling as "king onto its own rook"
    // instead — the engine translates that gesture back to the real castle. Standard games keep the
    // classic king-two-squares target so nothing about existing play or replays changes.
    private LegalMove toLegalMove(APiece piece, int row, int col, Position target) {
        if (CHESS960.equals(variant) && target.isCastle() && piece.isKing()) {
            King king = (King) piece;
            int rookFile = target.getCol() < 4 ? king.getQueensideRookFile() : king.getKingsideRookFile();
            return new LegalMove(row, col, row, rookFile);
        }
        return new LegalMove(row, col, target.getRow(), target.getCol());
    }

    private void sendTo(WebSocketSession ws, ServerMessage message) throws IOException {
        if (ws == null || !ws.isOpen()) return;
        ws.sendMessage(new TextMessage(objectMapper.writeValueAsString(message)));
    }
}
