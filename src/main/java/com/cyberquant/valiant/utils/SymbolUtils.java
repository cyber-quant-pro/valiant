package com.cyberquant.valiant.utils;

public class SymbolUtils {



    public static String exchange(String localSymbol){
        if(localSymbol==null){
            return null;
        }
        return localSymbol.split("\\.")[1];
    }

    public static String symbol(String localSymbol){
        if(localSymbol==null){
            return null;
        }
        return localSymbol.split("\\.")[0];
    }

    public static void main(String[] args) {
        System.out.println(exchange("rb2505.CCFX"));
        System.out.println(symbol("rb2505.CCFX"));
    }
}
