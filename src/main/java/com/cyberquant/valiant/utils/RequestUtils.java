package com.cyberquant.valiant.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.cyberquant.gallant.CThostFtdcRspInfoField;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;


@Slf4j
public class RequestUtils {

    private static AtomicInteger requestId = new AtomicInteger(0);

    private static final Map<Integer, CompletableFuture<String>> futures = new HashMap<>();
    private static final Map<Integer, JSONArray> multiData = new HashMap<>();

    public static int nextId(){
        return requestId.incrementAndGet();
    }

    @SneakyThrows
    public static void justDo(CompletableFuture<?> future){
        future.get(5, TimeUnit.SECONDS);
    }


    @SneakyThrows
    public static String justDoCall(CompletableFuture<String> future){
        return future.get(5, TimeUnit.SECONDS);
    }


    public static CompletableFuture<String> call(CTPRequest request, int requestId) {
        CompletableFuture<String> future = new CompletableFuture<>();
        futures.put(requestId, future);
        int res = 0;
        try {
            res = request.execute(requestId);
        } catch (Exception e) {
            futures.remove(requestId);
            throw new RuntimeException(e);
        }
        if (res != 0) {
            futures.remove(requestId);
            throw new RuntimeException(errorMsgOf(res));
        }
        return future;
    }

    @SuppressWarnings("unchecked")
    public static CompletableFuture<Void> run(CTPRequest request, int requestId) {
        CompletableFuture future = new CompletableFuture<>();
        futures.put(requestId, future);
        int res = 0;
        try {
            res = request.execute(requestId);
        } catch (Exception e) {
            futures.remove(requestId);
            throw new RuntimeException(e);
        }
        if (res != 0) {
            futures.remove(requestId);
            throw new RuntimeException(errorMsgOf(res));
        }

        return future;
    }


    public interface CTPRequest {
        int execute(int requestId);
    }

    @SneakyThrows
    public static  <T> void handleResponse(T data, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
        CompletableFuture<String> future = futures.get(nRequestID);
        if (future == null) {
            log.warn("request id:{}没有找到对应的future,数据为:{},响应为:{},", nRequestID, JSON.toJSONString(data), JSON.toJSONString(pRspInfo));
            return;
        }

        if (pRspInfo != null && pRspInfo.getErrorID() != 0) {
            future.completeExceptionally(new RuntimeException(pRspInfo.getErrorMsg()));
        } else {
            if(!bIsLast){
                JSONArray dataArray = multiData.getOrDefault(nRequestID, new JSONArray());
                dataArray.add(JSON.toJSON(data));
                multiData.put(nRequestID, dataArray);
            }else{
                futures.remove(nRequestID);
                JSONArray dataArray = multiData.get(nRequestID);
                if(Objects.isNull(dataArray)){
                    future.complete(JSON.toJSONString(data));
                }else{
                    multiData.remove(nRequestID);
                    dataArray.add(JSON.toJSON(data));
                    future.complete(dataArray.toJSONString());
                }
            }

        }
    }

    private static String errorMsgOf(int res) {

        if(res == -1){
            return "网络连接失败";
        }else if (res == -2){
            return "未处理请求超过许可数";
        }else if (res == -3){
            return "每秒发送请求数超过许可数";
        }else{
            return "未知错误";
        }
    }
}
