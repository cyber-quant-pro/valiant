package com.cyberquant.valiant.utils;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import org.junit.Test;

public class PostUtilsTest {

    @Test
    public void blankWebhookSkipsNotificationWithoutFailure() {
        JSONObject config = new JSONObject();
        config.put("webhook", " \t ");
        App.useConfig("post-test", config);

        PostUtils.post("title", "content");
    }

    @Test
    public void missingWebhookSkipsNotificationWithoutFailure() {
        App.useConfig("post-test", new JSONObject());

        PostUtils.post("title", "content");
    }
}
