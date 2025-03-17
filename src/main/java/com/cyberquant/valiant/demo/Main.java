package com.cyberquant.valiant.demo;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;

public class Main {


    public static void main(String[] args) {

        String configJson = "{\n" +
                "  \"connectInfo\": {\n" +
                "    \"userid\": \"66666688\",\n" +
                "    \"password\": \"Jyqh98jyqh\",\n" +
                "    \"brokerId\": \"4050\",\n" +
                "    \"investorId\": \"66666688\",\n" +
                "    \"mdAddress\": \"tcp://116.236.187.50:5040\",\n" +
                "    \"tdAddress\": \"tcp://116.236.187.50:5046\",\n" +
                "    \"productInfo\": \"\",\n" +
                "    \"appid\": \"client_cyberquant_1.0.0\",\n" +
                "    \"authCode\": \"IGIGJ8Q7458662WA\",\n" +
                "    \"tdLibPath\": \"C:\\\\Users\\\\29002\\\\IdeaProjects\\\\valiant\\\\lib\\\\thosttraderapi_se.dll\",\n" +
                "    \"mdLibPath\": \"C:\\\\Users\\\\29002\\\\IdeaProjects\\\\valiant\\\\lib\\\\thostmduserapi_se.dll\"\n" +
                "  },\n" +
                "  \"interface\": \"ctp\",\n" +
                "  \"useTd\": true\n" +
                "}";
        JSONObject config = JSONObject.parseObject(configJson);
        App app = App.useConfig(config);

        app.addStrategy(new DoubleMa());

        app.init();

    }
}
