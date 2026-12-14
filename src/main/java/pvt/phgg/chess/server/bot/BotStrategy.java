package pvt.phgg.chess.server.bot;

import pvt.phgg.chess.GameEngine;
import pvt.phgg.chess.Position;

public interface BotStrategy {
    Position[] chooseMove(GameEngine engine, boolean isWhite);

    default void recordOpponentMove(int fromRow, int fromCol, int toRow, int toCol) {}

    // Whether the bot now and then offers its opponent a draw. The offers are random, not
    // based on the position, so only the Random bot makes them.
    default boolean offersDraws() {
        return false;
    }
}
