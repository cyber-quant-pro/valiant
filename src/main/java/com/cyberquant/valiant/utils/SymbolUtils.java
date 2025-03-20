package com.cyberquant.valiant.utils;

import com.google.common.collect.Maps;

import java.util.Map;

public class SymbolUtils {

    private static Map<String/*symbolCode*/,String/*exchangeCode*/> SYMBOL_EXCHANGE_MAPPING = Maps.newHashMap();


    public static String exchange(String localSymbol) {
        if (localSymbol == null) {
            return null;
        }
        return localSymbol.split("\\.")[1];
    }

    public static String symbol(String localSymbol) {
        if (localSymbol == null) {
            return null;
        }
        return localSymbol.split("\\.")[0];
    }

    public static String localSymbol(String symbol, String exchange) {
        return symbol + "." + exchange;
    }

    public static String product(String symbol) {
        if (symbol == null) {
            return null;
        }
        StringBuilder product = new StringBuilder();
        for (char c : symbol.toCharArray()) {
            if (c >= '0' && c <= '9') {
                return product.toString();
            }
            product.append(c);
        }
        return product.toString();
    }

    public static String month(String symbol) {
        if (symbol == null) {
            return null;
        }
        return symbol.substring(symbol.length() - 2);
    }


    public static String exchangeOf(String symbol) {
        return SYMBOL_EXCHANGE_MAPPING.get(symbol);
    }

    public static void updateSymbolExchangeMapping(String symbol, String exchange) {
        SYMBOL_EXCHANGE_MAPPING.put(symbol, exchange);
    }

    public static void main(String[] args) {
        System.out.println(product("rb2505"));
        System.out.println(month("rb2505"));
        System.out.println(product("PF512"));
        System.out.println(month("PF512"));
    }
}
