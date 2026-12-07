package com.cyberquant.valiant.web;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.Action;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.type.OrderType;
import com.cyberquant.valiant.web.WebApiSupport.CachedResponse;
import com.cyberquant.valiant.web.WebApiSupport.IdempotencyCache;
import com.cyberquant.valiant.web.WebApiSupport.IdempotencyKeyConflictException;
import com.cyberquant.valiant.web.WebApiSupport.PayloadTooLargeException;
import com.cyberquant.valiant.web.WebApiSupport.ReplayGuard;
import com.cyberquant.valiant.web.WebApiSupport.UnauthorizedException;
import com.sun.net.httpserver.HttpExchange;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 对外提供现有交易动作的 Web API。
 */
@Slf4j
public final class TradingWebApi implements WebApi {

    private static final Set<String> ALLOWED_ACTIONS = Set.of("buyOpen", "buyClose", "sellOpen", "sellClose",
        "cancel", "cancelAll", "queryOrder", "queryTrade", "queryPosition", "queryAccount");

    private final String appName;
    private final String authenticationToken;
    private final Supplier<Action> currentAction;
    private final ReplayGuard timestampGuard = new ReplayGuard();
    private final IdempotencyCache idempotencyCache = new IdempotencyCache();

    public TradingWebApi(App app, String authenticationToken) {
        this(Objects.requireNonNull(app, "app").name(), authenticationToken, app::action);
    }

    TradingWebApi(String appName, String authenticationToken, Supplier<Action> currentAction) {
        this.appName = Objects.requireNonNull(appName, "appName");
        this.authenticationToken = authenticationToken;
        this.currentAction = Objects.requireNonNull(currentAction, "currentAction");
    }

    @Override
    public void registerRoutes(RouteRegistry routes) {
        if (authenticationToken == null || authenticationToken.length() < 32) {
            throw new IllegalStateException("webAuthToken must contain at least 32 characters");
        }
        routes.add("/action", this::handleAction);
    }

    private void handleAction(HttpExchange exchange) throws IOException {
        try (WebApiSupport.RequestLog ignored = WebApiSupport.beginRequest(log, exchange, appName, appName)) {
            handleActionRequest(exchange);
        }
    }

