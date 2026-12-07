package com.cyberquant.valiant.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.type.*;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Stream;


/** 读写行情 Bar 的 CSV 文件，兼容新旧表头，支持按合约汇总目录中的历史数据。 */
@Slf4j
public class FileUtils {

    private static final String CURRENT_BAR_HEADER = "tradingDay,time,open,high,low,close,volume,turnover,openInterest,cumulativeVolume,cumulativeTurnover,newOpenInterest";

    private static final String DEFAULT_BAR_HEADER = "tradingDay,time,open,high,low,close,volume,openInterest,cumulativeVolume,newOpenInterest"; // 默认表头


    public static List<Bar> load(String filePath,BarType barType) {
        try {
            return loadStrict(filePath, barType);
        } catch (RuntimeException e) {
            log.error("load bar error: {}", filePath, e);
            return Lists.newArrayList();
        }
    }

    /**
     * 严格加载完整 CSV。任一表头、列数或 Bar 不变量错误时整体失败，不返回已解析前缀。
     *
     * @param filePath CSV 路径
     * @param barType Bar 类型
     * @return 完整 Bar 列表
     */
    public static List<Bar> loadStrict(String filePath, BarType barType) {
        if (!filePath.endsWith("csv")) {
            throw new IllegalArgumentException("The file is not a CSV file: " + filePath);
        }
        Path path = Path.of(filePath);
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("The file does not exist: " + filePath);
        }

