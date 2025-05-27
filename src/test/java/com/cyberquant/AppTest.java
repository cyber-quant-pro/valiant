//package com.cyberquant;
//
//
//import com.alibaba.fastjson2.JSONObject;
//import com.cyberquant.valiant.App;
//import org.junit.Test;
//
///**
// * Unit test for simple App.
// */
//public class AppTest  {
//
//
//
//    /**
//     * Rigourous Test :-)
//     */
//    @Test
//    public void testApp() {
//        String config = "{\n" +
//                "  \"connectInfo\": {\n" +
//                "    \"userId\": \"225622\",\n" +
//                "    \"password\": \"ZAIjian04551*\",\n" +
//                "    \"brokerId\": \"9999\",\n" +
//                "    \"investorId\": \"225622\",\n" +
//                "    \"mdAddress\": \"tcp://180.168.146.187:10211\",\n" +
//                "    \"tdAddress\": \"tcp://180.168.146.187:10201\",\n" +
//                "    \"productInfo\": \"\",\n" +
//                "    \"appId\": \"simnow_client_test\",\n" +
//                "    \"authCode\": \"0000000000000000\"\n" +
//                "  },\n" +
//                "  \"interface\": \"ctp\",\n" +
//                "  \"useTd\": true,\n" +
//                "  \"preferCloseToday\": true\n" +
//                "}";
//        App app = App.useConfig("test",JSONObject.parseObject(config));
//        app.init();
//
//    }
//}