    private void handleActionRequest(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            WebApiSupport.sendTradingError(exchange, 405, "Method not allowed");
            return;
        }
        try {
            WebApiSupport.authenticate(exchange, authenticationToken);
            ActionPayload payload = readRequest(exchange);
            ActionRequest request = payload.request();
            if (request == null || request.getMethod() == null) {
                throw new IllegalArgumentException("Invalid request format");
            }
            String methodName = request.getMethod();
            if (!ALLOWED_ACTIONS.contains(methodName)) {
                throw new NoSuchMethodException("Method " + methodName + " is not allowed");
            }
            timestampGuard.validateTimestamp(exchange);
            if (!methodName.startsWith("query")) {
                invokeIdempotently(exchange, request, methodName, payload.fingerprint());
                return;
            }
            Object result = invoke(request, methodName);
            WebApiSupport.sendJson(exchange, 200, result);
        } catch (PayloadTooLargeException e) {
            WebApiSupport.sendTradingError(exchange, 413, e.getMessage());
        } catch (UnauthorizedException e) {
            WebApiSupport.sendTradingError(exchange, 401, e.getMessage());
        } catch (IdempotencyKeyConflictException e) {
            WebApiSupport.sendTradingError(exchange, 409, e.getMessage());
        } catch (NoSuchMethodException e) {
            WebApiSupport.sendTradingError(exchange, 404, "Method not found");
        } catch (IllegalArgumentException e) {
            WebApiSupport.sendTradingError(exchange, 400, e.getMessage());
        } catch (Exception e) {
            Throwable cause = e instanceof InvocationTargetException invocation ? invocation.getTargetException() : e;
            log.error("event={} type={}", LogEvents.HTTP_REQUEST_FAILED, cause.getClass().getSimpleName(), cause);
            WebApiSupport.sendTradingError(exchange, 500, "Server error");
        }
    }

    private static ActionPayload readRequest(HttpExchange exchange) throws IOException {
        try (InputStream input = exchange.getRequestBody()) {
            byte[] bytes = WebApiSupport.readRequestBody(input);
            ActionRequest request = JSON.parseObject(bytes, ActionRequest.class);
            return new ActionPayload(request, WebApiSupport.fingerprint(exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(), new String(bytes, java.nio.charset.StandardCharsets.UTF_8)));
        }
    }

    private void invokeIdempotently(HttpExchange exchange, ActionRequest request, String methodName,
                                    String fingerprint) throws IOException, ReflectiveOperationException {
        IdempotencyCache.Permit permit = idempotencyCache.acquire(exchange, fingerprint);
        if (!permit.owner()) {
            WebApiSupport.sendCached(exchange, permit.awaitResponse());
            return;
        }
        CachedResponse response;
        try {
            response = WebApiSupport.cachedResponse(200, invoke(request, methodName), null);
        } catch (RuntimeException | Error | ReflectiveOperationException e) {
            permit.fail(e);
            throw e;
        }
        permit.complete(response);
        WebApiSupport.sendCached(exchange, response);
    }

    private Object invoke(ActionRequest request, String methodName) throws ReflectiveOperationException {
        Method targetMethod = actionMethod(methodName);
        Class<?>[] parameterTypes = targetMethod.getParameterTypes();
        String[] parameterNames = parameterNames(methodName);
        if (parameterNames.length != parameterTypes.length) {
            throw new IllegalArgumentException("Parameter count mismatch");
        }
        JSONObject params = request.getParams() == null ? new JSONObject() : request.getParams();
        Object[] arguments = new Object[parameterTypes.length];
        for (int index = 0; index < parameterTypes.length; index++) {
            Object value = params.get(parameterNames[index]);
            if (value == null && parameterTypes[index].isPrimitive()) {
                throw new IllegalArgumentException("Missing required parameter: " + parameterNames[index]);
            }
            arguments[index] = convertValue(value, parameterTypes[index], parameterNames[index]);
        }
        Object result = targetMethod.invoke(currentAction.get(), arguments);
        if (targetMethod.getReturnType() == Void.TYPE) {
            return Map.of("success", true, "result", "Operation completed");
        }
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("result", result);
        return response;
    }

    static Method actionMethod(String methodName) throws NoSuchMethodException {
        return switch (methodName) {
            case "buyOpen", "buyClose", "sellOpen", "sellClose" ->
                Action.class.getMethod(methodName, String.class, double.class, int.class);
            case "cancel" -> Action.class.getMethod(methodName, String.class, String.class);
            case "cancelAll", "queryAccount" -> Action.class.getMethod(methodName);
            case "queryOrder", "queryTrade" ->
                Action.class.getMethod(methodName, String.class, LocalDateTime.class, LocalDateTime.class);
            case "queryPosition" -> Action.class.getMethod(methodName, String.class);
            default -> throw new NoSuchMethodException("Method " + methodName + " is not allowed");
        };
    }

    static Object convertValue(Object value, Class<?> targetType, String parameterName) {
        if (value == null) {
            return null;
        }
        if (targetType == String.class) {
            return value.toString();
        }
        if (targetType == double.class || targetType == Double.class) {
            return JSONObject.parseObject(value.toString(), Double.class);
        }
        if (targetType == long.class || targetType == Long.class) {
            return JSONObject.parseObject(value.toString(), Long.class);
        }
        if (targetType == int.class || targetType == Integer.class) {
            return JSONObject.parseObject(value.toString(), Integer.class);
        }
        if (targetType == LocalDateTime.class) {
            return LocalDateTime.parse(value.toString());
        }
        if (targetType == OrderType.class) {
            return OrderType.valueOf(value.toString());
        }
        throw new IllegalArgumentException("Unsupported parameter type: " + targetType.getName()
            + " for " + parameterName);
    }

    private static String[] parameterNames(String methodName) {
        return switch (methodName) {
            case "buyOpen", "buyClose", "sellOpen", "sellClose" ->
                new String[] {"localSymbol", "price", "volume"};
            case "cancel" -> new String[] {"orderId", "localSymbol"};
            case "cancelAll", "queryAccount" -> new String[] {};
            case "queryOrder", "queryTrade" -> new String[] {"localSymbol", "from", "to"};
            case "queryPosition" -> new String[] {"localSymbol"};
            default -> new String[] {};
        };
    }

    private record ActionPayload(ActionRequest request, String fingerprint) {
    }
}
