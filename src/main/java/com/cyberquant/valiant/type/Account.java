package com.cyberquant.valiant.type;


import com.alibaba.fastjson2.JSONObject;
import lombok.Data;

@Data
public class Account {

    private String accountId;

    private double balance;

    private double currMargin;

    private double available;



    public Account(JSONObject data) {
        this.accountId = data.getString("accountID");
        this.balance = data.getDouble("balance");
        this.currMargin = data.getDouble("currMargin");
        this.available = data.getDouble("available");
    }


}
