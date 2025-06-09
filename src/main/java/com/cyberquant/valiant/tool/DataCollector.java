package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.App;
import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.type.*;
import com.cyberquant.valiant.utils.FileUtils;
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

@Slf4j
public class DataCollector implements Strategy {

    private String dataDir;

    private String pcBarPath;

    private final List<String> symbols = new ArrayList<>();

    @Override
    public void init() {
        dataDir = checkDir();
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

        if (bar.getType() == BarType.PRICE_CHANGE_05) {
            String symbol = bar.getSymbol(); // 获取合约代码
            String exchangeCode = bar.getExchange().name(); // 获取交易所名称
            Path path = Paths.get(dataDir + "/pc05Bar", localSymbol(symbol, exchangeCode) + ".csv");
            FileUtils.append(path.toString(), bar);
        }
    }

    @Override
    public void onContract(Contract contract) {
        if (contract.getProduct() == Product.FUTURES) {
            symbols.add(contract.getSymbol());
        }

    }

    private String checkDir() {
        String path = System.getProperty("user.home") + File.separator + ".valiant" + File.separator + App.instance().name() + File.separator + "data";
        Path dirPath = Paths.get(path);

        try {
            if (Files.exists(dirPath)) {
                if (Files.isDirectory(dirPath)) {
                    log.warn("recorder data directory: {} already exists", dirPath.toAbsolutePath());
                } else {
                    log.error("recorder data path: {} already exists and not a directory", dirPath);
                    throw new RuntimeException("recorder data path already exists and not a directory");
                }
            } else {
                Files.createDirectories(dirPath);
                log.info("create recorder data directory: {}", dirPath.toAbsolutePath());
            }
        } catch (IOException e) {
            log.error("create recorder data directory failed: {}", dirPath, e);
            throw new RuntimeException("create recorder data directory failed", e);
        }
        return path;
    }
}
