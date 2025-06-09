package com.cyberquant.valiant.utils;

import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Exchange;
import com.cyberquant.valiant.type.Interval;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;



@Slf4j
public class FileUtils {

    private static final String DEFAULT_BAR_HEADER = "tradingDay,time,open,high,low,close,volume,openInterest"; // 默认表头


    public static List<Bar> load(String filePath) {
        Path path = Path.of(filePath);
        if(!filePath.endsWith("csv")){
            log.warn("The file {} is not a CSV file", filePath);
            return Lists.newArrayList();
        }

        String localSymbol = new File(filePath).getName();
        Map<String, Integer> fieldLoc = Maps.newHashMap();
        List<Bar> bars = Lists.newArrayList();
        String header = DEFAULT_BAR_HEADER;
        try (BufferedReader reader = Files.newBufferedReader(path)) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                if (lineNumber == 0) {
                    header = line;
                    String[] fields = header.split(",");
                    for (int i = 0; i < fields.length; i++) {
                        fieldLoc.put(fields[i], i);
                    }
                } else {
                    String[] values = line.split(",");
                    Bar bar = new Bar();
                    bar.setTradingDay(values[fieldLoc.get("tradingDay")]);
                    bar.setTime(TimeUtils.parseDateTime(values[fieldLoc.get("time")]));
                    bar.setOpen(Double.parseDouble(values[fieldLoc.get("open")]));
                    bar.setHigh(Double.parseDouble(values[fieldLoc.get("high")]));
                    bar.setLow(Double.parseDouble(values[fieldLoc.get("low")]));
                    bar.setClose(Double.parseDouble(values[fieldLoc.get("close")]));
                    bar.setVolume((int) Double.parseDouble(values[fieldLoc.get("volume")]));
                    bar.setOpenInterest((int) Double.parseDouble(values[fieldLoc.get("openInterest")]));
                    bar.setSymbol(SymbolUtils.symbol(localSymbol));
                    bar.setExchange(Exchange.valueOf(SymbolUtils.exchange(localSymbol)));
                    bar.setType(BarType.DAY);
                    bars.add(bar);
                }
                lineNumber++;
            }
        } catch (Exception e) {
            log.error("update day bar error: {}", filePath, e);
        }
        return bars;
    }

    public static Map<String/*localSymbol*/,List<Bar>> loadAll(String dirPath) {
        List<String> filePaths = getAllFilePaths(dirPath);
        Map<String,List<Bar>> result = Maps.newHashMap();
        for (String filePath : filePaths) {
            List<Bar> bars = load(filePath);
            if(CollectionUtils.isEmpty(bars)){
                continue;
            }
            String fileName = new File(filePath).getName();
            int dotIndex = fileName.lastIndexOf('.');
            String localSymbol = fileName;
            if (dotIndex > 0) {
                localSymbol = fileName.substring(0, dotIndex);
            }
            result.put(localSymbol, bars);
        }
        return result;

    }

    public static List<String> getAllFilePaths(String dirPathStr) {
        List<String> filePaths = new ArrayList<>();
        Path dirPath = Paths.get(dirPathStr);

        try {
            Files.walk(dirPath)
                    .filter(Files::isRegularFile) // 只获取文件，不包括目录
                    .forEach(path -> filePaths.add(path.toAbsolutePath().toString()));
        } catch (IOException e) {
            log.error("无法遍历文件夹: {}", dirPathStr, e);
        }

        return filePaths;
    }

    /**
     * 向指定文件追加一个 Bar 对象，使用追加模式而不是覆盖。
     *
     * @param filePath 文件路径
     * @param bar      要追加的 Bar 对象
     */
    public static void append(String filePath, Bar bar) {
        Path path = Path.of(filePath);
        File file = path.toFile();
        String header = DEFAULT_BAR_HEADER;
        Map<String, Integer> fieldLoc = Maps.newHashMap();

        // 检查文件是否存在并读取表头
        if (file.exists()) {
            try (BufferedReader reader = Files.newBufferedReader(path)) {
                String line = reader.readLine();
                if (line != null && !line.trim().isEmpty()) {
                    header = line; // 使用现有表头
                }
            } catch (IOException e) {
                log.error("read csv header error: {}", filePath, e);
                return;
            }
        } else {
            // 文件不存在，创建目录并写入表头
            try {
                Files.createDirectories(path.getParent());
                try (PrintWriter writer = new PrintWriter(Files.newOutputStream(path))) {
                    writer.println(header);
                }
            } catch (IOException e) {
                log.error("create file error: {}", filePath, e);
                return;
            }
        }

        // 解析表头字段位置
        String[] fields = header.split(",");
        for (int i = 0; i < fields.length; i++) {
            fieldLoc.put(fields[i], i);
        }

        // 追加新 Bar
        try (PrintWriter writer = new PrintWriter(new FileWriter(file, true))) { // true 表示追加模式
            String[] values = new String[fields.length];
            for (Map.Entry<String, Integer> entry : fieldLoc.entrySet()) {
                String field = entry.getKey();
                int index = entry.getValue();
                switch (field) {
                    case "tradingDay":
                        values[index] = bar.getTradingDay();
                        break;
                    case "time":
                        values[index] = TimeUtils.formatDateTime(bar.getTime());
                        break;
                    case "open":
                        values[index] = String.format("%.2f", bar.getOpen());
                        break;
                    case "high":
                        values[index] = String.format("%.2f", bar.getHigh());
                        break;
                    case "low":
                        values[index] = String.format("%.2f", bar.getLow());
                        break;
                    case "close":
                        values[index] = String.format("%.2f", bar.getClose());
                        break;
                    case "volume":
                        values[index] = String.valueOf(bar.getVolume());
                        break;
                    case "openInterest":
                        values[index] = String.valueOf(bar.getOpenInterest());
                        break;
                    default:
                        values[index] = "";
                        break;
                }
            }
            writer.println(String.join(",", values));
        } catch (IOException e) {
            log.error("append bar error: {}", filePath, e);
        }
    }

    public static void overwrite(String filePath, List<Bar> bars) {
        Path path = Path.of(filePath);
        File file = path.toFile();
        String header = DEFAULT_BAR_HEADER; // 默认表头
        Map<String, Integer> fieldLoc = Maps.newHashMap();

        // 检查文件是否存在并读取表头
        if (file.exists()) {
            try (BufferedReader reader = Files.newBufferedReader(path)) {
                String line = reader.readLine();
                if (line != null && !line.trim().isEmpty()) {
                    header = line; // 使用文件中的表头
                }
            } catch (IOException e) {
                log.error("overwrite error: {}", filePath, e);
            }
        } else {
            // 文件不存在，创建目录
            try {
                Files.createDirectories(path.getParent());
            } catch (IOException e) {
                log.error("overwrite error: {}", path.getParent(), e);
                return;
            }
        }

        // 解析表头字段位置
        String[] fields = header.split(",");
        for (int i = 0; i < fields.length; i++) {
            fieldLoc.put(fields[i], i);
        }

        // 写入文件
        try (PrintWriter writer = new PrintWriter(Files.newOutputStream(path))) {

            writer.println(header); // 写入表头
            for (Bar bar : bars) {
                String[] values = new String[fields.length];
                for (Map.Entry<String, Integer> entry : fieldLoc.entrySet()) {
                    String field = entry.getKey();
                    int index = entry.getValue();
                    switch (field) {
                        case "tradingDay":
                            values[index] = bar.getTradingDay();
                            break;
                        case "time":
                            values[index] = bar.getTime().toString();
                            break;
                        case "open":
                            values[index] = String.format("%.2f", bar.getOpen());
                            break;
                        case "high":
                            values[index] = String.format("%.2f", bar.getHigh());
                            break;
                        case "low":
                            values[index] = String.format("%.2f", bar.getLow());
                            break;
                        case "close":
                            values[index] = String.format("%.2f", bar.getClose());
                            break;
                        case "volume":
                            values[index] = String.valueOf(bar.getVolume());
                            break;
                        case "openInterest":
                            values[index] = String.valueOf(bar.getOpenInterest());
                            break;
                        default:
                            values[index] = ""; // 未知字段填充空值
                            break;
                    }
                }
                writer.println(String.join(",", values));
            }
            log.info("overwrite success: {}", filePath);
        } catch (IOException e) {
            log.error("overwrite error: {}", filePath, e);
        }
    }
}
