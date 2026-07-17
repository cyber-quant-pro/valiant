package com.cyberquant.valiant.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.web.WebApiSupport.PayloadTooLargeException;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public class WebServerTest {

    @Test
    public void compatibilityWrapperStartsAndStopsIdempotently() {
        WebServer webServer = new WebServer(app(), WebApiServerConfig.fixed(0, 1, 10, "web-server-compatibility-test"));
        webServer.init();
        webServer.init();

        assertTrue(webServer.isRunning());
        assertTrue(webServer.port() > 0);

        webServer.destroy();
        webServer.destroy();
        assertFalse(webServer.isRunning());
        assertTrue(webServer.shutdownCompletion().isDone());
    }

    @Test
    public void actionRoutingUsesExactOverloadAndParsesIsoDateTime() throws Exception {
        assertEquals(3, TradingWebApi.actionMethod("queryOrder").getParameterCount());
        assertEquals(LocalDateTime.class, TradingWebApi.actionMethod("queryOrder").getParameterTypes()[1]);

        LocalDateTime expected = LocalDateTime.of(2026, 7, 16, 10, 0);
        assertEquals(expected, TradingWebApi.convertValue(expected.toString(), LocalDateTime.class, "from"));
    }

    @Test
    public void allTenAllowedActionsResolveToTheirExactSignatures() throws Exception {
        Map<String, List<Class<?>>> signatures = Map.of("buyOpen", List.of(String.class, double.class, int.class),
            "buyClose", List.of(String.class, double.class, int.class),
            "sellOpen", List.of(String.class, double.class, int.class),
            "sellClose", List.of(String.class, double.class, int.class),
            "cancel", List.of(String.class, String.class),
            "cancelAll", List.of(),
            "queryOrder", List.of(String.class, LocalDateTime.class, LocalDateTime.class),
            "queryTrade", List.of(String.class, LocalDateTime.class, LocalDateTime.class),
            "queryPosition", List.of(String.class),
            "queryAccount", List.of());

        for (Map.Entry<String, List<Class<?>>> entry : signatures.entrySet()) {
            assertEquals(entry.getValue(), List.of(TradingWebApi.actionMethod(entry.getKey()).getParameterTypes()));
        }
        assertThrows(NoSuchMethodException.class, () -> TradingWebApi.actionMethod("userLogin"));
    }

    @Test
    public void oversizedRequestBodyIsRejectedBeforeJsonParsing() {
        ByteArrayInputStream input = new ByteArrayInputStream(new byte[WebApiSupport.MAX_REQUEST_BODY_BYTES + 1]);
        assertThrows(PayloadTooLargeException.class, () -> WebApiSupport.readRequestBody(input));
    }

    private static App app() {
        JSONObject config = new JSONObject();
        config.put("pattern", "web-test");
        config.put("webAuthToken", "0123456789abcdef0123456789abcdef");
        return App.useConfig("web-test", config);
    }
}
