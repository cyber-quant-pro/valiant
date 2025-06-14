package com.cyberquant.valiant.utils;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.type.Direction;

public class SlippageUtils {

    /**
     * 根据配置计算可容忍的滑点价
     *
     * @param localSymbol 合约编码 如FG509.CZCE
     * @param originPrice 原始价格
     * @param direction 买卖方向
     * @return 最终价格
     */
    public static double calc(String localSymbol, double originPrice, Direction direction){
        JSONObject config = App.instance().config();
        Contract contract = ContractUtils.get(SymbolUtils.symbol(localSymbol));
        JSONObject  slippageConfig = (JSONObject) App.instance().config().get("slippage");
        if(slippageConfig == null){
            return originPrice;
        }

        double price4SlipTick = originPrice;
        double price4SlipRate = originPrice;

        Integer maxSlipTick = slippageConfig.getInteger("maxSlipTick");
        if(maxSlipTick != null&&contract!=null){
            price4SlipTick = direction == Direction.BUY?
                    price4SlipTick+maxSlipTick*contract.getPriceTick():
                    price4SlipTick-maxSlipTick*contract.getPriceTick();
        }

        Double maxSlipRate = slippageConfig.getDouble("maxSlipRate");
        if(maxSlipRate != null&&contract!=null){
            price4SlipRate = direction == Direction.BUY?
                    Math.ceil(price4SlipRate*(1+maxSlipRate)/contract.getPriceTick())*contract.getPriceTick():
                    Math.floor(price4SlipRate*(1-maxSlipRate)/contract.getPriceTick())*contract.getPriceTick();

        }

        return direction == Direction.BUY ?
                Math.min(price4SlipTick, price4SlipRate) :
                Math.max(price4SlipTick, price4SlipRate);
    }
}
