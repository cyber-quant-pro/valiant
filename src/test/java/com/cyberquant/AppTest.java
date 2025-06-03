package com.cyberquant;


import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.type.Order;
import com.cyberquant.valiant.type.Position;
import com.cyberquant.valiant.type.PositionDetail;
import com.cyberquant.valiant.type.Trade;
import org.apache.commons.collections4.CollectionUtils;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Unit test for simple App.
 */
public class AppTest  {



    /**
     * Rigourous Test :-)
     */
    @Test
    public void testApp() throws InterruptedException {
//        JSONObject appConfig = JSON.parseObject(ClassLoader.getSystemResource("simnow724AppConfig.json"));
//        App app = App.useConfig("tmp", appConfig);
//        app.init();
//        ExecutorService executorService = Executors.newFixedThreadPool(30);
//
//        for (int i = 0; i < 30; i++) {
//            executorService.submit(() -> {
//                try {
//                    List<Trade> trades = app.action().queryTrade("bu2507", null, null);
//                } catch (Throwable e) {
//                    e.printStackTrace();
//                }
//            });
//
//        }
//
//        Thread.sleep(1000*30);

    }
}
