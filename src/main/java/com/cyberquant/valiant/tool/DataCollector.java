package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.App;
import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.type.*;
import com.cyberquant.valiant.utils.FileUtils;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.cyberquant.valiant.utils.SymbolUtils.localSymbol;
import static com.cyberquant.valiant.utils.SymbolUtils.product;

/** 日线归档策略。订阅期货合约，将收到的日 Bar 追加到各合约的 CSV 文件。 */
@Slf4j
public class DataCollector implements Strategy {

    private String dataDir;

    private final List<String> symbols = new ArrayList<>();

    @SneakyThrows
    @Override
    public void init() {
        dataDir = System.getProperty("user.home") + File.separator + ".valiant" + File.separator + App.instance().name() + File.separator + "data";
        Files.createDirectories(Paths.get(dataDir + "/dBar"));
        App.instance().action().subscribe(symbols);
        log.info("DataCollector init success");
    }

    @Override
    public void onBar(Bar bar) {

        if (bar.getType() == BarType.DAY) {
            String symbol = bar.getSymbol(); // 获取合约代码
            String exchangeCode = bar.getExchange().name(); // 获取交易所名称
            Path path = Paths.get(dataDir + "/dBar", localSymbol(symbol, exchangeCode) + ".csv");
            FileUtils.append(path.toString(), bar);
        }
    }

    @Override
    public void onContract(Contract contract) {
        if (contract.getProduct() == Product.FUTURES) {
            symbols.add(contract.getSymbol());
        }

    }
}
