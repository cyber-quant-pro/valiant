package com.cyberquant.valiant.utils;

import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.type.Product;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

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


    public static List<Contract> getAll() {
        return new ArrayList<>(contractMap.values());
    }

    public static List<Contract> futures() {
        return contractMap.values().stream()
                .filter(c->Objects.equals(c.getProduct(), Product.FUTURES))
                .collect(Collectors.toList());
    }

    public static Set<String> keys(){
        return contractMap.keySet();
    }
}
