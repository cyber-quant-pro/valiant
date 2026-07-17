package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.type.Exchange;
import com.cyberquant.valiant.utils.SymbolUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 提供生成尾盘和日 Bar 所需的合约级交易时段边界。
 */
final class BarSessionCalendar {

    private static final DateTimeFormatter TRADING_DAY_FORMATTER = DateTimeFormatter.BASIC_ISO_DATE;

    private static final LocalTime DEFAULT_DAY_CLOSE = LocalTime.of(15, 0);

    private static final LocalTime CFFEX_TREASURY_DAY_CLOSE = LocalTime.of(15, 15);

    private static final LocalTime CFFEX_TREASURY_EXPIRY_DAY_CLOSE = LocalTime.of(11, 30);

    private static final Set<String> CFFEX_TREASURY_PRODUCTS = Set.of("T", "TF", "TS", "TL");

    private static final Map<Exchange, LocalTime> STANDARD_DAY_CLOSES = Map.of(
        Exchange.CFFEX, DEFAULT_DAY_CLOSE,
        Exchange.SHFE, DEFAULT_DAY_CLOSE,
        Exchange.CZCE, DEFAULT_DAY_CLOSE,
        Exchange.DCE, DEFAULT_DAY_CLOSE,
        Exchange.INE, DEFAULT_DAY_CLOSE,
        Exchange.GFEX, DEFAULT_DAY_CLOSE);

    /**
     * 返回合约当前交易日的日盘收盘时刻。
     *
     * @param tradingDay CTP 交易日，格式 yyyyMMdd
     * @param exchange 交易所
     * @param symbol 合约代码
     * @return 日盘收盘时刻
     */
    LocalDateTime dayClose(String tradingDay, Exchange exchange, String symbol, Contract contract) {
        LocalDate closeDate = LocalDate.parse(tradingDay, TRADING_DAY_FORMATTER);
        return LocalDateTime.of(closeDate, closeTime(closeDate, exchange, symbol, contract));
    }

    /**
     * 返回指定交易日聚合类型的确定性截止点。
     *
     * @param type 聚合类型，仅支持 TAIL 和 DAY
     * @param tradingDay CTP 交易日
     * @param exchange 交易所
     * @param symbol 合约代码
     * @return 左闭右开聚合区间的结束时刻
     */
    LocalDateTime aggregateCutoff(BarType type, String tradingDay, Exchange exchange, String symbol,
        Contract contract) {
        LocalDateTime close = dayClose(tradingDay, exchange, symbol, contract);
        if (type == BarType.TAIL) {
            return close.minusMinutes(1);
        }
        if (type == BarType.DAY) {
            return close;
        }
        throw new IllegalArgumentException("unsupported trading-day aggregate type: " + type);
    }

    private static LocalTime closeTime(LocalDate tradingDay, Exchange exchange, String symbol, Contract contract) {
        LocalTime standardClose = STANDARD_DAY_CLOSES.get(exchange);
        if (standardClose == null) {
            throw new IllegalStateException("unsupported exchange session: " + exchange);
        }
        String product = SymbolUtils.product(symbol);
        if (exchange == Exchange.CFFEX && product != null
            && CFFEX_TREASURY_PRODUCTS.contains(product.toUpperCase(Locale.ROOT))) {
            if (contract == null || contract.getExpireDate() == null) {
                throw new IllegalStateException("missing expiry for CFFEX treasury contract: " + symbol);
            }
            if (tradingDay.equals(contract.getExpireDate().toLocalDate())) {
                return CFFEX_TREASURY_EXPIRY_DAY_CLOSE;
            }
            return CFFEX_TREASURY_DAY_CLOSE;
        }
        return standardClose;
    }
}
