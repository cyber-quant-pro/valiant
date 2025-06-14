package com.cyberquant.valiant.utils;

import com.cyberquant.valiant.type.Contract;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class ContractUtils {

    private static final Map<String, Contract> contractMap = new ConcurrentHashMap<>();


    public static void put(Contract contract) {
        if(Objects.isNull(contract)) {
            return;
        }
        contractMap.put(contract.getSymbol(), contract);
    }

    public static Contract get(String symbol) {
        return contractMap.get(symbol);
    }

    public static Set<String> keys(){
        return contractMap.keySet();
    }
}
