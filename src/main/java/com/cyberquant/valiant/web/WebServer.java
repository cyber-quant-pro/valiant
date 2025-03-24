package com.cyberquant.valiant.web;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.Action;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.type.OrderType;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Executors;


@Slf4j
public class WebServer implements LifeCycle {

    private final App app;

    private HttpServer server;

    @SneakyThrows
    public WebServer(App app) {
        this.app = app;
    }

    @SneakyThrows
    @Override
    public void init() {
        server =create();
        server.createContext("/action", actionHandler());
        server.setExecutor(Executors.newFixedThreadPool(3));
        server.start();
        log.info("webServer init success,bind on {}", server.getAddress().getPort());
    }

    @Override
    public void destroy() {
        if(server != null) {
            server.stop(0);
        }
        log.info("webServer destroy success");
    }

    private HttpServer create(){
        int maxTimes = 10;
        int port = 8888;
        for (int i = 0; i < maxTimes; i++) {
            try{
                ++port;
                return HttpServer.create(new InetSocketAddress(port), 0);
            }catch (Exception e){
                if(e instanceof BindException){
                    log.warn("webServer bind port:{} exception,continue try...",port);
                    continue;
                }
                throw new RuntimeException(e);
            }
        }
        throw new RuntimeException("webServer init failed");
    }


    private HttpHandler actionHandler(){
        return exchange -> {
            String response;
            int statusCode;

            // 只处理 POST 请求
            if (!"POST".equals(exchange.getRequestMethod())) {
                response = JSONObject.toJSONString(
                        Map.of("error", "Method not allowed", "code", 405));
                statusCode = 405;
            } else {
                try {
                    // 读取请求体
                    InputStream is = exchange.getRequestBody();
                    String requestBody = new String(is.readAllBytes(), StandardCharsets.UTF_8);

                    // 解析 ActionRequest
                    ActionRequest request = JSONObject.parseObject(requestBody, ActionRequest.class);
                    log.info("http request: {}", requestBody);
                    if (request == null || request.getMethod() == null) {
                        throw new IllegalArgumentException("Invalid request format");
                    }

                    // 获取方法
                    String methodName = request.getMethod();
                    JSONObject params = request.getParams() != null ? request.getParams() : new JSONObject();

                    // 使用反射找到方法
                    Method[] methods = Action.class.getMethods();
                    Method targetMethod = null;
                    for (Method m : methods) {
                        if (m.getName().equals(methodName)) {
                            targetMethod = m;
                            break;
                        }
                    }

                    if (targetMethod == null) {
                        throw new NoSuchMethodException("Method " + methodName + " not found");
                    }

                    // 获取方法参数类型并映射参数
                    Class<?>[] parameterTypes = targetMethod.getParameterTypes();
                    Object[] arguments = new Object[parameterTypes.length];
                    String[] parameterNames = getParameterNames(methodName); // 假设参数名已知

                    if (parameterNames.length != parameterTypes.length) {
                        throw new IllegalArgumentException("Parameter count mismatch");
                    }

                    for (int i = 0; i < parameterTypes.length; i++) {
                        String paramName = parameterNames[i];
                        Class<?> paramType = parameterTypes[i];
                        Object value = params.get(paramName);

                        if (value == null && paramType.isPrimitive()) {
                            throw new IllegalArgumentException("Missing required parameter: " + paramName);
                        }

                        arguments[i] = convertValue(value, paramType, paramName);
                    }

                    // 调用方法
                    Object result = targetMethod.invoke(this.app.action(), arguments);

                    // 处理返回值
                    if (targetMethod.getReturnType() == Void.TYPE) {
                        response = JSONObject.toJSONString(
                                Map.of("success", true, "result", "Operation completed"));
                    } else {
                        response = JSONObject.toJSONString(
                                Map.of("success", true, "result", result));
                    }
                    statusCode = 200;

                } catch (NoSuchMethodException e) {
                    response = JSONObject.toJSONString(
                            Map.of("error", "Method not found", "code", 404));
                    statusCode = 404;
                } catch (IllegalArgumentException e) {
                    response = JSONObject.toJSONString(
                            Map.of("error", e.getMessage(), "code", 400));
                    statusCode = 400;
                } catch (Exception e) {
                    log.error(e.getMessage(), e);
                    String errorMsg = e.getMessage();
                    if(e instanceof InvocationTargetException){
                        errorMsg = ((InvocationTargetException)e).getTargetException().getMessage();
                    }
                    response = JSONObject.toJSONString(
                            Map.of("error", "Server error: " + errorMsg, "code", 500));
                    statusCode = 500;
                }
            }

            log.info("http response: {}", response);
            // 设置响应头
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] responseBytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(statusCode, responseBytes.length);

            // 发送响应
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(responseBytes);
                os.flush();
            }catch (Exception e) {
                log.error(e.getMessage(), e);
            }

        };
    }

    // 类型转换方法
    private Object convertValue(Object value, Class<?> targetType, String paramName) {
        if (value == null) {
            return null;
        }

        if (targetType == String.class) {
            return value.toString();
        } else if (targetType == double.class || targetType == Double.class) {
            return JSONObject.parseObject(value.toString(), Double.class);
        } else if (targetType == long.class || targetType == Long.class) {
            return JSONObject.parseObject(value.toString(), Long.class);
        } else if (targetType == int.class || targetType == Integer.class) {
            return JSONObject.parseObject(value.toString(), Integer.class);
        } else if (targetType == OrderType.class) {
            return OrderType.valueOf(value.toString());
        } else {
            throw new IllegalArgumentException("Unsupported parameter type: " + targetType.getName() + " for " + paramName);
        }
    }

    // 临时方法：获取参数名（实际应使用注解或配置文件）
    private String[] getParameterNames(String methodName) {
        return switch (methodName) {
            case "userLogin" ->  new String[]{};
            case "userLogout" ->  new String[]{};
            case "buyOpen" -> new String[]{"localSymbol", "price", "volume"};
            case "buyClose" -> new String[]{"localSymbol", "price", "volume"};
            case "sellOpen" -> new String[]{"localSymbol", "price", "volume"};
            case "sellClose" -> new String[]{"localSymbol", "price", "volume"};
            case "cancel" -> new String[]{"orderId", "localSymbol"};
            case "cancelAll" -> new String[]{};
            case "queryOrder" -> new String[]{"localSymbol", "from", "to"};
            case "queryTrade" -> new String[]{"localSymbol", "from", "to"};
            case "queryPosition" -> new String[]{"localSymbol"};
            case "queryAccount" -> new String[]{};
            default -> new String[]{};
        };
    }



}
