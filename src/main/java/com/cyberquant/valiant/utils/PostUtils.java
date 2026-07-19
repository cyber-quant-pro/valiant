package com.cyberquant.valiant.utils;


import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.type.Direction;
import com.cyberquant.valiant.type.Offset;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.commons.lang3.StringUtils;

import java.util.concurrent.TimeUnit;

/**
 * 消息推送工具类，目前仅支持飞书推送
 */
@Slf4j
public class PostUtils {

    private static final long WEBHOOK_TIMEOUT_SECONDS = 5;

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
        .callTimeout(WEBHOOK_TIMEOUT_SECONDS, TimeUnit.SECONDS).build();

    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8");

    public static void orderFail(String localSymbol, Offset offset, Direction direction,int volume, String reason){
        JSONObject post = postTpl();
        String offsetDesc = Offset.OPEN.equals(offset)?"开":Offset.CLOSE.equals(offset)?"平": offset.name();
        String appName = App.instance().name();
        title(post,appName+offsetDesc+"仓失败");
        addText(post, localSymbol + " " + direction + " " + volume + "手失败,原因为:" + reason);
        feishuPost(post.toString());
    }

    public static void openFail(String localSymbol, Direction direction,int volume,String reason){
        JSONObject post = postTpl();
        title(post,"开仓失败");
        addText(post, localSymbol + " " + direction + " " + volume + "手失败,原因为:" + reason);
        feishuPost(post.toString());
    }

    public static void closeFail(String localSymbol, Direction direction,int volume,String reason){
        JSONObject post = postTpl();
        title(post,"平仓失败");
        addText(post, localSymbol + " " + direction + " " + volume + "手失败,原因为:" + reason);
        feishuPost(post.toString());
    }

    public static void post(String title,String content){
        JSONObject post = postTpl();
        title(post,title);
        addText(post,content);
        feishuPost(post.toString());
    }




    private static JSONObject postTpl(){
        JSONObject r = new JSONObject();
        r.put("msg_type","post");

        JSONObject obj = new JSONObject();
        obj.put("post",new JSONObject());
        obj.getJSONObject("post").put("zh_cn",new JSONObject());
        obj.getJSONObject("post").getJSONObject("zh_cn").put("title","");
        obj.getJSONObject("post").getJSONObject("zh_cn").put("content",new JSONArray());

        r.put("content",obj);
        return r;
    }

    private static void title(JSONObject tpl,String title){
        tpl.getJSONObject("content").getJSONObject("post").getJSONObject("zh_cn").put("title",title);
    }

    private static void addText(JSONObject tpl,String text){
        JSONArray c = new JSONArray();
        JSONObject t = new JSONObject();
        t.put("tag","text");
        t.put("text",text);
        c.add(t);
        tpl.getJSONObject("content").getJSONObject("post").getJSONObject("zh_cn").getJSONArray("content").add(c);
    }


    private static void feishuPost(String jsonBody){
        String webhook = App.instance().config().getString("webhook");
        if (StringUtils.isBlank(webhook)) {
            log.debug("webhook not config,ignore!");
            return;
        }

        try {
            RequestBody body = RequestBody.create(jsonBody, JSON_MEDIA_TYPE);
            Request request = new Request.Builder().url(webhook).post(body).build();
            try (Response response = CLIENT.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    log.error("feishu post failed, responseCode={}", response.code());
                }
            }
        } catch (Exception e) {
            log.error("feishu post error", e);
        }
    }

}
