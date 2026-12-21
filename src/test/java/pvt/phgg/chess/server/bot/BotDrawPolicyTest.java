package pvt.phgg.chess.server.bot;

import org.junit.jupiter.api.Test;
import pvt.phgg.chess.server.analysis.AnalysisException;
import pvt.phgg.chess.server.analysis.PositionAnalyzer;
import pvt.phgg.chess.server.analysis.PositionEval;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BotDrawPolicyTest {

    private static final String EPD = "8/8/8/8/8/8/8/8 w - -";

    private final PositionAnalyzer analyzer = mock(PositionAnalyzer.class);
    private final BotDrawPolicy policy = new BotDrawPolicy(analyzer);

    private boolean accepts(Integer cp, Integer mate, boolean botIsWhite) throws AnalysisException {
        when(analyzer.isAvailable()).thenReturn(true);
        when(analyzer.analyze(EPD, false)).thenReturn(new PositionEval(cp, mate, "e2e4", null, 16));
        return policy.acceptsDraw(EPD, false, botIsWhite);
    }

    @Test
    void acceptsOnlyWhenTheBotIsBehind() throws Exception {
        assertTrue(accepts(-200, null, true));
        assertFalse(accepts(200, null, true));
        assertTrue(accepts(200, null, false));
        assertFalse(accepts(-200, null, false));
    }

    @Test
    void declinesInALevelPosition() throws Exception {
        assertFalse(accepts(0, null, true));
        assertFalse(accepts(30, null, false), "White's first-move edge doesn't count as Black being behind");
        assertTrue(accepts(BotDrawPolicy.BEHIND_CP, null, false));
    }

    @Test
    void acceptsWhenGettingMatedAndDeclinesWhenMating() throws Exception {
        assertTrue(accepts(null, -3, true));
        assertFalse(accepts(null, 3, true));
        assertTrue(accepts(null, 3, false));
        assertFalse(accepts(null, -3, false));
    }

    @Test
    void declinesWithoutAnEvaluation() throws Exception {
        when(analyzer.isAvailable()).thenReturn(false);
        assertFalse(policy.acceptsDraw(EPD, false, true));

        when(analyzer.isAvailable()).thenReturn(true);
        when(analyzer.analyze(anyString(), anyBoolean())).thenThrow(new AnalysisException("engine died"));
        assertFalse(policy.acceptsDraw(EPD, false, true));
    }
}
