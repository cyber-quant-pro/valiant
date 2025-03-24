package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.App;
import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.type.Interval;
import com.cyberquant.valiant.type.Product;
import com.cyberquant.valiant.utils.FileUtils;
import lombok.extern.slf4j.Slf4j;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.cyberquant.valiant.utils.SymbolUtils.localSymbol;
import static com.cyberquant.valiant.utils.SymbolUtils.product;

@Slf4j
public class LatestCollector implements Strategy {

    private String latestDataPath;
    private static final int MAX_BARS = 30; // 最大保存 30 个 Bar
    private List<String> symbols = new ArrayList<>();


    @Override
    public void init() {
        latestDataPath = checkDir();
        App.instance().action().subscribe(symbols);
        log.info("LatestCollector  init success");
    }

    @Override
    public void onContract(Contract contract) {
        if(contract.getProduct()== Product.FUTURES){
            symbols.add(contract.getSymbol());
        }
    }

    @Override
    public void onBar(Bar bar) {
        if (bar.getInterval() != Interval.DAY) {
            return;
        }

        String exchangeCode = bar.getExchange().name(); // 获取交易所名称
        String symbol = bar.getSymbol(); // 获取合约代码

        // 从文件中读取现有数据，更新并写回
        Path path = Paths.get(latestDataPath, exchangeCode, product(symbol), localSymbol(symbol, exchangeCode) + ".csv");
        List<Bar> bars = FileUtils.load(path.toString());
        bars.add(bar);
        if (bars.size() > MAX_BARS) {
            bars.remove(0);
        }
        FileUtils.overwrite(path.toString(), bars);
    }

    private String checkDir() {

        String defaultPath = System.getProperty("user.home") + File.separator + ".valiant" + File.separator + App.instance().name() + File.separator + "data" + File.separator + "latest";
        String path = Optional.ofNullable(App.instance())
                .map(App::config)
                .map(c -> (String) c.getByPath("latestDataPath"))
                .orElse(defaultPath);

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