        String localSymbol = filename(filePath);
        List<Bar> bars = Lists.newArrayList();
        try (BufferedReader reader = Files.newBufferedReader(path)) {
            String header = reader.readLine();
            if (!StringUtils.equals(header, CURRENT_BAR_HEADER)
                && !StringUtils.equals(header, DEFAULT_BAR_HEADER)) {
                throw new IllegalStateException("unexpected bar header: " + header);
            }
            String line;
            int lineNumber = 1;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                try {
                    Bar bar = barOf(line, header, localSymbol, barType);
                    validateLoadedBar(bar);
                    bars.add(bar);
                } catch (RuntimeException e) {
                    throw new IllegalStateException("invalid bar at " + filePath + ":" + lineNumber, e);
                }
            }
            return bars;
        } catch (IOException e) {
            throw new UncheckedIOException("load bar error: " + filePath, e);
        }
    }

    public static Map<String/*localSymbol*/,List<Bar>> loadAll(String dirPath,BarType barType) {
        List<String> filePaths = getAllFilePaths(dirPath);
        Map<String,List<Bar>> result = Maps.newHashMap();
        for (String filePath : filePaths) {
            List<Bar> bars = load(filePath,barType);
            if(CollectionUtils.isEmpty(bars)){
                continue;
            }
            String localSymbol = filename(filePath);
            List<Bar> loadedBars = result.getOrDefault(localSymbol,Lists.newArrayList());
            loadedBars.addAll(bars);
            result.put(localSymbol, loadedBars);
        }
        for(List<Bar> bars : result.values()){
            bars.sort(Comparator.comparing(Bar::getTime));
        }
        return result;
    }

    public static List<String> getAllFilePaths(String dirPathStr) {
        List<String> filePaths = new ArrayList<>();
        Path dirPath = Paths.get(dirPathStr);

        try (Stream<Path> paths = Files.walk(dirPath)) {
            paths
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
        if (!filePath.endsWith("csv")) {
            log.warn("The file {} is not a CSV file", filePath);
            return;
        }

        applyDefaultHeader(filePath);
        try {
            appendInternal(filePath, bar);
        } catch (Exception e) {
            log.error("append bar error: {}", filePath, e);
        }
    }

    public static void appendOrThrow(String filePath, Bar bar) {
        if (!filePath.endsWith("csv")) {
            throw new IllegalArgumentException("The file is not a CSV file: " + filePath);
        }
        applyDefaultHeader(filePath);
        try {
            appendInternal(filePath, bar);
        } catch (IOException e) {
            throw new UncheckedIOException("append bar error: " + filePath, e);
        }
    }

    private static void appendInternal(String filePath, Bar bar) throws IOException {
        Path path = Path.of(filePath);
        boolean fileExists = Files.exists(path);
        if (!fileExists) {
            Files.createDirectories(path.getParent());
        }
        StandardOpenOption[] options = fileExists
                ? new StandardOpenOption[] {StandardOpenOption.APPEND}
                : new StandardOpenOption[] {StandardOpenOption.CREATE, StandardOpenOption.APPEND};
        try (PrintWriter writer = new PrintWriter(Files.newOutputStream(path, options))) {
            if (!fileExists) {
                writer.println(CURRENT_BAR_HEADER);
            }
            writer.println(lineOf(bar));
            if (writer.checkError()) {
                throw new IOException("failed to flush bar data: " + filePath);
            }
        }
    }

    public static void overwrite(String filePath, List<Bar> bars) {
        if (!filePath.endsWith("csv")) {
            log.warn("The file {} is not a CSV file", filePath);
            return;
        }

        applyDefaultHeader(filePath);

        Path path = Path.of(filePath);
        File file = path.toFile();

        try {
            if (!file.exists()) {
                Files.createDirectories(path.getParent());
            }
            PrintWriter writer = new PrintWriter(Files.newOutputStream(path));
            writer.println(CURRENT_BAR_HEADER);
            for (Bar bar : bars) {
                writer.println(lineOf(bar));
            }
            writer.close();
        } catch (Exception e) {
            log.error("overwrite bar error: {}", filePath, e);
        }
    }


    /**
     * 如果遇到新老表头同时存在，则使用最新表头替换掉老表头，以保证兼容性
     */
    private static void applyDefaultHeader(String filePath) {
        Path path = Path.of(filePath);
        File file = path.toFile();


        if(!file.exists()) {
            return;
        }

        //读取源文件
        List<Bar> bars = Lists.newArrayList();
        try (BufferedReader reader = Files.newBufferedReader(path)) {
            String prevHeader = reader.readLine();
            if(StringUtils.equals(prevHeader, CURRENT_BAR_HEADER)) {
                return;
            }

            log.info("current header: {} not equals default header :{},use default header to override", prevHeader, DEFAULT_BAR_HEADER);

            String line = null;

            String localSymbol = filename(filePath);

            while ((line = reader.readLine()) != null) {
                Bar bar = barOf(line,prevHeader,localSymbol, null);
                if(bar != null){
                    bars.add(bar);
                }
            }
        } catch (IOException e) {
            log.error("applyDefaultHeader error: {}", filePath, e);
            return;
        }

        //重写
        try (PrintWriter writer = new PrintWriter(Files.newOutputStream(path))) {
            writer.println(CURRENT_BAR_HEADER);
            for (Bar bar : bars) {
                writer.println(lineOf(bar));
            }
        } catch (IOException e) {
            log.error("applyDefaultHeader error: {}", filePath, e);
            return;
        }

    }


    public static String filename(String filePath) {
        File file = new File(filePath);
        int dotIndex = file.getName().lastIndexOf('.');
        String localSymbol = file.getName();
        if (dotIndex > 0) {
            localSymbol = file.getName().substring(0, dotIndex);
        }
        return localSymbol;
    }

    private static void emptyAsNull(String[] content){
        if(content==null){
            return;
        }
        for(int i=0;i<content.length;i++){
            if(StringUtils.isBlank(content[i])){
                content[i]=null;
            }
        }
    }

    private static String lineOf(Bar bar){
        return lineOf(bar,CURRENT_BAR_HEADER);
    }

    private static String lineOf(Bar bar,String header){
        if(bar==null){
            return null;
        }

        String[] fields = header.split(",");
        JSONObject content = (JSONObject)JSON.toJSON(bar);
        StringJoiner joiner = new StringJoiner(",");
        for(String field : fields) {
            String ele = content.getOrDefault(field,"").toString();
            if(content.get(field)instanceof LocalDateTime){
                ele = TimeUtils.formatDateTime((LocalDateTime)content.get(field));
            }
            joiner.add(ele);
        }
        return joiner.toString();

    }

    private static Bar barOf(String line,String localSymbol,BarType type){
        return barOf(line,DEFAULT_BAR_HEADER,localSymbol,type);
    }

    private static Bar barOf(String line,String header,String localSymbol,BarType type){
        if(StringUtils.isBlank(line)){
            return null;
        }
        String[] fields = header.split(",");
        String[] contents = line.split(",",-1);

        if (contents.length != fields.length) {
            throw new IllegalArgumentException("bar column count mismatch");
        }

        emptyAsNull(contents);

        Map<String,String> obj = Maps.newHashMap();
        for(int i = 0;i<fields.length;i++) {
            obj.put(fields[i], contents[i]);
        }
        Bar bar = new Bar();

        String rawTime = obj.get("time");
        bar.setTradingDay(Optional.ofNullable(obj.get("tradingDay")).orElse(rawTime.split(" ")[0]));
        bar.setTime(TimeUtils.parseDateTimeEvenNull(obj.get("time")));
        bar.setOpen(Optional.ofNullable(obj.get("open")).map(Double::parseDouble).orElse(0D));
        bar.setHigh(Optional.ofNullable(obj.get("high")).map(Double::parseDouble).orElse(0D));
        bar.setLow(Optional.ofNullable(obj.get("low")).map(Double::parseDouble).orElse(0D));
        bar.setClose(Optional.ofNullable(obj.get("close")).map(Double::parseDouble).orElse(0D));
        bar.setVolume(Optional.ofNullable(obj.get("volume")).map(Double::parseDouble).map(Double::intValue).orElse(0));
        bar.setTurnover(Optional.ofNullable(obj.get("turnover")).map(Double::parseDouble).orElse(0D));
        bar.setTurnoverAvailable(obj.containsKey("turnover") && obj.get("turnover") != null);
        bar.setOpenInterest(Optional.ofNullable(obj.get("openInterest")).map(Double::parseDouble).map(Double::intValue).orElse(0));
        bar.setCumulativeVolume(Optional.ofNullable(obj.get("cumulativeVolume")).map(Double::parseDouble).map(Double::intValue).orElse(0));
        bar.setCumulativeTurnover(Optional.ofNullable(obj.get("cumulativeTurnover")).map(Double::parseDouble).orElse(0D));
        bar.setNewOpenInterest(Optional.ofNullable(obj.get("newOpenInterest")).map(Double::parseDouble).map(Double::intValue).orElse(0));

        bar.setSymbol(SymbolUtils.symbol(localSymbol));
        bar.setExchange(Exchange.valueOf(SymbolUtils.exchange(localSymbol)));

        bar.setType(type);

        return bar;

    }

    private static void validateLoadedBar(Bar bar) {
        if (bar == null || bar.getTime() == null || bar.getExchange() == null || bar.getSymbol() == null) {
            throw new IllegalArgumentException("bar identity is incomplete");
        }
        if (!Double.isFinite(bar.getOpen()) || !Double.isFinite(bar.getHigh()) || !Double.isFinite(bar.getLow())
            || !Double.isFinite(bar.getClose()) || !Double.isFinite(bar.getTurnover())
            || !Double.isFinite(bar.getCumulativeTurnover())) {
            throw new IllegalArgumentException("bar contains non-finite price");
        }
        if (bar.getHigh() < Math.max(bar.getOpen(), bar.getClose())
            || bar.getLow() > Math.min(bar.getOpen(), bar.getClose()) || bar.getVolume() < 0
            || bar.getTurnover() < 0 || bar.getCumulativeTurnover() < 0) {
            throw new IllegalArgumentException("bar invariant violated");
        }
    }


}
