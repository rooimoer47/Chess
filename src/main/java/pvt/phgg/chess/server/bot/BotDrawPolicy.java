package pvt.phgg.chess.server.bot;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import pvt.phgg.chess.server.analysis.AnalysisException;
import pvt.phgg.chess.server.analysis.PositionAnalyzer;
import pvt.phgg.chess.server.analysis.PositionEval;

// Decides whether a bot takes a draw its opponent offers: only when Stockfish says the bot is behind.
// Without an evaluation (no engine, or it failed) the bot plays on.
@Component
public class BotDrawPolicy {

    private static final Logger log = LoggerFactory.getLogger(BotDrawPolicy.class);

    // Half a pawn. Black is evaluated slightly behind from the first move, so counting any deficit
    // would let White have a draw against a bot straight away.
    static final int BEHIND_CP = 50;

    private final PositionAnalyzer analyzer;

    public BotDrawPolicy(PositionAnalyzer analyzer) {
        this.analyzer = analyzer;
    }

    // Can take seconds, so don't call it holding a game session's lock.
    public boolean acceptsDraw(String epd, boolean chess960, boolean botIsWhite) {
        if (!analyzer.isAvailable()) {
            log.warn("Stockfish is not available; the bot declines the draw offer");
            return false;
        }
        try {
            return isBehind(analyzer.analyze(epd, chess960), botIsWhite);
        } catch (AnalysisException | RuntimeException e) {
            log.warn("Could not evaluate a draw offer; the bot declines it: {}", e.getMessage());
            return false;
        }
    }

    private static boolean isBehind(PositionEval eval, boolean botIsWhite) {
        int sign = botIsWhite ? 1 : -1;
        if (eval.mateIn() != null) return sign * eval.mateIn() < 0;
        return sign * eval.evalCp() <= -BEHIND_CP;
    }
}
