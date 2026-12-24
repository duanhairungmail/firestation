package cn.firestation.query;

import cn.firestation.storage.SampleWriter.Cursor;
import cn.firestation.storage.SampleWriter.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

class PageTokensTest {
    private final PageTokens tokens = new PageTokens();
    private final Filter first = new Filter("C-A", "C72", 10, 20, 1, "h3");
    private final Cursor cursor = new Cursor(first, 9, 11, 7, "42b45f70-db40-4140-9301-858cbd8645d5");

    @Test void roundTripPreservesCeilingAndAllThreeSortKeys() {
        assertEquals(cursor, tokens.history(first, tokens.history(cursor)));
        assertNull(tokens.history(first, null));
        assertNull(tokens.history(null));
    }

    @Test void cannotAlterCeilingOrReuseWithAnotherSelectionOrProcess() {
        String token = tokens.history(cursor);
        assertThrows(ResponseStatusException.class, () -> tokens.history(first, "8" + token.substring(1)));
        var changed = new Filter("C-A", "C72", 10, 20, 2, "h3");
        assertThrows(ResponseStatusException.class, () -> tokens.history(changed, token));
        assertThrows(ResponseStatusException.class, () -> new PageTokens().history(first, token));
        assertThrows(ResponseStatusException.class, () -> tokens.decode("devices:null:", token));
    }

    @Test void deviceKeyMayContainUnderscoresAndKeywordIsLiteral() {
        String context = "devices:smoke:一号";
        String page = tokens.encode(context, "S_TEST-01");
        assertEquals("S_TEST-01", tokens.decode(context, page));
        assertThrows(ResponseStatusException.class, () -> tokens.decode(context + "站", page));
    }
}
